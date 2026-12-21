(ns hyperopen.position-risk.runtime
  (:require [clojure.string :as str]
            [hyperopen.account.context :as context]
            [hyperopen.api.default :as api]
            [hyperopen.config :as config]
            [hyperopen.platform :as platform]
            [hyperopen.position-risk.controls :as controls]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.reminders :as reminders]
            [hyperopen.position-risk.replay :as replay]
            [hyperopen.position-risk.requests :as requests]
            [hyperopen.position-risk.storage :as storage]
            [hyperopen.position-risk.trade :as trade]
            [hyperopen.position-risk.volatility :as vol]
            [hyperopen.websocket.active-asset-ctx :as contexts]))

(defn scope [state]
  [(str (or (:network state) :mainnet)) (context/effective-account-address state)])

(defn- positions [snapshot]
  (into {} (keep (fn [{:keys [position]}]
                   (let [coin (:coin position)]
                     (when (and (trade/native? coin) (not (zero? (or (trade/decimal (:szi position)) 0))))
                       [coin position]))))
        (:assetPositions snapshot)))

(defn- forecast! [models network coin now]
  (let [hour (vol/boundary now vol/hour)
        {:keys [model due pending]} (get @models [network coin])]
    (when (and (not pending) (>= now (or due 0)))
      (swap! models assoc [network coin] {:pending true :model model})
      (-> (requests/forecast! network coin now)
          (.then (fn [result]
                   (swap! models assoc [network coin]
                          {:model result
                           :due (if (or (nil? (:origin result)) (< (:origin result) hour))
                                  (+ now 30000) (+ hour vol/hour))})))
          (.catch (fn [_]
                    (swap! models assoc [network coin]
                           {:model {:coin coin :reason "Hourly prices unavailable" :status :unavailable}
                            :due (+ now 60000)})))))
    (if (and (:origin model) (< (:origin model) hour) (> (- now hour) 120000))
      (assoc model :annual nil :horizons nil :hourly-variance nil :status :stale :reason "Stale hourly prices")
      model)))

(defn- sync-forecasts! [store models network coins now]
  (when config/MARKET_VOLATILITY
    (let [state @store
          asset (:active-asset state)
          selected (when (and (trade/native? asset)
                              (str/blank? (get-in state [:active-market :dex]))
                              (not (#{:spot :outcome} (get-in state [:active-market :market-type]))))
                     asset)
          visible? (get-in state [:account-info :positions :risk?])
          wanted (distinct (remove nil? (cons selected (when visible? coins))))
          forecasts (into {} (map (fn [coin] [coin (forecast! models network coin now)])) wanted)
          header (get forecasts selected)]
      (when (not= (:market-volatility state) header)
        (swap! store assoc :market-volatility header))
      forecasts)))

(defn- current-tick [state coin]
  [(get-in state [:market-observations :active-asset-ctx coin])
   (get-in state [:active-assets :contexts coin :mark])])

(defn- valuation [session store coin position forecast now connected?]
  (let [{:keys [paths trades ledger]} @session
        t (get trades coin)
        [received price] (current-tick @store coin)
        mark (when (and connected? (history/fresh? now received) price (pos? price)
                        (>= received (:at t 0))) price)
        mode (case (get-in position [:leverage :type]) "cross" :cross "isolated" :isolated nil)
        snapshot-time (get-in @store [:webdata2 :clearinghouseState :time])
        refresh (:refreshed-snapshot @session)
        newer? (> (:time refresh 0) (or snapshot-time 0))
        latest (if newer? (get (positions refresh) coin) position)
        level (when (and (history/fresh? now (if newer? (:time refresh) snapshot-time))
                         (= (:szi position) (:szi latest)) (= (:entryPx position) (:entryPx latest)))
                (:liquidationPx latest))
        risk (vol/valuation forecast (trade/decimal (:szi position)) mark level mode)
        checked? (and mark (history/fresh? now snapshot-time) (some? (:revision @session))
                      (= (:revision @session) (:target @session)))
        priced (when (and t mark (get paths coin))
                 (history/with-current (get paths coin) t mark now))
        previous (get-in @session [:last-priced coin])
        path (or priced (when (and t (not mark) (= (:key t) (:key previous)))
                          (dissoc (:path previous) :giveback :giveback-pct))
                 (get paths coin))]
    (when priced
      (swap! session assoc-in [:last-priced coin] {:key (:key t) :path priced}))
    (when (and (:crossed? risk) (> (- now (:refreshed @session 0)) 30000))
      (swap! session assoc :refreshed now)
      (-> (api/request-clearinghouse-state! (second (:scope @session)) nil {:priority :low})
          (.then (fn [data]
                   (when (and (:active? @session) (= (:scope @session) (scope @store))
                              (> (:time data 0) (get-in @store [:webdata2 :clearinghouseState :time] 0)))
                     (swap! session assoc :refreshed-snapshot data))))
          (.catch (fn [_] nil))))
    (merge {:coin coin :stale? (nil? mark) :mark mark :mode mode :forecast-reason (:reason forecast)
            :loading? (boolean (:request @session)) :now now}
           risk
           (when t
             (merge (select-keys t [:key :q :entry :opened-at])
                    (trade/totals t position ledger mark now)
                    {:age (- now (:opened-at t)) :fills (mapv :at (:segments t))
                     :reminder (reminders/check! session store coin t now checked?)}
                    path)))))

(defn- publish! [session store positions forecasts now connected?]
  (let [ui (get-in @store controls/path)
        rows (into {} (map (fn [[coin p]]
                             [coin (valuation session store coin p (get forecasts coin) now connected?)]))
                   positions)
        expanded (:expanded-risk ui)
        detail (when expanded (some #(when (= expanded (:key %)) %) (vals rows)))
        notice (:risk-notice @store)
        data {:scope (:scope @session) :storage-error? (:storage-error? @session)
              :rows (into {} (map (fn [[k v]] [k (dissoc v :points :fills)]) rows))
              :detail (when expanded detail)}]
    (when (and notice (not (:request @session))
               (not= (:revision notice) (get-in rows [(:coin notice) :reminder :revision])))
      (swap! store dissoc :risk-notice))
    (when (not= data (:analytics ui))
      (swap! store update-in controls/path
             (fn [state]
               (cond-> (assoc state :analytics data)
                 (and expanded (not detail) (not (:request @session))
                      (or (vector? expanded) (empty? rows)))
                 (dissoc :expanded-risk :editing-risk)))))))

(defn- retire! [session coin]
  (reminders/cancel! session coin)
  (-> (storage/forget! (:scope @session) coin)
      (.catch #(reminders/storage-error! session)))
  (swap! session (fn [s]
                   (reduce #(update %1 %2 dissoc coin)
                           (update s :restored disj coin)
                           [:checkpoints :paths :marks :candles :trades :last-priced :ticks :sampled]))))

(defn- handle-intent! [session store [op value]]
  (swap! store update-in controls/path dissoc :risk-intent :editing-risk)
  (case op
    :reminder (reminders/change! session value)
    :clear-history
    (when (platform/confirm! "Clear position history saved in this browser for all accounts? Reminders will be kept. Open trades will start recording again.")
      (swap! session dissoc :marks :paths :checkpoints :saved :candles :last-window :revision :target
             :last-priced :request :trades :restored)
      (-> (storage/clear!) (.catch #(reminders/storage-error! session))))
    nil))

(defn- sync-positions! [session store snapshot positions forecasts now]
  (let [state @store
        coins (keys positions)
        connected? (= :connected (get-in state [:websocket :health :transport :state]))
        rev [(replay/signature positions) (:fill-revision @session) connected?]
        {:keys [target request attempt revision trades last-tick]} @session
        interrupted? (and last-tick (> (- now last-tick) 10000))
        changed? (or (not= target rev) interrupted?)
        retry? (and (not request) (> (- now (or attempt 0)) 15000)
                    (or (not= rev revision) (< (count trades) (count positions))))]
    (swap! session assoc :last-tick now)
    (contexts/sync-owner-subscriptions! :position-risk coins)
    (when-let [intent (get-in state (conj controls/path :risk-intent))]
      (handle-intent! session store intent))
    (when (and connected? (sequential? (:assetPositions snapshot)))
      (doseq [coin (:restored @session) :when (not (contains? positions coin))]
        (retire! session coin)))
    (cond
      (empty? positions) (swap! session assoc :trades {} :request nil :target nil)
      (and connected? (or changed? retry?))
      (replay/refresh! session positions rev now)
      (not connected?) (swap! session assoc :target nil))
    (when connected?
      (doseq [coin coins]
        (let [boundary (vol/boundary now history/grid)
              tick (current-tick state coin)
              candidates (conj (get-in @session [:ticks coin] []) tick)]
          (replay/sample! session coin boundary
                          (last (filter #(and (first %) (<= (first %) boundary)) candidates)))))
      (replay/schedule! session coins now))
    (when (or (seq positions) (seq (get-in state (conj controls/path :analytics :rows))))
      (publish! session store positions forecasts now connected?))))

(defn- switch! [current store scope]
  (when-let [old @current]
    (swap! old assoc :active? false)
    (doseq [coin (:restored @old)] (reminders/cancel! old coin))
    (swap! store #(-> % (dissoc :risk-notice)
                      (update-in controls/path dissoc :analytics :expanded-risk :risk-intent :editing-risk))))
  (reset! current (atom {:scope scope :active? true})))

(defn start! [store]
  (let [current (atom nil)
        models (atom {})
        last-prune (atom nil)
        tick! (fn []
                (let [state @store
                      now (platform/now-ms)
                      [network address :as key] (scope state)
                      snapshot (get-in state [:webdata2 :clearinghouseState])
                      book (when (and address config/POSITION_RISK) (positions snapshot))
                      forecasts (sync-forecasts! store models network (keys book) now)]
                  (when config/POSITION_RISK
                    (when (not= key (some-> @current deref :scope))
                      (switch! current store key))
                    (when (and (seq book) (not= @last-prune (quot now vol/hour)))
                      (reset! last-prune (quot now vol/hour))
                      (-> (storage/prune! now) (.catch #(reminders/storage-error! @current))))
                    (sync-positions! @current store snapshot book forecasts now))))]
    (add-watch store ::risk
               (fn [_ _ old state]
                 (when (and @current
                            (not (identical? (:market-observations old) (:market-observations state))))
                   (doseq [coin (:restored @@current)
                           :let [tick (current-tick state coin)]
                           :when (and (first tick) (not= (first tick) (first (current-tick old coin))))]
                     (swap! @current update-in [:ticks coin]
                            #(conj (vec (take-last 20 %)) tick))))
                 (when (and @current (not (identical? (get-in old [:orders :fills]) (get-in state [:orders :fills]))))
                   (swap! @current update :fill-revision (fnil inc 0)))))
    (platform/set-interval! #(try (tick!) (catch :default _ nil)) 1000)))
