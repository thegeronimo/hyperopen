(ns hyperopen.strategies.infrastructure.reads
  "Fresh venue reads for one Strategies snapshot or exit barrier
  (HO-SPEC-015 sections 3, 4, 7 and 10).

  Every request goes through the shared `post-info!` request policy with
  caching disabled and a barrier-scoped dedupe key, so the result is an
  observation taken for THIS step rather than a UI read that happened to be
  cached or in flight. Every request first takes its weight from the
  Strategies budget (`info-budget`), because the app shares Hyperliquid's
  /info weight budget (1200 per minute per IP) with every other screen and a
  full trade.xyz stock universe is about a hundred markets. A live snapshot
  reads every book first, so the prices share one moment, and the trades
  that date each market's last print after. Nothing here touches the app
  store or dispatches."
  (:require [hyperopen.api.default.state :as api-state]
            [hyperopen.api.endpoints.market :as market-endpoints]
            [hyperopen.platform :as platform]
            [hyperopen.strategies.application.snapshots :as snapshots]
            [hyperopen.strategies.domain.expressions :as expressions]
            [hyperopen.strategies.infrastructure.info-budget :as budget]))

(def max-coins-in-flight 6)
(def ^:private hour-ms 3600000)
(def ^:private reconstruct-bars 3)
(def ^:private prior-volume-lead-hours
  "Hours read before a prior-volume window opens, to tell a market with no
  history at the window's start from one that simply did not trade."
  24)

(defn- error-message
  [e]
  (if (instance? js/Error e) (.-message e) (str e)))

(defn- barrier-opts
  [{:keys [run-id step-id]} coin request-kind]
  {:cache-ttl-ms 0
   :priority :high
   :dedupe-key [:strategies-barrier run-id step-id coin request-kind]})

(defn- acquire-fn
  [params]
  (or (:acquire! params) budget/acquire!))

(defn- budgeted-map
  "Resolve to a vector of `(f item)` results in item order, with at most
  `max-in-flight` calls pending and each call started only once `weight` is
  taken from `acquire!`. A rejection resolves to `(on-error item e)`."
  [items f on-error {:keys [max-in-flight acquire! weight]}]
  (let [items (vec items)
        n (count items)
        next-idx (atom 0)
        results (atom (vec (repeat n nil)))
        worker (fn worker []
                 (let [[idx _] (swap-vals! next-idx inc)]
                   (if (>= idx n)
                     (js/Promise.resolve nil)
                     (let [item (nth items idx)]
                       (-> (acquire! weight)
                           (.then (fn [_] (f item)))
                           (.catch (fn [e] (on-error item e)))
                           (.then (fn [value]
                                    (swap! results assoc idx value)
                                    (worker))))))))]
    (if (zero? n)
      (js/Promise.resolve [])
      (-> (js/Promise.all (clj->js (repeatedly (min max-in-flight n) worker)))
          (.then (fn [_] @results))))))

(defn- read-books!
  "`{coin {:book response :read-ms ms}}`, or `{:error message}` per coin."
  [post-info! params coins]
  (-> (budgeted-map coins
                    (fn [coin]
                      (-> (market-endpoints/request-l2-book-snapshot!
                           post-info! coin (barrier-opts params coin :l2-book))
                          (.then (fn [book] {:book book :read-ms (platform/now-ms)}))))
                    (fn [_ e] {:error (error-message e)})
                    {:max-in-flight max-coins-in-flight
                     :acquire! (acquire-fn params)
                     :weight (:l2-book budget/weights)})
      (.then (fn [results] (zipmap coins results)))))

(defn- read-trades!
  "`{coin trades-response}`, or `{:error message}` per coin."
  [post-info! params coins]
  (-> (budgeted-map coins
                    (fn [coin]
                      (-> (post-info! {"type" "recentTrades" "coin" coin}
                                      (barrier-opts params coin :recent-trades))
                          (.then (fn [trades] {:trades trades}))))
                    (fn [_ e] {:error (error-message e)})
                    {:max-in-flight max-coins-in-flight
                     :acquire! (acquire-fn params)
                     :weight (:recent-trades budget/weights)})
      (.then (fn [results] (zipmap coins results)))))

(defn- live-snapshot
  [{:keys [book read-ms error]} trades depth-window-bps books-only?]
  (if error
    {:mid nil :provenance :live :error error}
    (let [snapshot (snapshots/book->snapshot book (:trades trades)
                                             {:now-ms read-ms :depth-window-bps depth-window-bps})]
      (cond-> snapshot
        books-only? (dissoc :last-trade-age-ms)
        (and (not books-only?) (:error trades)) (assoc :error (str "recentTrades: " (:error trades)))))))

(defn- read-live-coins!
  "Books for every coin first, then (unless `books-only?`) the trades that
  date each market's last print, each aged against its own book's read time."
  [post-info! {:keys [books-only? depth-window-bps] :as params} coins]
  (-> (read-books! post-info! params coins)
      (.then (fn [books]
               (-> (if books-only?
                     (js/Promise.resolve {})
                     (read-trades! post-info! params (filterv #(not (:error (get books %))) coins)))
                   (.then (fn [trades]
                            (into {}
                                  (map (fn [coin]
                                         [coin (live-snapshot (get books coin) (get trades coin)
                                                              depth-window-bps books-only?)]))
                                  coins))))))))

(defn- read-reconstructed-coins!
  [post-info! {:keys [at-ms] :as params} coins]
  (-> (budgeted-map coins
                    (fn [coin]
                      (-> (market-endpoints/request-candle-snapshot!
                           post-info! platform/now-ms coin
                           (merge (barrier-opts params coin :candle)
                                  {:interval :1h
                                   :bars reconstruct-bars
                                   :end-time-ms (+ at-ms hour-ms)}))
                          (.then (fn [candles] (snapshots/candle->snapshot candles at-ms)))))
                    (fn [_ e] {:mid nil :provenance :reconstructed :error (error-message e)})
                    {:max-in-flight max-coins-in-flight
                     :acquire! (acquire-fn params)
                     :weight (budget/candle-weight reconstruct-bars)})
      (.then (fn [results] (zipmap coins results)))))

(defn- prior-volume-bars
  [{:keys [from-ms to-ms]}]
  (+ prior-volume-lead-hours (js/Math.ceil (/ (- to-ms from-ms) hour-ms))))

(defn- read-prior-volumes!
  "`{coin {:prior-volume-usd usd}}` (usd nil without history at the window's
  start), or `{:prior-volume-error message}` per coin, for the previous
  cycle's window `{:from-ms :to-ms}`."
  [post-info! params {:keys [from-ms to-ms] :as window} coins]
  (let [bars (prior-volume-bars window)]
    (-> (budgeted-map coins
                      (fn [coin]
                        (-> (market-endpoints/request-candle-snapshot!
                             post-info! platform/now-ms coin
                             (merge (assoc (barrier-opts params coin :prior-volume) :priority :low)
                                    {:interval :1h :bars bars :end-time-ms to-ms}))
                            (.then (fn [candles]
                                     {:prior-volume-usd (snapshots/candles->prior-volume candles from-ms to-ms)}))))
                      (fn [_ e] {:prior-volume-error (error-message e)})
                      {:max-in-flight max-coins-in-flight
                       :acquire! (acquire-fn params)
                       :weight (budget/candle-weight bars)})
        (.then (fn [results] (zipmap coins results))))))

(defn- provenance-of
  [mode]
  (if (= :reconstruct mode) :reconstructed :live))

(defn- read-coins!
  [post-info! {:keys [mode prior-volume] :as params} coins]
  (-> (if (= :reconstruct mode)
        (read-reconstructed-coins! post-info! params coins)
        (read-live-coins! post-info! params coins))
      (.then (fn [by-coin]
               (if (and (number? (:from-ms prior-volume)) (number? (:to-ms prior-volume)))
                 (-> (read-prior-volumes! post-info! params prior-volume
                                          (filterv #(not (:error (get by-coin %))) coins))
                     (.then (fn [volumes]
                              (into {} (map (fn [[coin snapshot]] [coin (merge snapshot (get volumes coin))])) by-coin))))
                 by-coin)))))

(defn- unlisted-snapshot
  [provenance]
  {:mid nil :provenance provenance :error "Market not listed on the dex" :unlisted? true})

(defn- read-categories!
  "`{coin category}` from `perpConciseAnnotations`. Rejects when the read
  fails or names no category, so a universe chosen by category never comes
  out empty, or as the whole dex, by accident."
  [post-info! params]
  (-> ((acquire-fn params) (:annotations budget/weights))
      (.then (fn [_]
               (post-info! {"type" "perpConciseAnnotations"}
                           (barrier-opts params :all :annotations))))
      (.then (fn [response]
               (let [categories (snapshots/annotation-categories response)]
                 (when (empty? categories)
                   (throw (js/Error. "Market categories (perpConciseAnnotations) came back empty")))
                 categories)))))

(defn select-universe
  "Coins of `markets` that pass `universe-filter` under `parameters`."
  [markets universe-filter parameters]
  (mapv :coin (expressions/evaluate-universe {:universe {:filter universe-filter}}
                                             (vals markets) (or parameters {}))))

(defn read-step!
  "Read everything a snapshot or exit step needs for one barrier. `params` is
  the action's `{:run-id :step-id :kind :at-ms :mode :dex :coins
  :depth-window-bps :universe-filter :parameters :prior-volume :books-only?
  ...}`. `:mode` `:live` reads every coin's `l2Book`, then (unless
  `:books-only?`) its `recentTrades`; `:reconstruct` reads one hourly
  `candleSnapshot` per coin ending an hour after `:at-ms`. `:coins` names the
  markets; when it is nil and `:universe-filter` is given, the markets are
  those of the dex that pass the filter (market categories are read for it),
  else every market on the dex. `:prior-volume` `{:from-ms :to-ms}` adds each
  coin's traded notional over that window as `:prior-volume-usd`. Resolves
  to `{:markets {coin market} :snapshots {coin snapshot} :provenance
  :live|:reconstructed :read-at-ms ms}`. A failed coin read becomes that
  coin's `{:mid nil :provenance p :error message}` (a failed trades read
  keeps the mid and carries `:error`; a failed volume read carries
  `:prior-volume-error`). The promise rejects when the dex's
  `metaAndAssetCtxs` read fails or is malformed, when categories are needed
  and cannot be read, and when the filter selects no market. `:acquire!`
  overrides the shared weight budget."
  ([params]
   (read-step! api-state/post-info! params))
  ([post-info! {:keys [dex coins mode universe-filter parameters] :as params}]
   (let [read-at-ms (platform/now-ms)
         provenance (provenance-of mode)
         select? (and (nil? coins) (some? universe-filter))]
     (-> (js/Promise.all
          #js [(-> ((acquire-fn params) (:meta-and-asset-ctxs budget/weights))
                   (.then (fn [_]
                            (market-endpoints/request-meta-and-asset-ctxs!
                             post-info! dex (barrier-opts params dex :meta-and-asset-ctxs)))))
               (if select? (read-categories! post-info! params) (js/Promise.resolve nil))])
         (.then (fn [results]
                  (let [[response categories] (array-seq results)
                        all-markets (snapshots/normalize-markets response dex categories)]
                    (when (empty? all-markets)
                      (throw (js/Error. "Unexpected metaAndAssetCtxs response shape")))
                    (let [wanted (cond
                                   (some? coins) (vec (distinct coins))
                                   select? (select-universe all-markets universe-filter parameters)
                                   :else (vec (keys all-markets)))
                          _ (when (and select? (empty? wanted))
                              (throw (js/Error. "The strategy's universe filter selected no market on the dex")))
                          listed (filterv #(contains? all-markets %) wanted)
                          unlisted (remove #(contains? all-markets %) wanted)]
                      (-> (read-coins! post-info! params listed)
                          (.then (fn [by-coin]
                                   {:markets (select-keys all-markets wanted)
                                    :snapshots (merge (zipmap unlisted (repeat (unlisted-snapshot provenance)))
                                                      by-coin)
                                    :provenance provenance
                                    :read-at-ms read-at-ms})))))))))))
