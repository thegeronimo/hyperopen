(ns hyperopen.strategies.infrastructure.replay
  "Reads for a Strategies replay (HO-SPEC-015 section 10): one fresh
  `metaAndAssetCtxs` for the document's dex (with market categories when the
  universe is chosen by filter), then one hourly `candleSnapshot` per
  universe coin, then the pure replay.

  A candle read of many weeks weighs 20 plus one per 60 candles of the 1200
  per-minute `/info` budget the app shares, so every read takes its weight
  from the Strategies budget first and at most two are in flight. A full
  stock universe over eight weeks therefore takes several minutes. Every
  read runs at low priority with caching disabled. A coin whose candles fail
  to load has no snapshots, so the evaluator excludes it; such coins are
  listed under `:failed-coins`. The universe is today's: markets delisted
  since are not replayed."
  (:require [hyperopen.api.default.state :as api-state]
            [hyperopen.api.endpoints.market :as market]
            [hyperopen.platform :as platform]
            [hyperopen.strategies.application.replay :as replay]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.application.snapshots :as snapshots]
            [hyperopen.strategies.infrastructure.info-budget :as budget]
            [hyperopen.strategies.infrastructure.reads :as reads]))

(def max-in-flight 2)
(def start-gap-ms 250)
(def max-weeks 26)
(def ^:private bars-per-week 168)

(defn- delay! [ms]
  (js/Promise. (fn [resolve _] (platform/set-timeout! resolve ms))))

(defn paced-all!
  "Call `(f item)` for every item with at most `in-flight` calls pending and
  starts at least `gap-ms` apart. Resolves to the results in item order."
  [items f {:keys [in-flight gap-ms wait!]}]
  (let [items (vec items)
        n (count items)
        next-index (atom 0)
        results (atom (vec (repeat n nil)))
        gate (atom (js/Promise.resolve nil))
        claim-start! (fn []
                       (let [ready @gate]
                         (reset! gate (.then ready #(wait! gap-ms)))
                         ready))
        worker (fn worker []
                 (let [[i _] (swap-vals! next-index inc)]
                   (if (>= i n)
                     (js/Promise.resolve nil)
                     (-> (claim-start!)
                         (.then #(f (nth items i)))
                         (.then (fn [result]
                                  (swap! results assoc i result)
                                  (worker)))))))]
    (-> (js/Promise.all (clj->js (repeatedly (min in-flight n) worker)))
        (.then (fn [_] @results)))))

(defn- fresh-opts [kind & parts]
  {:cache-ttl-ms 0 :priority :low :dedupe-key (into [:strategies-replay kind] parts)})

(defn- read-categories!
  [post-info! acquire! now-ms]
  (-> (acquire! (:annotations budget/weights))
      (.then (fn [_] (post-info! {"type" "perpConciseAnnotations"} (fresh-opts :annotations now-ms))))
      (.then (fn [response]
               (let [categories (snapshots/annotation-categories response)]
                 (when (empty? categories)
                   (throw (js/Error. "Replay: market categories (perpConciseAnnotations) came back empty")))
                 categories)))))

(defn- read-markets!
  "The replay's markets: `coins` when given, else the dex's markets passing
  `universe-filter` (categories are read for it), else the whole dex."
  [post-info! acquire! {:keys [dex coins universe-filter parameters]} now-ms]
  (let [select? (and (empty? coins) (some? universe-filter))]
    (-> (js/Promise.all
         #js [(-> (acquire! (:meta-and-asset-ctxs budget/weights))
                  (.then (fn [_] (market/request-meta-and-asset-ctxs! post-info! dex (fresh-opts :markets dex now-ms)))))
              (if select? (read-categories! post-info! acquire! now-ms) (js/Promise.resolve nil))])
        (.then (fn [results]
                 (let [[response categories] (array-seq results)
                       markets (snapshots/normalize-markets response dex categories)]
                   (cond
                     (seq coins) (select-keys markets coins)
                     select? (select-keys markets (reads/select-universe markets universe-filter parameters))
                     :else markets)))))))

(defn- read-candles!
  "Reads two weeks of hourly candles beyond the replayed ones, so the oldest
  replayed week still sees the whole of its previous weekend for the volume
  floor."
  [post-info! acquire! coin weeks now-ms]
  (let [bars (* bars-per-week (+ 2 weeks))]
    (-> (acquire! (budget/candle-weight bars))
        (.then (fn [_]
                 (market/request-candle-snapshot! post-info! (constantly now-ms) coin
                                                  (merge {:interval :1h
                                                          :bars bars
                                                          :end-time-ms now-ms}
                                                         (fresh-opts :candles coin now-ms)))))
        (.then (fn [rows] [coin (when (sequential? rows) (vec rows))]))
        (.catch (fn [_] [coin nil])))))

(defn- error-promise [message]
  (js/Promise.reject (js/Error. message)))

(defn run-replay!
  "Replay the sleeve `sleeve-id` over the last `weeks` complete zone weeks
  before `now-ms` (capped at `max-weeks`). Resolves to `{:runs [...]
  :failed-coins [...]}`; rejects when the sleeve or its document is missing.
  `deps` is optional (tests): `{:post-info! :wait! :acquire!}`; with an
  injected `post-info!` and no `:acquire!` the reads are not budgeted."
  ([store params]
   (run-replay! store params {}))
  ([store {:keys [sleeve-id weeks now-ms dex coins universe-filter parameters]} deps]
   (let [post-info! (or (:post-info! deps) api-state/post-info!)
         acquire! (or (:acquire! deps) (if (:post-info! deps) budget/unbudgeted budget/acquire!))
         wait! (or (:wait! deps) delay!)
         state @store
         sleeve (sleeves/sleeve state sleeve-id)
         document (sleeves/document-for-sleeve state sleeve)
         weeks* (min max-weeks (max 1 (or weeks 1)))
         dex* (or dex (get-in document [:universe :dex]) "")]
     (cond
       (nil? sleeve) (error-promise (str "Replay: sleeve " (pr-str sleeve-id) " was not found."))
       (nil? document) (error-promise (str "Replay: the strategy document for sleeve " (pr-str sleeve-id) " was not found."))
       (not (number? now-ms)) (error-promise "Replay: now-ms is required.")
       :else
       (-> (read-markets! post-info! acquire! {:dex dex* :coins coins :universe-filter universe-filter
                                               :parameters (or parameters (:parameters sleeve))}
                          now-ms)
           (.then (fn [markets]
                    (-> (paced-all! (keys markets) #(read-candles! post-info! acquire! % weeks* now-ms)
                                    {:in-flight max-in-flight :gap-ms start-gap-ms :wait! wait!})
                        (.then (fn [pairs]
                                 (let [candles (into {} (filter second) pairs)]
                                   {:runs (replay/replay-runs {:document document
                                                               :sleeve sleeve
                                                               :candles candles
                                                               :markets markets
                                                               :week-anchors (replay/week-anchors document now-ms weeks*)
                                                               :now-ms now-ms})
                                    :failed-coins (vec (sort (keep (fn [[coin rows]] (when-not rows coin)) pairs)))})))))))))))
