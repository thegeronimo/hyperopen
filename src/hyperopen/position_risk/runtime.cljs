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

(def overdue-ms
  "How late a beat may be before an arriving price runs it. Browsers slow the timers
   of hidden tabs to as little as one run a minute."
  2000)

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
  (let [{:keys [trades ledger reconciled fills-failed? focus]} @session
        focused? (= coin focus)
        stored (get-in @session [:paths coin])
        ready (when (and (:settled? stored) (not (and focused? (:missed? stored)))) stored)
        q (trade/decimal (:szi position))
        entry (trade/decimal (:entryPx position))
        known? (= (take 2 (get reconciled coin)) [(:szi position) (:entryPx position)])
        t (when known? (get trades coin))
        partial (when known? (get-in @session [:incomplete coin]))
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
        priced (when (and t mark ready)
                 (history/with-current ready t mark now))
        previous (get-in @session [:last-priced coin])
        latest [(:key t) (peek (:segments t))]
        path (or priced (when (and ready (not mark) (= latest (:trade previous)))
                          (history/with-last-price ready t previous))
                 ready)]
    (when priced
      (swap! session assoc-in [:last-priced coin] {:trade latest :mark mark :at now}))
    (when (and (= coin (:focus @session)) (:crossed? risk) (> (- now (get-in @session [:refreshed dex] 0)) 30000))
      (swap! session assoc-in [:refreshed dex] now)
      (-> (api/request-clearinghouse-state! (second (:scope @session)) dex {:priority :low})
          (.then (fn [data]
                   (when (and (:active? @session) (= (:scope @session) (scope @store))
                              (> (:time data 0) (or snapshot-time 0)))
                     (swap! session assoc-in [:refreshed-snapshot dex] data)
                     (replay/wake! session))))
          (.catch (fn [_] nil))))
    (merge {:coin coin :q q :quote (:quote position)
            :watching? (not= coin (:focus @session))
            :stale? (nil? mark) :mark mark :mode mode :forecast-reason (:reason forecast)
            :venue dex :annual (:annual forecast) :hourly-variance (:hourly-variance forecast) :spot? (:spot? position) :base (:base position)
            :reported-entry entry
            :unrealized (when (and mark entry) (* q (- mark entry)))
            :loading? (not (or known? fills-failed?))
            :failed? (and (not known?) (boolean fills-failed?))
            :offline? (not connected?)
            :pricing? (and (some? t) focused? (nil? path))
            :forecasting? (and config/MARKET_VOLATILITY focused? (nil? forecast)) :now now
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
                      (when (and (:key row) (not (:pricing? row)) (= fill-revision (:fill-revision row))
                                 (= (:q row) (trade/decimal size))
                                 (= (:reported-entry row) (trade/decimal entry)))
                        [coin (assoc row :cached? true :forecasting? false)]))))
            (get-in ui [:analytics :rows])))))

(defn- publish! [session store positions forecasts now connected?]
  (let [ui (get-in @store controls/path)
        rows (into {} (map (fn [[coin p]]
                             [coin (valuation session store coin p (get forecasts coin) now connected?)]))
                   positions)
        expanded (:expanded-risk ui)
        open-coin (controls/expanded-coin @store)
        detail (get rows open-coin)
        data {:scope (:scope @session) :storage-error? (:storage-error? @session)
              :rows (into (or (retained-rows session ui connected?) {})
                          (map (fn [[k v]] [k (dissoc v :points :fills)]) rows))
              :holding (when-let [base (controls/selected-holding @store)]
                         (some #(when (= base (:base %)) %) (vals rows)))
              :detail (when expanded detail)}]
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
                           [:checkpoints :paths :settled :marks :candles :trades :last-priced :ticks :sampled]))))

(defn- gone? [session state coin]
  (let [{:keys [book-signature holdings]} @session
        venue (trade/venue coin)]
    (and (not (contains? book-signature coin))
         (case venue
           :spot (and (sequential? (spot/balances state)) (not (contains? holdings coin)))
           :base (sequential? (get-in state [:webdata2 :clearinghouseState :assetPositions]))
           (sequential? (get-in state [:perp-dex-clearinghouse venue :assetPositions]))))))

(defn- sync-notices!
  "Removes the notices that no longer apply. While disconnected the positions can still
   be those of the previous account, so they end no notice."
  [session store connected?]
  (let [ended? (fn [{:keys [coin key revision]}]
                 (let [trade (get-in @session [:trades coin])
                       size (trade/decimal (get-in @session [:book-signature coin 0]))]
                   (or (and connected?
                            (or (gone? session @store coin)
                                (and size (not= (peek key) (if (pos? size) :long :short)))))
                       (and trade (not= key (:key trade)))
                       (not= revision (:revision (reminders/read! session coin))))))
        notices (:risk-notices @store)]
    (when (some ended? notices)
      (swap! store assoc :risk-notices (vec (remove ended? notices))))))

(defn- handle-intent! [session store [op value]]
  (swap! store update-in controls/path dissoc :risk-intent :editing-risk)
  (case op
    :reminder (do (reminders/change! session value)
                  (swap! session dissoc :review-scan))
    :clear-history
    (when (platform/confirm! "Clear position history saved in this browser for all accounts? Reminders will be kept. Open trades will start recording again.")
      (swap! session dissoc :marks :paths :settled :checkpoints :saved :candles :last-window :revision :target
             :last-priced :request :trades :reconciled :restored :fills :funding-key)
      (-> (storage/clear!) (.catch #(reminders/storage-error! session))))
    nil))

(defn- book-revision [session state positions]
  [(replay/signature positions (:fill-counts @session)) (:fill-revision @session)
   (= :connected (get-in state [:websocket :health :transport :state]))])

(defn- sync-positions! [session store positions rev forecasts now]
  (when-let [intent (get-in @store (conj controls/path :risk-intent))]
    (handle-intent! session store intent))
  (let [state @store
        coins (keys positions)
        connected? (peek rev)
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
    (when connected?
      (doseq [coin (:restored @session) :when (gone? session state coin)]
        (retire! session coin)))
    (cond
      (empty? positions) (swap! session assoc :trades {} :reconciled {} :incomplete {}
                                :request nil :target nil :revision nil)
      subset? (swap! session #(-> (assoc % :target rev :revision rev)
                                  (update :trades select-keys coins)
                                  (update :reconciled select-keys coins)))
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
    (doseq [coin coins]
      (replay/follow! session coin now))
    (when (or (seq positions) (seq (get-in state (conj controls/path :analytics :rows))))
      (publish! session store positions forecasts now connected?))
    (sync-notices! session store connected?)))

(defn- switch!
  "Starts over for the account `scope`. Reminders that only this tab knows and open
   notices wait for the return to their own account."
  [current store scope on-arrival]
  (let [old @current
        away (when old
               (assoc (:away @old) (:scope @old)
                      (assoc (select-keys @old [:temporary :storage-error?]) :notices (:risk-notices @store))))
        {:keys [notices] :as back} (get away scope)]
    (when old
      (swap! old assoc :active? false)
      (swap! store #(cond-> (assoc % :risk-notices notices)
                      true (update-in controls/path dissoc :analytics :risk-intent :editing-risk)
                      (not (controls/expanded-coin %)) (update-in controls/path dissoc :expanded-risk)
                      (not (controls/selected-holding %)) (update-in controls/path dissoc :holding))))
    (reset! current (atom (assoc (dissoc back :notices) :scope scope :active? true
                                 :on-arrival on-arrival :away away)))))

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
    (swap! session assoc :book-signature (replay/signature all (:fill-counts @session))
           :focus (:coin focused) :inspecting? #(inspecting? @store (get all %))
           :funding-needed? (nil? (trade/decimal (get-in focused [:cumFunding :sinceOpen]))))
    [focused (select-keys all (cond-> (:watching @session)
                                focused (conj (:coin focused))
                                (= op :reminder) (conj (first value))))]))

(defn- answered? [old models]
  (some (fn [[k {:keys [due]}]] (and due (get-in old [k :pending]))) models))

(defn- marked? [old state coin]
  (let [[before] (current-tick old coin)
        [received] (current-tick state coin)]
    (and (some? received) (not (history/fresh? received before)))))

(defn- filled-coins [{:keys [book-signature holdings trades]} old state]
  (let [added (fn [k] (remove (set (get-in old [:orders k])) (get-in state [:orders k])))
        fills (added :fills)
        moved (into #{} (keep spot/transfer-base) (added :ledger))]
    (filter (fn [coin]
              (let [{:keys [pairs base] :or {pairs #{coin}}} (get holdings coin)]
                (or (contains? moved base)
                    (some #(and (contains? pairs (:coin %)) (not (trade/includes? (get trades coin) %))) fills))))
            (keys book-signature))))

(defn start! [store]
  (let [current (atom nil)
        models (atom {})
        last-prune (atom nil)
        last-beat (atom 0)
        queued (atom nil)]
    (letfn [(tick! [cause]
              (let [state @store
                    now (platform/now-ms)
                    [network address :as key] (scope state)
                    switched? (and config/POSITION_RISK (not= key (some-> @current deref :scope)))]
                (when (= :beat cause) (reset! last-beat now))
                (when (or (= :beat cause) (nil? @current) (not switched?))
                  (when switched?
                    (switch! current store key #(wake! :arrival)))
                  (when (and (= :beat cause) @current)
                    (swap! @current dissoc :asked?))
                  (let [snapshot (get-in state [:webdata2 :clearinghouseState])
                        perps (when (and address config/POSITION_RISK)
                                (merge (native-positions snapshot (get-in state [:asset-selector :market-by-key]))
                                       (hip3/position-map state)))
                        [focused book] (when (and address config/POSITION_RISK)
                                         (demand! @current store perps now))
                        rev (when config/POSITION_RISK (book-revision @current @store book))
                        runs? (and config/POSITION_RISK (replay/runs? @@current rev cause))
                        forecasts (sync-forecasts! store models network (when runs? focused) now)]
                    (when runs?
                      (when (and (seq book) (not= @last-prune (quot now vol/hour)))
                        (reset! last-prune (quot now vol/hour))
                        (-> (storage/prune! now) (.catch #(reminders/storage-error! @current))))
                      (sync-positions! @current store book rev forecasts now))))))
            (run-tick! [cause]
              (reset! queued nil)
              (try (tick! cause) (catch :default _ nil)))
            (wake! [cause]
              (let [[waiting] (swap-vals! queued #(some #{% cause} [:beat :open :arrival]))]
                (when-not waiting
                  (.then (platform/yield-to-main!)
                         #(when-let [cause @queued] (run-tick! cause))))))]
      (add-watch models ::risk
                 (fn [_ _ old entries]
                   (when (answered? old entries) (wake! :arrival))))
      (add-watch store ::risk
                 (fn [_ _ old state]
                   (when (controls/opened? old state) (wake! :open))
                   (when-let [session @current]
                     (when-not (identical? (:market-observations old) (:market-observations state))
                       (when (> (- (platform/now-ms) @last-beat) overdue-ms) (wake! :beat))
                       (doseq [coin (:restored @session)
                               :let [tick (current-tick state coin)]
                               :when (and (first tick) (not= (first tick) (first (current-tick old coin))))]
                         (swap! session update-in [:ticks coin]
                                #(conj (vec (take-last 20 %)) tick)))
                       (when (marked? old state (:focus @session)) (wake! :arrival)))
                     (when (or (not= (get-in old [:orders :fills]) (get-in state [:orders :fills]))
                               (and (some #(= :spot (trade/venue %))
                                          (mapcat keys [(first (:target @session)) (:reconciled @session)]))
                                    (not= (get-in old [:orders :ledger]) (get-in state [:orders :ledger]))))
                       (let [coins (filled-coins @session old state)]
                         (swap! session #(-> (update % :fill-revision (fnil inc 0))
                                             (update :fill-counts (partial merge-with +) (zipmap coins (repeat 1))))))))))
      (platform/set-interval! #(run-tick! :beat) 1000))))
