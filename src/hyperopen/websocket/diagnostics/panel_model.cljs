(ns hyperopen.websocket.diagnostics.panel-model
  (:require [clojure.string :as str]
            [hyperopen.websocket.diagnostics.catalog :as catalog]
            [hyperopen.websocket.diagnostics.policy :as policy]))

(def ^:private problem-feed-limit 5)

(def ^:private recent-event-limit 3)

(def ^:private feed-names
  {"l2Book" "Order book"
   "l2" "Order book changes"
   "bbo" "Best bid and ask"
   "trades" "Trades"
   "candle" "Chart candles"
   "activeAssetCtx" "Market stats"
   "activeSpotAssetCtx" "Spot market stats"
   "spotAssetCtxs" "Spot prices"
   "outcomeMetaUpdates" "Outcome markets"
   "openOrders" "Open orders"
   "twapStates" "Active TWAPs"
   "userFills" "Fills"
   "userTwapHistory" "TWAP history"
   "userTwapSliceFills" "TWAP fills"
   "userFundings" "Funding payments"
   "userNonFundingLedgerUpdates" "Deposits and withdrawals"
   "clearinghouseState" "Positions and margin"
   "webData2" "Account data"})

(def ^:private row-labels
  [[:market_data "Prices and order book"]
   [:orders_oms "Orders and fills"]
   [:account "Balances and positions"]])

(def ^:private event-labels
  {:connected "Connected"
   :reconnecting "Reconnecting"
   :offline "Went offline"
   :reset-market "Price feeds restarted"
   :reset-oms "Order feeds restarted"
   :reset-all "All feeds restarted"
   :auto-recover-market "Price feeds restarted"
   :gap-detected "Missed some updates"})

(defn format-age
  [age-ms]
  (when (number? age-ms)
    (cond
      (< age-ms 1000) "<1s"
      (< age-ms 60000) (str (quot age-ms 1000) "s")
      (< age-ms 3600000) (str (quot age-ms 60000) "m")
      :else (str (quot age-ms 3600000) "h"))))

(defn- feed-name
  [topic]
  (or (get feed-names topic)
      (if (str/blank? topic) "Unknown feed" topic)))

(defn- feed-detail
  [{:keys [coin dex]}]
  (some #(when-not (str/blank? %) %) [coin dex]))

(defn- in-use?
  [{:keys [status subscribed?]}]
  (or (true? subscribed?)
      (= :rejected status)))

(defn- feed
  [health now-ms {:keys [descriptor group stale-threshold-ms status topic] :as stream}]
  {:topic topic
   :group (catalog/normalize-group (or group :account))
   :name (feed-name topic)
   :detail (feed-detail descriptor)
   :status (catalog/normalize-status status)
   :age-ms (policy/stream-age-ms now-ms stream)
   :quiet? (policy/quiet-feed? health stream)
   :stale-threshold-ms stale-threshold-ms})

(defn- catching-up?
  "A late feed keeps its status for one more check after data returns."
  [{:keys [age-ms stale-threshold-ms status]}]
  (and (= :delayed status)
       (number? age-ms)
       (number? stale-threshold-ms)
       (< age-ms stale-threshold-ms)))

(defn- problem?
  [{:keys [quiet? status]}]
  (and (not quiet?)
       (catalog/problem-status? status)))

(defn- late-trades?
  [{:keys [status topic]}]
  (and (= "trades" topic)
       (= :delayed status)))

(defn- problem-rank
  [{:keys [status topic] :as feed}]
  (cond
    (catching-up? feed) 4
    (= :rejected status) 2
    (= "l2Book" topic) 0
    (late-trades? feed) 3
    :else 1))

(defn- feeds-in-use
  [health now-ms]
  (->> (vals (:streams health))
       (filter in-use?)
       (map (partial feed health now-ms))
       (sort-by (juxt (comp catalog/group-rank :group) :name :detail))
       vec))

(defn- problem-feeds
  [feeds]
  (->> feeds
       (filter problem?)
       (sort-by (juxt problem-rank #(- (or (:age-ms %) 0))))
       vec))

(defn- connected-before?
  "Opening a socket clears the last-received time, so its absence alone does not
  mean this is the first connection."
  [timeline]
  (boolean (some (comp #{:connected :reconnecting} :event) timeline)))

(defn- connection-phase
  "Order and account feeds never turn late by themselves, so a connection that
  has gone quiet has to be recognised as a whole."
  [{:keys [connected-before? health problems silence-ms state]}]
  (cond
    (and (= :reconnecting state)
         (nil? silence-ms)
         (not connected-before?))
    :connecting

    (and (= :delayed state)
         (not (policy/received-recently? silence-ms))
         (or (empty? problems)
             (= :delayed (get-in health [:transport :freshness]))))
    :silent

    :else
    state))

(defn- delayed-headline
  [{:keys [age-ms name status topic] :as feed}]
  (let [age (format-age age-ms)]
    (cond
      (or (nil? feed) (catching-up? feed)) "Catching up"
      (= :rejected status) (str name " feed isn't available")
      (late-trades? feed) (if age (str "No new trades for " age) "No new trades")
      :else (str (if (= "l2Book" topic) name (str name " feed"))
                 " is "
                 (if age (str age " behind") "behind")))))

(defn- healthy-group?
  [feeds group]
  (let [group-feeds (filter #(= group (:group %)) feeds)]
    (and (seq group-feeds)
         (not-any? problem? group-feeds))))

(defn- account-reassurance
  [feeds silence-ms]
  (when (and (policy/received-recently? silence-ms)
             (every? (partial healthy-group? feeds) [:orders_oms :account]))
    "Orders and balances are still connected."))

(defn- sentences
  [& parts]
  (str/join " " (remove nil? parts)))

(defn- delayed-reason
  [{:keys [group status] :as feed} feeds silence-ms]
  (cond
    (or (nil? feed) (catching-up? feed))
    "New data is arriving again."

    (= :rejected status)
    "Hyperliquid refused this feed, so what you see there may be out of date."

    (late-trades? feed)
    "This can be normal in a quiet market."

    (= :market_data group)
    (sentences "Prices on screen may be out of date."
               (account-reassurance feeds silence-ms))

    :else
    "What you see there may be out of date."))

(defn- headline
  [{:keys [feeds order-safety? phase problems silence silence-ms]}]
  (let [safety-warning (when order-safety?
                         "Open order safety may cancel your open orders if this lasts.")]
    (case phase
      :offline
      {:title (if silence (str "Disconnected for " silence) "Disconnected")
       :reason (sentences (if silence
                            "Can't reach Hyperliquid, so prices, orders and balances on screen are out of date."
                            "Can't reach Hyperliquid, so nothing on screen is updating.")
                          "Check your internet connection."
                          safety-warning)}

      :connecting
      {:title "Connecting..."
       :reason "Prices, orders and balances start updating once this finishes."}

      :reconnecting
      {:title "Reconnecting..."
       :reason (sentences "Prices, orders and balances on screen are out of date until this finishes."
                          safety-warning)}

      :silent
      {:title (if silence (str "No data for " silence) "No data yet")
       :reason "Nothing is arriving from Hyperliquid, so prices, orders and balances on screen may be out of date."}

      :delayed
      {:title (delayed-headline (first problems))
       :reason (delayed-reason (first problems) feeds silence-ms)}

      {:title "Connected"
       :reason nil})))

(def ^:private stopped-phase-tones
  {:connecting :muted
   :offline :err
   :reconnecting :warn
   :silent :warn})

(defn- stopped-text
  [{:keys [connected-before? phase silence]}]
  (cond
    silence (str "Stopped " silence " ago")
    (and connected-before? (not= :silent phase)) "Stopped"
    :else "No data yet"))

(defn- row-problem-text
  [{:keys [age-ms status] :as feed} group-feeds]
  (let [age (format-age age-ms)]
    (cond
      (= :rejected status) (if (every? #(= :rejected (:status %)) group-feeds)
                             "Unavailable"
                             "Partly unavailable")
      (catching-up? feed) "Catching up"
      (nil? age) "Behind"
      (late-trades? feed) (str "No trades for " age)
      :else (str age " behind"))))

(defn- newest-age
  [feeds]
  (when-let [ages (seq (keep :age-ms feeds))]
    (apply min ages)))

(defn- quiet-text
  [group-feeds]
  (let [trades (filter #(= "trades" (:topic %)) group-feeds)]
    (when (and (seq trades)
               (every? #(and (:quiet? %) (not (catching-up? %))) trades))
      (when-let [age (format-age (newest-age trades))]
        (str "No trades for " age)))))

(defn- row
  [{:keys [feeds phase problems] :as context} [group label]]
  (let [group-feeds (filter #(= group (:group %)) feeds)
        problem (first (filter #(= group (:group %)) problems))
        stopped-tone (get stopped-phase-tones phase)
        [tone value] (cond
                       (empty? group-feeds)
                       [:muted "Not in use"]

                       stopped-tone
                       [stopped-tone (stopped-text context)]

                       problem
                       [:warn (row-problem-text problem group-feeds)]

                       :else
                       [:muted (or (quiet-text group-feeds)
                                   (when-let [age (format-age (newest-age group-feeds))]
                                     (str "Updated " age " ago"))
                                   "Waiting for first update")])]
    {:key (name group)
     :label label
     :tone tone
     :value value}))

(defn- problem-feed-row
  [{:keys [age-ms detail name stale-threshold-ms status] :as feed}]
  (let [age (format-age age-ms)]
    {:label (if detail (str name ", " detail) name)
     :value (cond
              (= :rejected status) "Refused"
              (catching-up? feed) "Catching up"
              (nil? age) "Behind"
              (late-trades? feed) (str "No trades for " age)
              (number? stale-threshold-ms) (str age ", usually within " (format-age stale-threshold-ms))
              :else age)}))

(defn- count-label
  [n qualifier]
  (str n " " qualifier (if (= 1 n) "feed" "feeds")))

(defn- feed-summary
  [{:keys [feeds phase silence silence-ms] :as context} listed]
  (let [total (count feeds)
        listed-count (count listed)
        rest-count (- total listed-count)
        value (cond
                (contains? stopped-phase-tones phase) (if silence "Stopped" (stopped-text context))
                (= :online phase) "No problems"
                (not (policy/received-recently? silence-ms)) (if silence (str "Nothing for " silence) "No data yet")
                (zero? listed-count) "Catching up"
                :else "No problems")]
    (cond
      (zero? total)
      {:label "No feeds in use" :value ""}

      (pos? rest-count)
      {:label (count-label rest-count (if (pos? listed-count) "other " ""))
       :value value})))

(defn- support-feeds
  [{:keys [phase problems] :as context}]
  (let [listed (if (= :delayed phase) problems [])
        hidden-count (- (count listed) problem-feed-limit)]
    {:problems (mapv problem-feed-row (take problem-feed-limit listed))
     :more (when (pos? hidden-count)
             (count-label hidden-count "more slow or refused "))
     :summary (feed-summary context listed)}))

(defn- recent-events
  [timeline limit now-ms]
  (->> (or timeline [])
       (take-last (min recent-event-limit (or limit recent-event-limit)))
       (mapv (fn [{:keys [at-ms event]}]
               {:key (str event "|" at-ms)
                :label (get event-labels event "Connection changed")
                :value (if-let [age (when (and (number? at-ms) (number? now-ms))
                                      (format-age (max 0 (- now-ms at-ms))))]
                         (str age " ago")
                         "")}))))

(defn- session-counters
  [{:keys [info-rate-limit reconnect-count]}]
  (into []
        (keep (fn [[label total]]
                (when (and (number? total) (pos? total))
                  {:label label :value (str total)})))
        [["Automatic reconnects" reconnect-count]
         ["Rate limits hit" (:count info-rate-limit)]]))

(def ^:private state-tones
  {:online :ok
   :delayed :warn
   :reconnecting :warn
   :offline :err})

(defn panel
  [{:keys [health now-ms order-safety? status timeline-limit websocket-ui]}]
  (let [state (policy/connection-state status)
        silence-ms (policy/transport-last-recv-age-ms now-ms health)
        feeds (feeds-in-use health now-ms)
        problems (problem-feeds feeds)
        facts {:connected-before? (connected-before? (:diagnostics-timeline websocket-ui))
               :feeds feeds
               :health health
               :order-safety? order-safety?
               :problems problems
               :silence (format-age silence-ms)
               :silence-ms silence-ms
               :state state}
        context (assoc facts :phase (connection-phase facts))]
    (merge
     {:state state
      :tone (get state-tones state)
      :rows (mapv (partial row context) row-labels)
      :support {:feeds (support-feeds context)
                :events (recent-events (:diagnostics-timeline websocket-ui)
                                       timeline-limit
                                       now-ms)
                :counters (session-counters websocket-ui)}}
     (headline context))))
