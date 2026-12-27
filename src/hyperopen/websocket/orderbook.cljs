(ns hyperopen.websocket.orderbook
  (:require [hyperopen.orderbook.net-size :as net-size]
            [hyperopen.platform :as platform]
            [hyperopen.telemetry :as telemetry]
            [hyperopen.trading.order-form-context-sync :as order-form-context-sync]
            [hyperopen.websocket.client :as ws-client]
            [hyperopen.websocket.domain.model :as model]
            [hyperopen.websocket.market-projection-runtime :as market-projection-runtime]
            [hyperopen.websocket.orderbook-l2 :as l2]
            [hyperopen.websocket.orderbook-policy :as policy]))

(defn- send-subscribe! [subscription]
  (ws-client/send-message! {:method "subscribe"
                            :subscription subscription}))

(defn- send-unsubscribe! [subscription]
  (ws-client/send-message! {:method "unsubscribe"
                            :subscription subscription}))

(defonce orderbook-state (atom {:subscriptions {}
                                :l2-subscriptions {}
                                :l2-sides {}
                                :l2-sides-at-ms {}
                                :l2-seed-at-ms {}
                                :l2-sides-socket-ids {}
                                :l2-generations {}
                                :l2-recovery-tokens {}
                                :books {}}))

(defn- desired-l2-subscription
  "The fast `l2` subscription for this coin, or nil when it cannot serve the request.

   It needs raw-DEFLATE decoding for compressed diffs, so a runtime without it stays
   on `l2Book` alone. The `l2Book` subscription below remains the working fallback."
  [symbol aggregation-config]
  (when (and (l2/eligible? aggregation-config)
             (platform/inflate-raw-base64-supported?))
    (l2/build-subscription symbol aggregation-config)))

(defn- invalidate-l2-sides
  [state symbol]
  (-> state
      (update :l2-sides dissoc symbol)
      (update :l2-sides-at-ms dissoc symbol)
      (update :l2-seed-at-ms dissoc symbol)
      (update :l2-sides-socket-ids dissoc symbol)
      (update-in [:l2-generations symbol] (fnil inc 0))))

(defn- sync-l2-subscription! [symbol desired-l2]
  (let [current-l2 (get-in @orderbook-state [:l2-subscriptions symbol])]
    (when (not= current-l2 desired-l2)
      (when current-l2
        (send-unsubscribe! current-l2))
      (when desired-l2
        (send-subscribe! desired-l2))
      (swap! orderbook-state
             (fn [state]
               (-> state
                   (invalidate-l2-sides symbol)
                   (update :l2-recovery-tokens dissoc symbol)
                   (update :l2-subscriptions
                           (fn [subscriptions]
                             (if desired-l2
                               (assoc subscriptions symbol desired-l2)
                               (dissoc subscriptions symbol)))))))
      (telemetry/log! "Fast l2 order book subscription for:" symbol desired-l2))))

(defn subscribe-orderbook!
  ([symbol] (subscribe-orderbook! symbol nil))
  ([symbol aggregation-config]
   (when symbol
     (let [desired-subscription (policy/build-subscription symbol aggregation-config)
           current-subscription (get-in @orderbook-state [:subscriptions symbol])]
       (if (= current-subscription desired-subscription)
         (telemetry/log! "Order book subscription unchanged for:" symbol desired-subscription)
         (do
           (when current-subscription
             (send-unsubscribe! current-subscription))
           (send-subscribe! desired-subscription)
           (swap! orderbook-state
                  (fn [state]
                    (cond-> (assoc-in state [:subscriptions symbol] desired-subscription)
                      (= symbol (first (get-in state [:net-size-history :scope])))
                      (dissoc :net-size-history))))
           (telemetry/log! "Subscribed to order book for:" symbol desired-subscription)))
       (sync-l2-subscription! symbol (desired-l2-subscription symbol aggregation-config))))))

(defn unsubscribe-orderbook! [symbol]
  (let [subscription (or (get-in @orderbook-state [:subscriptions symbol])
                         (policy/build-subscription symbol nil))
        l2-subscription (get-in @orderbook-state [:l2-subscriptions symbol])]
    (when symbol
      (send-unsubscribe! subscription)
      (when l2-subscription
        (send-unsubscribe! l2-subscription))
      (telemetry/log! "Unsubscribed from order book for:" symbol))
    (swap! orderbook-state
           (fn [state]
             (-> state
                 (cond-> (= symbol (first (get-in state [:net-size-history :scope])))
                   (dissoc :net-size-history))
                 (update :subscriptions dissoc symbol)
                 (update :l2-subscriptions dissoc symbol)
                 (invalidate-l2-sides symbol)
                 (update :l2-recovery-tokens dissoc symbol)
                 (update :books dissoc symbol))))))

(defn- track-size [runtime state coin book]
  (let [ui (:orderbook-ui state)]
    (when (:net-size? ui)
      (let [mode (get-in ui [:price-aggregation-by-coin coin] :full)
            scope [coin mode (:active-socket-id @ws-client/runtime-view)]
            history (net-size/observe (:net-size-history runtime) scope book)
            seconds (or (:net-size-seconds ui) net-size/default-window)
            baseline (net-size/reference history seconds)]
        [history (when baseline
                   {:coin coin :mode mode :seconds seconds :sizes baseline})]))))

(defn- publish-book!
  "Build the book from canonically ordered sides and hand it to the store."
  [store coin bids asks timestamp]
  (let [runtime @orderbook-state
        previous-book (get-in runtime [:books coin])
        next-book (assoc (policy/build-book bids asks) :timestamp timestamp)
        render-changed? (not (policy/same-render-book? previous-book next-book))
        state (when store @store)
        active? (= coin (:active-asset state))
        [history reference] (when active? (track-size runtime state coin next-book))
        reference-changed? (and active? (not= reference (get-in state [:orderbook-ui :net-size-reference])))]
    (swap! orderbook-state
           (fn [current]
             (cond-> (assoc-in current [:books coin] next-book)
               (and active? (or history (:net-size-history current)))
               (assoc :net-size-history history))))
    (when (and store (or render-changed? reference-changed?))
      (market-projection-runtime/queue-market-projection!
       {:store store
        :coalesce-key [:orderbook coin]
        :apply-update-fn (fn [state]
                           (let [project-book? (or render-changed?
                                                   (not (policy/same-render-book? (get-in state [:orderbooks coin]) next-book)))
                                 next-state (cond-> state
                                              project-book? (assoc-in [:orderbooks coin] next-book)
                                              (and reference-changed? (= coin (:active-asset state)))
                                              (assoc-in [:orderbook-ui :net-size-reference]
                                                        (when (get-in state [:orderbook-ui :net-size?]) reference)))]
                             (if (and project-book? (= coin (:active-asset next-state)))
                               (order-form-context-sync/reconcile-active-order-form next-state)
                               next-state)))}))))

(defn- stale-snapshot?
  "Whether an incoming update would drag the stored book backwards in time.

   Once `l2` deltas are flowing the stored book is usually newer than the throttled
   `l2Book` snapshot, and replaying the older one would make the ladder stutter."
  [coin incoming-time]
  (let [stored-time (get-in @orderbook-state [:books coin :timestamp])]
    (and (number? stored-time)
         (number? incoming-time)
         (< incoming-time stored-time))))

(defn- active-book-significant-figures
  [coin]
  (or (get-in @orderbook-state [:subscriptions coin :nSigFigs])
      (get-in @orderbook-state [:l2-subscriptions coin :s])))

(defn create-orderbook-data-handler [store]
  (fn [data]
    (when (and (map? data) (= (:channel data) "l2Book"))
      (let [book-data (:data data)
            coin (:coin book-data)
            levels (:levels book-data)]
        (when (and coin levels (>= (count levels) 2)
                   (l2/grouped-levels-compatible?
                    (active-book-significant-figures coin)
                    levels))
          (when-not (stale-snapshot? coin (:time book-data))
            (publish-book! store coin (first levels) (second levels) (:time book-data))))))))

(defonce ^:private l2-decode-chain (atom nil))

(defn reset-l2-decode-chain! []
  (reset! l2-decode-chain nil))

(defn- active-l2-subscription?
  [coin]
  (let [subscription (get-in @orderbook-state [:l2-subscriptions coin])]
    (and (= l2/channel (:type subscription))
         (= coin (:c subscription)))))

(defn- acknowledged-l2-subscription?
  [coin {:keys [socket-id l2-subscribe-acks]}]
  (let [acknowledgement (get l2-subscribe-acks coin)
        subscription (:subscription acknowledgement)]
    (or (not= socket-id (:socket-id acknowledgement))
        (= (get-in @orderbook-state [:l2-subscriptions coin])
           (l2/build-subscription coin {:nSigFigs (:s subscription)})))))

(defn- active-l2-context?
  [coin {:keys [socket-id] :as context} generation]
  (and (= generation (get-in @orderbook-state [:l2-generations coin]))
       (or (nil? socket-id)
           (and (= socket-id (:active-socket-id @ws-client/runtime-view))
                (active-l2-subscription? coin)
                (acknowledged-l2-subscription? coin context)))))

(defn- record-l2-book-applied!
  [coin exchange-at-ms {:keys [recv-at-ms socket-id] :as context} generation]
  (when (and (active-l2-context? coin context generation)
             (number? recv-at-ms)
             (some? socket-id))
    (let [s (get-in @orderbook-state [:l2-subscriptions coin :s])]
      (ws-client/publish-control!
       (cond-> {:msg/type :evt/l2-book-applied
                :ts recv-at-ms
                :recv-at-ms recv-at-ms
                :socket-id socket-id
                :coin coin
                :exchange-at-ms exchange-at-ms}
         (some? s) (assoc :s s))))))

(defn- stale-l2-sides?
  [coin incoming-time]
  (let [sides-time (get-in @orderbook-state [:l2-sides-at-ms coin])]
    (and (number? sides-time)
         (< incoming-time sides-time))))

(defn- l2-sides-from-current-socket?
  [coin {:keys [socket-id]}]
  (or (nil? socket-id)
      (= socket-id (get-in @orderbook-state [:l2-sides-socket-ids coin]))))

(defn- recover-grouped-l2!
  [coin {:keys [socket-id]}]
  (let [subscription (get-in @orderbook-state [:l2-subscriptions coin])
        recovery-token [socket-id subscription]]
    (when (and (some? socket-id)
               (l2/grouped-significant-figures? (:s subscription))
               (not= recovery-token (get-in @orderbook-state [:l2-recovery-tokens coin])))
      (swap! orderbook-state assoc-in [:l2-recovery-tokens coin] recovery-token)
      (send-unsubscribe! subscription)
      (send-subscribe! subscription))))

(defn- quarantine-incompatible-l2!
  [coin timestamp {:keys [socket-id] :as context}]
  (swap! orderbook-state
         (fn [state]
           (-> state
               (update :l2-sides dissoc coin)
               (assoc-in [:l2-sides-at-ms coin] timestamp)
               (update :l2-seed-at-ms dissoc coin)
               (assoc-in [:l2-sides-socket-ids coin] socket-id)
               (update-in [:l2-generations coin] (fnil inc 0)))))
  (recover-grouped-l2! coin context))

(defn- apply-l2-delta! [store delta context generation]
  (let [coin (:coin delta)
        timestamp (:time delta)
        sides (get-in @orderbook-state [:l2-sides coin])]
    (when (and (string? coin) (number? timestamp) sides
               (active-l2-context? coin context generation))
      (cond
        (not (l2-sides-from-current-socket? coin context))
        (swap! orderbook-state invalidate-l2-sides coin)

        (stale-l2-sides? coin timestamp)
        nil

        (= timestamp (get-in @orderbook-state [:l2-seed-at-ms coin]))
        nil

        :else
        (let [next-sides (l2/apply-delta sides delta)]
          (if-not (l2/grouped-levels-compatible?
                   (get-in @orderbook-state [:l2-subscriptions coin :s])
                   next-sides)
            (quarantine-incompatible-l2! coin timestamp context)
            (do
              (swap! orderbook-state
                     (fn [state]
                       (-> state
                           (assoc-in [:l2-sides coin] next-sides)
                           (assoc-in [:l2-sides-at-ms coin] timestamp))))
              (when-not (stale-snapshot? coin timestamp)
                (publish-book! store coin (first next-sides) (second next-sides) timestamp)
                (record-l2-book-applied! coin timestamp context generation)))))))))

(defn- queue-l2-delta! [store inflate-fn blob context generations]
  (swap! l2-decode-chain
         (fn [chain]
           (-> (or chain (js/Promise.resolve nil))
               (.then (fn [_] (inflate-fn blob)))
               (.then (fn [text]
                        (when-let [delta (l2/parse-delta text)]
                          (apply-l2-delta! store delta context (get generations (:coin delta))))
                        nil))
               (.catch (fn [error]
                         (telemetry/log! "Failed to apply l2 order book delta:" error)
                         nil))))))

(defn- queue-uncompressed-l2-delta! [store delta context generation]
  (swap! l2-decode-chain
         (fn [chain]
           (-> (or chain (js/Promise.resolve nil))
               (.then (fn [_]
                        (apply-l2-delta! store delta context generation)
                        nil))
               (.catch (fn [error]
                         (telemetry/log! "Failed to apply l2 order book delta:" error)
                         nil))))))

(defn- apply-l2-snapshot! [store snapshot context generation]
  (let [coin (:coin snapshot)
        timestamp (:time snapshot)
        levels (:levels snapshot)]
    (when (and (string? coin) (number? timestamp) levels (>= (count levels) 2)
               (active-l2-context? coin context generation)
               (or (not (l2-sides-from-current-socket? coin context))
                   (not (stale-l2-sides? coin timestamp))))
      (cond
        (not (l2/grouped-levels-compatible?
              (get-in @orderbook-state [:l2-subscriptions coin :s])
              levels))
        (quarantine-incompatible-l2! coin timestamp context)

        :else
        (let [[bids asks] (l2/snapshot-sides snapshot)
              next-state (swap! orderbook-state
                                (fn [state]
                                  (-> state
                                      (assoc-in [:l2-sides coin] [bids asks])
                                      (assoc-in [:l2-sides-at-ms coin] timestamp)
                                      (assoc-in [:l2-seed-at-ms coin] timestamp)
                                      (assoc-in [:l2-sides-socket-ids coin] (:socket-id context))
                                      (update-in [:l2-generations coin] (fnil inc 0)))))
              next-generation (get-in next-state [:l2-generations coin])]
          (when-not (stale-snapshot? coin timestamp)
            (publish-book! store coin bids asks timestamp)
            (record-l2-book-applied! coin timestamp context next-generation)))))))

(defn create-l2-data-handler
  "Handler for the fast incremental `l2` channel.

   `inflate-fn` is injected so the decode boundary stays substitutable; it takes the
   base64 raw-DEFLATE blob and returns a Promise of the decompressed text."
  ([store] (create-l2-data-handler store platform/inflate-raw-base64!))
  ([store inflate-fn]
   (fn [data]
     (when (and (map? data) (= (:channel data) l2/channel))
       (let [payload (:data data)
             context (model/envelope-context data)
             generations (:l2-generations @orderbook-state)]
         (if-let [snapshot (l2/snapshot-payload payload)]
           (apply-l2-snapshot! store snapshot context (get generations (:coin snapshot)))
           (if-let [delta (l2/uncompressed-delta payload)]
             (queue-uncompressed-l2-delta! store delta context (get generations (:coin delta)))
             (when-let [blob (l2/delta-blob payload)]
               (queue-l2-delta! store inflate-fn blob context generations)))))))))

(defn get-subscriptions []
  (:subscriptions @orderbook-state))

(defn init! [store]
  (telemetry/log! "Order book subscription module initialized")
  (ws-client/register-handler! "l2Book" (create-orderbook-data-handler store))
  (ws-client/register-handler! l2/channel (create-l2-data-handler store)))
