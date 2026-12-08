(ns hyperopen.strategies.infrastructure.reads
  "Fresh venue reads for one Strategies snapshot or exit barrier
  (HO-SPEC-015 sections 4, 7 and 10).

  Every request goes through the shared `post-info!` request policy with
  caching disabled and a barrier-scoped dedupe key, so the result is an
  observation taken for THIS step rather than a UI read that happened to be
  cached or in flight. Per-coin reads are paced: at most four coins in flight
  and 150 ms between starts, because the app shares Hyperliquid's /info
  weight budget (1200 per minute per IP) with every other screen. Nothing
  here touches the app store or dispatches."
  (:require [hyperopen.api.default.state :as api-state]
            [hyperopen.api.endpoints.market :as market-endpoints]
            [hyperopen.platform :as platform]
            [hyperopen.strategies.application.snapshots :as snapshots]))

(def max-coins-in-flight 4)
(def start-gap-ms 150)
(def ^:private hour-ms 3600000)
(def ^:private reconstruct-bars 3)

(defn- error-message
  [e]
  (if (instance? js/Error e) (.-message e) (str e)))

(defn- barrier-opts
  [{:keys [run-id step-id]} coin request-kind]
  {:cache-ttl-ms 0
   :priority :high
   :dedupe-key [:strategies-barrier run-id step-id coin request-kind]})

(defn- paced-map
  "Resolve to a vector of `(f item)` results in item order, starting at most
  `max-in-flight` at once and leaving `gap-ms` between starts. `f` returns a
  promise that should not reject; a rejection resolves to `(on-error item e)`."
  [items f on-error {:keys [max-in-flight gap-ms]}]
  (let [items (vec items)
        n (count items)]
    (if (zero? n)
      (js/Promise.resolve [])
      (js/Promise.
       (fn [resolve _]
         (let [results (atom (vec (repeat n nil)))
               next-idx (atom 0)
               in-flight (atom 0)
               settled (atom 0)
               gap-pending? (atom false)]
           (letfn [(settle! [idx value]
                     (swap! results assoc idx value)
                     (swap! in-flight dec)
                     (if (= n (swap! settled inc))
                       (resolve @results)
                       (pump!)))
                   (pump! []
                     (when (and (not @gap-pending?)
                                (< @next-idx n)
                                (< @in-flight max-in-flight))
                       (let [idx @next-idx
                             item (nth items idx)]
                         (swap! next-idx inc)
                         (swap! in-flight inc)
                         (reset! gap-pending? true)
                         (platform/set-timeout! (fn []
                                                  (reset! gap-pending? false)
                                                  (pump!))
                                                gap-ms)
                         (-> (js/Promise.resolve nil)
                             (.then (fn [_] (f item)))
                             (.catch (fn [e] (on-error item e)))
                             (.then (fn [value] (settle! idx value)))))))]
             (pump!))))))))

(defn- read-live-coin!
  [post-info! params coin]
  (-> (js/Promise.all
       #js [(market-endpoints/request-l2-book-snapshot!
             post-info! coin (barrier-opts params coin :l2-book))
            (post-info! {"type" "recentTrades" "coin" coin}
                        (barrier-opts params coin :recent-trades))])
      (.then (fn [results]
               (let [[book trades] (array-seq results)]
                 (snapshots/book->snapshot book trades
                                           {:now-ms (platform/now-ms)
                                            :depth-window-bps (:depth-window-bps params)}))))))

(defn- read-reconstructed-coin!
  [post-info! {:keys [at-ms] :as params} coin]
  (-> (market-endpoints/request-candle-snapshot!
       post-info! platform/now-ms coin
       (merge (barrier-opts params coin :candle)
              {:interval :1h
               :bars reconstruct-bars
               :end-time-ms (+ at-ms hour-ms)}))
      (.then (fn [candles] (snapshots/candle->snapshot candles at-ms)))))

(defn- provenance-of
  [mode]
  (if (= :reconstruct mode) :reconstructed :live))

(defn- read-coins!
  [post-info! {:keys [mode] :as params} coins]
  (let [provenance (provenance-of mode)
        read-coin! (if (= :reconstruct mode) read-reconstructed-coin! read-live-coin!)]
    (-> (paced-map coins
                   #(read-coin! post-info! params %)
                   (fn [_ e] {:mid nil :provenance provenance :error (error-message e)})
                   {:max-in-flight max-coins-in-flight :gap-ms start-gap-ms})
        (.then (fn [results] (zipmap coins results))))))

(defn- unlisted-snapshot
  [provenance]
  {:mid nil :provenance provenance :error "Market not listed on the dex"})

(defn read-step!
  "Read everything a snapshot or exit step needs for one barrier. `params` is
  the action's `{:run-id :step-id :kind :at-ms :mode :dex :coins
  :depth-window-bps ...}`; `:mode` `:live` reads `l2Book` and `recentTrades`
  per coin, `:reconstruct` one hourly `candleSnapshot` per coin ending an
  hour after `:at-ms`. `:coins` nil means every market on the dex. Resolves
  to `{:markets {coin market} :snapshots {coin snapshot} :provenance
  :live|:reconstructed :read-at-ms ms}`. A failed coin read becomes that
  coin's `{:mid nil :provenance p :error message}`; the promise rejects only
  when the dex's `metaAndAssetCtxs` read fails or is malformed."
  ([params]
   (read-step! api-state/post-info! params))
  ([post-info! {:keys [dex coins mode] :as params}]
   (let [read-at-ms (platform/now-ms)
         provenance (provenance-of mode)]
     (-> (market-endpoints/request-meta-and-asset-ctxs!
          post-info! dex (barrier-opts params dex :meta-and-asset-ctxs))
         (.then (fn [response]
                  (let [all-markets (snapshots/normalize-markets response dex)]
                    (when (empty? all-markets)
                      (throw (js/Error. "Unexpected metaAndAssetCtxs response shape")))
                    (let [wanted (if (some? coins) (vec (distinct coins)) (vec (keys all-markets)))
                          listed (filterv #(contains? all-markets %) wanted)
                          unlisted (remove #(contains? all-markets %) wanted)]
                      (-> (read-coins! post-info! params listed)
                          (.then (fn [by-coin]
                                   {:markets (select-keys all-markets wanted)
                                    :snapshots (merge (zipmap unlisted (repeat (unlisted-snapshot provenance)))
                                                      by-coin)
                                    :provenance provenance
                                    :read-at-ms read-at-ms})))))))))))
