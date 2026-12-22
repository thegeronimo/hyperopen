(ns hyperopen.position-risk.runtime
  (:require [hyperopen.api.default :as api]
            [hyperopen.config :as config]
            [hyperopen.platform :as platform]
            [hyperopen.position-risk.controls :as controls]
            [hyperopen.position-risk.hip3 :as hip3]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.reminders :as reminders]
            [hyperopen.position-risk.replay :as replay]
            [hyperopen.position-risk.requests :as requests]
            [hyperopen.position-risk.spot :as spot]
            [hyperopen.position-risk.storage :as storage]
            [hyperopen.position-risk.trade :as trade]
            [hyperopen.position-risk.volatility :as vol]
            [hyperopen.websocket.active-asset-ctx :as contexts]))

(def scope controls/scope)

(defn- native-positions [snapshot markets]
  (into {} (keep (fn [{:keys [position]}]
                   (let [coin (:coin position)]
                     (when (and (trade/native? coin) (not (zero? (or (trade/decimal (:szi position)) 0))))
                       [coin (assoc position :snapshot-at (:time snapshot)
                                    :szDecimals (get-in markets [(str "perp:" coin) :szDecimals]))]))))
        (:assetPositions snapshot)))

(defn- forecast! [models network coin now active?]
  (let [hour (vol/boundary now vol/hour)
        {:keys [model due pending]} (get @models [network coin])]
    (when (and (not pending) (>= now (or due 0)))
      (swap! models assoc [network coin] {:pending true :model model})
      (-> (requests/forecast! network coin now active?)
          (.then (fn [result]
                   (swap! models assoc [network coin]
                          {:model result
                           :due (if (or (nil? (:origin result)) (< (:origin result) hour))
                                  (+ now 30000) (+ hour vol/hour))})))
          (.catch (fn [_]
                    (if (active?)
                      (swap! models assoc [network coin]
                             {:model {:coin coin :reason "Hourly prices unavailable" :status :unavailable}
                              :due (+ now 60000)})
                      (swap! models dissoc [network coin]))))))
    (if (and (:origin model) (< (:origin model) hour) (> (- now hour) 120000))
      (assoc model :annual nil :horizons nil :hourly-variance nil :status :stale :reason "Stale hourly prices")
      model)))

(defn- market [state]
  (vol/market-coin (:active-asset state) (:active-market state)))

(defn- inspecting? [state p]
  (if (:spot? p)
    (and (= :balances (get-in state [:account-info :selected-tab]))
         (= (:base p) (controls/selected-holding state)))
    (and (some? (:coin p)) (= (:coin p) (controls/expanded-coin state)))))

(defn- sync-forecasts! [store models network inspected now]
  (when config/MARKET_VOLATILITY
    (let [state @store
          selected (market state)
          wanted (set (remove nil? [selected (:coin inspected)]))
          forecasts (into {} (map (fn [coin]
                                    [coin (forecast! models network coin now
                                                     #(or (= coin (market @store))
                                                          (and (= coin (:coin inspected))
                                                               (inspecting? @store inspected))))])) wanted)
          header (get forecasts selected)]
      (when (not= (:market-volatility state) header)
        (swap! store assoc :market-volatility header))
      forecasts)))

(defn- current-tick [state coin]
  [(get-in state [:market-observations :active-asset-ctx coin])
   (get-in state [:active-assets :contexts coin :mark])])

(defn- valuation [session store coin position forecast now connected?]
  (let [{:keys [paths trades ledger]} @session
        q (trade/decimal (:szi position))
        entry (trade/decimal (:entryPx position))
        current? (= (take 2 (get-in @session [:revision 0 coin])) [(:szi position) (:entryPx position)])
        t (when current? (get trades coin))
        partial (when current? (get-in @session [:incomplete coin]))
        [received price] (current-tick @store coin)
        dex (:venue position)
        snapshot-time (or (:snapshot-at position) (when (trade/native? coin)
                                                    (get-in @store [:webdata2 :clearinghouseState :time])))
        mark (hip3/live-mark (when (>= (or snapshot-time 0) (:at t 0)) position)
                             [(when (>= (or received 0) (:at t 0)) received) price] now connected?)
        mode (case (get-in position [:leverage :type]) "cross" :cross "isolated" :isolated nil)
        refresh (get-in @session [:refreshed-snapshot dex])
        newer? (and (not (:spot? position)) (> (:time refresh 0) (or snapshot-time 0)))
        latest (if newer?
                 (some (fn [{p :position}]
                         (when (= coin (if dex (hip3/position-coin (:coin p) dex) (:coin p))) p))
                       (:assetPositions refresh))
                 position)
        level (when (and (history/fresh? now (if newer? (:time refresh) snapshot-time))
                         (= (:szi position) (:szi latest)) (= (:entryPx position) (:entryPx latest)))
                (:liquidationPx latest))
        risk (vol/valuation forecast q mark level mode)
        checked? (and mark (or (:spot? position) (history/fresh? now snapshot-time)) (some? (:revision @session))
                      (= (:revision @session) (:target @session)))
        priced (when (and t mark (get paths coin))
                 (history/with-current (get paths coin) t mark now))
        previous (get-in @session [:last-priced coin])
        path (or priced (when (and t (not mark) (= (:key t) (:key previous)))
                          (history/without-current (:path previous)))
                 (get paths coin))]
    (when priced
      (swap! session assoc-in [:last-priced coin] {:key (:key t) :path priced}))
    (when (and (= coin (:focus @session)) (:crossed? risk) (> (- now (get-in @session [:refreshed dex] 0)) 30000))
      (swap! session assoc-in [:refreshed dex] now)
      (-> (api/request-clearinghouse-state! (second (:scope @session)) dex {:priority :low})
          (.then (fn [data]
                   (when (and (:active? @session) (= (:scope @session) (scope @store))
                              (> (:time data 0) (or snapshot-time 0)))
                     (swap! session assoc-in [:refreshed-snapshot dex] data))))
          (.catch (fn [_] nil))))
    (merge {:coin coin :q q :quote (:quote position)
            :watching? (not= coin (:focus @session))
            :stale? (nil? mark) :mark mark :mode mode :forecast-reason (:reason forecast)
            :venue dex :annual (:annual forecast) :hourly-variance (:hourly-variance forecast) :spot? (:spot? position) :base (:base position)
            :reported-entry entry
            :unrealized (when (and mark entry) (* q (- mark entry)))
            :loading? (and (nil? t) (boolean (:request @session))) :now now
            :fill-revision (:fill-revision @session)}
           risk
           (when partial (assoc partial :age (when-let [opened (:opened-at partial)] (- now opened))))
           (when t
             (merge (select-keys t [:key :q :entry :opened-at :fee-totals :quote])
                    (trade/totals t position ledger mark now)
                    {:age (- now (:opened-at t)) :fills (mapv :at (:segments t))
                     :reminder (reminders/check! session store coin t now checked?)}
                    path)))))

(defn- retained-rows [session ui connected?]
  (when connected?
    (let [{:keys [fill-revision book-signature]} @session]
      (into {}
            (keep (fn [[coin row]]
                    (let [[size entry] (get book-signature coin)]
                      (when (and (:key row) (= fill-revision (:fill-revision row))
                                 (= (:q row) (trade/decimal size))
                                 (= (:reported-entry row) (trade/decimal entry)))
                        [coin (assoc row :cached? true)]))))
            (get-in ui [:analytics :rows])))))

(defn- publish! [session store positions forecasts now connected?]
  (let [ui (get-in @store controls/path)
        rows (into {} (map (fn [[coin p]]
                             [coin (valuation session store coin p (get forecasts coin) now connected?)]))
                   positions)
        expanded (:expanded-risk ui)
        open-coin (controls/expanded-coin @store)
        detail (get rows open-coin)
        notice (:risk-notice @store)
        data {:scope (:scope @session) :storage-error? (:storage-error? @session)
              :rows (into (or (retained-rows session ui connected?) {})
                          (map (fn [[k v]] [k (dissoc v :points :fills)]) rows))
              :holding (when-let [base (controls/selected-holding @store)]
                         (some #(when (= base (:base %)) %) (vals rows)))
              :detail (when expanded detail)}]
    (when (and notice (not (:request @session))
               (not= (:revision notice) (get-in rows [(:coin notice) :reminder :revision])))
      (swap! store dissoc :risk-notice))
    (when (not= data (:analytics ui))
      (swap! store update-in controls/path
             (fn [state]
               (cond-> (assoc state :analytics data)
                 (and (string? expanded) (:key detail)) (assoc :expanded-risk (:key detail))
                 (and open-coin (not (:request @session))
                      (or (not (contains? (:book-signature @session) open-coin))
                          (and (vector? expanded) (:key detail) (not= expanded (:key detail)))))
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
    :reminder (do (reminders/change! session value)
                  (swap! session dissoc :review-scan))
    :clear-history
    (when (platform/confirm! "Clear position history saved in this browser for all accounts? Reminders will be kept. Open trades will start recording again.")
      (swap! session dissoc :marks :paths :checkpoints :saved :candles :last-window :revision :target
             :last-priced :request :trades :restored :fills :funding-key)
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
        subset? (and changed? (not request) (not interrupted?) (= revision target) (= (rest rev) (rest revision))
                     (= (first rev) (select-keys (first revision) coins)))
        retry? (and (not request) (> (- now (or attempt 0)) 15000)
                    (or (not= rev revision)
                        (and (> (- now (or attempt 0)) 300000) (< (count trades) (count positions)))))]
    (swap! session assoc :last-tick now)
    (contexts/sync-owner-subscriptions! :position-risk coins)
    (when-let [intent (get-in state (conj controls/path :risk-intent))]
      (handle-intent! session store intent))
    (when connected?
      (doseq [coin (:restored @session)
              :when (not (contains? (:book-signature @session) coin))
              :let [venue (trade/venue coin)]
              :when (case venue
                      :spot (and (sequential? (spot/balances state))
                                 (not (contains? (:holdings @session) coin)))
                      :base (sequential? (:assetPositions snapshot))
                      (sequential? (get-in state [:perp-dex-clearinghouse venue :assetPositions])))]
        (retire! session coin)))
    (cond
      (empty? positions) (swap! session assoc :trades {} :incomplete {} :request nil :target nil :revision nil)
      subset? (swap! session assoc :target rev :revision rev :trades (select-keys trades coins))
      (and connected? (or changed? retry?))
      (replay/refresh! session positions rev now)
      (not connected?) (swap! session assoc :target nil :request nil :fills nil))
    (when connected?
      (doseq [coin coins]
        (let [boundary (vol/boundary now history/grid)
              tick (current-tick state coin)
              candidates (conj (get-in @session [:ticks coin] []) tick)]
          (replay/sample! session coin boundary
                          (last (filter #(and (first %) (<= (first %) boundary)) candidates)))))
      (when-let [focused (:focus @session)]
        (replay/schedule! session [focused] now)))
    (when (or (seq positions) (seq (get-in state (conj controls/path :analytics :rows))))
      (publish! session store positions forecasts now connected?))))

(defn- switch! [current store scope]
  (when-let [old @current]
    (swap! old assoc :active? false)
    (doseq [coin (:restored @old)] (reminders/cancel! old coin))
    (swap! store #(cond-> (dissoc % :risk-notice)
                    true (update-in controls/path dissoc :analytics :risk-intent :editing-risk)
                    (not (controls/expanded-coin %)) (update-in controls/path dissoc :expanded-risk)
                    (not (controls/selected-holding %)) (update-in controls/path dissoc :holding))))
  (reset! current (atom {:scope scope :active? true})))

(defn- holdings! [session state]
  (let [balances (spot/balances state)
        inventory (mapv #(select-keys % [:coin :token :total :entryNtl :entryNotional]) balances)
        signature [inventory (get-in state [:spot :meta]) (count (get-in state [:asset-selector :market-by-key]))]
        changed? (not= signature (:inventory @session))]
    (when changed?
      (let [all (into {} (keep (fn [balance]
                                 (when-let [p (spot/holding state balance)] [(:coin p) p]))) balances)]
        (swap! session assoc :inventory signature :holdings all)))
    (:holdings @session)))

(defn- demand! [session store perps now]
  (let [state @store
        holdings (holdings! session state)
        all (merge perps holdings)
        names (set (keys all))
        focused (or (get perps (controls/expanded-coin state))
                    (some #(when (inspecting? state %) %) (vals holdings)))
        [op value] (get-in state (conj controls/path :risk-intent))]
    (when (or (not= names (:names @session)) (> (- now (:review-scan @session 0)) 30000))
      (let [watching (into #{} (filter #(reminders/read! session %)) names)]
        (swap! session assoc :names names :review-scan now :watching watching)))
    (swap! session assoc :book-signature (replay/signature all)
           :focus (:coin focused) :inspecting? #(inspecting? @store (get all %))
           :funding-needed? (nil? (trade/decimal (get-in focused [:cumFunding :sinceOpen]))))
    [focused (select-keys all (cond-> (:watching @session)
                                focused (conj (:coin focused))
                                (= op :reminder) (conj (first value))))]))

(defn start! [store]
  (let [current (atom nil)
        models (atom {})
        last-prune (atom nil)
        tick! (fn []
                (let [state @store
                      now (platform/now-ms)
                      [network address :as key] (scope state)
                      snapshot (get-in state [:webdata2 :clearinghouseState])
                      _ (when (and config/POSITION_RISK (not= key (some-> @current deref :scope)))
                          (switch! current store key))
                      perps (when (and address config/POSITION_RISK)
                              (merge (native-positions snapshot (get-in state [:asset-selector :market-by-key]))
                                     (hip3/position-map state)))
                      [focused book] (when (and address config/POSITION_RISK)
                                       (demand! @current store perps now))
                      forecasts (sync-forecasts! store models network focused now)]
                  (when config/POSITION_RISK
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
                 (when (and @current
                            (or (not (identical? (get-in old [:orders :fills]) (get-in state [:orders :fills])))
                                (and (some #(= :spot (trade/venue %)) (keys (first (:target @@current))))
                                     (not (identical? (get-in old [:orders :ledger]) (get-in state [:orders :ledger]))))))
                   (swap! @current update :fill-revision (fnil inc 0)))))
    (platform/set-interval! #(try (tick!) (catch :default _ nil)) 1000)))
