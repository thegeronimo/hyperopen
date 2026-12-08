(ns hyperopen.vaults.detail.benchmarks-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is use-fixtures]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.actions :as portfolio-actions]
            [hyperopen.vaults.detail.benchmarks :as benchmarks]
            [hyperopen.vaults.detail.performance :as performance]
            [hyperopen.views.vaults.detail-vm.cache :as cache]
            [hyperopen.views.vaults.detail-vm.chart-section :as chart-section]
            [hyperopen.views.vaults.detail.chart :as chart]))

(defn- reset-detail-caches!
  []
  (cache/reset-cache!)
  (benchmarks/reset-vault-detail-benchmarks-cache!))

(use-fixtures :each
  (fn [f]
    (reset-detail-caches!)
    (f)
    (reset-detail-caches!)))

(def ^:private day-ms
  86400000)

(def ^:private base-time-ms
  1700000000000)

(def ^:private range-gen
  (gen/elements [:day :week :month :three-month :six-month :one-year :two-year]))

(defn- close?
  [a b]
  (< (js/Math.abs (- a b)) 1e-6))

(def ^:private candles-gen
  (gen/let [steps (gen/vector (gen/tuple (gen/choose 1 30)
                                         (gen/double* {:infinite? false :NaN? false
                                                       :min 0.5 :max 10000}))
                              1 12)]
    (loop [remaining steps
           time-ms base-time-ms
           acc []]
      (if (empty? remaining)
        acc
        (let [[gap close] (first remaining)
              time-ms* (+ time-ms (* gap day-ms))]
          (recur (rest remaining)
                 time-ms*
                 (conj acc {:t time-ms* :c close})))))))

(def ^:private market-case-gen
  (gen/let [candles candles-gen
            cutoff-offset-days (gen/choose -5 400)
            span-days (gen/choose 0 400)
            strategy-lag-days (gen/choose 1 50)
            range-key range-gen]
    (let [cutoff (+ base-time-ms (* cutoff-offset-days day-ms))]
      {:candles candles
       :range range-key
       :cutoff cutoff
       :window-end (+ cutoff (* span-days day-ms))
       :strategy-start (+ cutoff (* strategy-lag-days day-ms))})))

(defn- expected-market-returns
  [candles cutoff window-end]
  (let [at-or-before (last (filter #(<= (:t %) cutoff) candles))
        anchor (or at-or-before (first candles))
        anchor-time (if at-or-before cutoff (:t anchor))]
    (if (> anchor-time window-end)
      []
      (into [{:time-ms anchor-time :value 0}]
            (keep (fn [{:keys [t c]}]
                    (when (and (> t anchor-time) (<= t window-end))
                      {:time-ms t
                       :value (* 100 (- (/ c (:c anchor)) 1))})))
            candles))))

(defn- market-benchmark-points
  [{:keys [candles range cutoff window-end strategy-start]} strategy-points]
  (let [interval (:interval (portfolio-actions/returns-benchmark-candle-request range))
        state {:candles {"BTC" {interval candles}}
               :vaults {:merged-index-rows []}}
        strategy-points* (or strategy-points [{:time-ms strategy-start :value 0}])]
    (get (benchmarks/benchmark-cumulative-return-points-by-coin
          state
          range
          ["BTC"]
          strategy-points*
          {:cutoff-ms cutoff :window-end-ms window-end})
         "BTC")))

(defn- points-match?
  [expected actual]
  (and (= (count expected) (count actual))
       (every? true?
               (map (fn [e a]
                      (and (= (:time-ms e) (:time-ms a))
                           (close? (:value e) (:value a))))
                    expected
                    actual))))

(defn- round-to-hundredths
  [value]
  (/ (js/Math.round (* value 100)) 100))

(deftest market-benchmark-is-anchored-to-the-strategy-window-cutoff-property-test
  (let [property (prop/for-all [c market-case-gen]
                   (let [expected (mapv #(update % :value round-to-hundredths)
                                        (expected-market-returns (:candles c) (:cutoff c) (:window-end c)))]
                     (points-match? expected (market-benchmark-points c nil))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest market-benchmark-ignores-where-the-strategy-series-starts-property-test
  (let [property (prop/for-all [c market-case-gen
                                other-start-days (gen/choose 1 300)
                                extra-points (gen/choose 0 4)]
                   (let [other-start (+ (:cutoff c) (* other-start-days day-ms))
                         other-points (mapv (fn [idx]
                                              {:time-ms (+ other-start (* idx day-ms)) :value 0})
                                            (range (inc extra-points)))]
                     (= (market-benchmark-points c nil)
                        (market-benchmark-points c other-points))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest cached-benchmark-points-follow-the-strategy-window-property-test
  (let [property (prop/for-all [c market-case-gen
                                shift-days (gen/choose 1 60)]
                   (cache/reset-cache!)
                   (let [interval (:interval (portfolio-actions/returns-benchmark-candle-request (:range c)))
                         state {:candles {"BTC" {interval (:candles c)}}
                                :vaults {:merged-index-rows []}}
                         strategy-points [{:time-ms (:strategy-start c) :value 0}]
                         first-window {:cutoff-ms (:cutoff c) :window-end-ms (:window-end c)}
                         second-window {:cutoff-ms (+ (:cutoff c) (* shift-days day-ms))
                                        :window-end-ms (:window-end c)}
                         cached (fn [window]
                                  (cache/cached-benchmark-points-by-coin
                                   state (:range c) ["BTC"] strategy-points window))
                         direct (fn [window]
                                  (benchmarks/benchmark-cumulative-return-points-by-coin
                                   state (:range c) ["BTC"] strategy-points window))]
                     (cached first-window)
                     (= (direct second-window) (cached second-window))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private time-presence-gen
  (gen/elements [:explicit :derived]))

(def ^:private series-set-gen
  (gen/let [series-count (gen/choose 1 3)
            series (gen/vector
                    (gen/let [gaps (gen/vector (gen/choose 1 1000) 1 8)
                              start (gen/choose 0 5000)
                              values (gen/vector (gen/double* {:infinite? false :NaN? false
                                                               :min -100 :max 100})
                                                 8)
                              presence time-presence-gen]
                      {:presence presence
                       :points (vec (map (fn [time-ms value] {:time-ms time-ms :value value})
                                         (reductions + start gaps)
                                         values))})
                    series-count)]
    series))

(defn- raw-series-input
  [series-set]
  (vec (map-indexed
        (fn [idx {:keys [presence points]}]
          {:id (if (zero? idx) :strategy (keyword (str "benchmark-" idx)))
           :raw-points (if (= :explicit presence)
                         (mapv #(assoc % :has-time-ms? true) points)
                         points)})
        series-set)))

(deftest chart-x-ratios-follow-the-shared-time-domain-property-test
  (let [property (prop/for-all [series-set series-set-gen]
                   (let [model (chart/build-chart-model {:selected-series :returns
                                                         :raw-series (raw-series-input series-set)})
                         all-times (mapcat #(map :time-ms (:points %)) series-set)
                         t-min (apply min all-times)
                         t-max (apply max all-times)
                         span (if (= t-min t-max) 1 (- t-max t-min))]
                     (every? true?
                             (map (fn [{:keys [points]} modeled]
                                    (and (= (count points) (count (:points modeled)))
                                         (every? true?
                                                 (map (fn [point modeled-point]
                                                        (close? (/ (- (:time-ms point) t-min) span)
                                                                (:x-ratio modeled-point)))
                                                      points
                                                      (:points modeled)))))
                                  series-set
                                  (:series model)))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private returns-range-months
  {:three-month 3 :six-month 6 :one-year 12 :two-year 24})

(defn- months-before
  [time-ms months]
  (let [date (js/Date. time-ms)]
    (js/Date.UTC (.getUTCFullYear date)
                 (- (.getUTCMonth date) months)
                 (.getUTCDate date)
                 (.getUTCHours date)
                 (.getUTCMinutes date)
                 (.getUTCSeconds date)
                 (.getUTCMilliseconds date))))

(def ^:private returns-context-case-gen
  (gen/let [steps (gen/vector (gen/tuple (gen/choose 5 40)
                                         (gen/double* {:infinite? false :NaN? false
                                                       :min 1 :max 1e6})
                                         (gen/double* {:infinite? false :NaN? false
                                                       :min -1e5 :max 1e5}))
                              3 30)
            range-key (gen/elements (keys returns-range-months))
            direct-count (gen/choose 1 3)]
    (let [times (reductions + base-time-ms (map #(* day-ms (first %)) steps))
          rows (mapv (fn [time-ms [_ account pnl]]
                       {:time-ms time-ms :account account :pnl pnl})
                     (rest times)
                     steps)]
      {:rows rows :range range-key :direct-count direct-count})))

(defn- returns-details
  [{:keys [rows range direct-count]}]
  (let [history (fn [k] (mapv (fn [row] [(:time-ms row) (get row k)]) rows))
        tail (fn [k] (vec (take-last direct-count (history k))))]
    {:portfolio {:all-time {:accountValueHistory (history :account)
                            :pnlHistory (history :pnl)}
                 range {:accountValueHistory (tail :account)
                        :pnlHistory (tail :pnl)}}}))

(deftest returns-history-context-windows-the-all-time-history-property-test
  (let [property (prop/for-all [c returns-context-case-gen]
                   (let [rows (:rows c)
                         cutoff (months-before (:time-ms (last rows))
                                               (get returns-range-months (:range c)))
                         anchor (last (filter #(<= (:time-ms %) cutoff) rows))
                         inside (filterv #(> (:time-ms %) cutoff) rows)
                         window (if anchor
                                  (into [(assoc anchor :time-ms cutoff)] inside)
                                  inside)
                         base-pnl (:pnl (first window))
                         context (performance/returns-history-context {} (returns-details c) (:range c))
                         account-rows (get-in context [:summary :accountValueHistory])
                         pnl-rows (get-in context [:summary :pnlHistory])]
                     (and (= :windowed-all-time (:returns-source context))
                          (= cutoff (:cutoff-ms context))
                          (= (some? anchor) (:complete-window? context))
                          (= (mapv :time-ms window) (mapv first account-rows))
                          (every? true? (map (fn [row [_ v]] (close? (:account row) v)) window account-rows))
                          (every? true? (map (fn [row [_ v]] (close? (- (:pnl row) base-pnl) v))
                                             window pnl-rows))
                          (= (:time-ms (first window)) (:first-time-ms context))
                          (= (:time-ms (last rows)) (:last-time-ms context))
                          (= (count window) (:point-count context)))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest chart-series-data-takes-returns-from-the-returns-summary-property-test
  (let [property (prop/for-all [chart-rows (gen/vector (gen/tuple (gen/choose 1 1000)
                                                                  (gen/choose -1000 1000))
                                                       1 8)
                                returns-rows (gen/vector (gen/tuple (gen/choose 1 1000)
                                                                    (gen/choose -1000 1000))
                                                         1 8)]
                   (let [summary-of (fn [rows]
                                      {:accountValueHistory (mapv (fn [[t v]] [t (+ 1000 v)]) rows)
                                       :pnlHistory (mapv (fn [[t v]] [t v]) rows)})
                         chart-summary (summary-of (sort-by first chart-rows))
                         returns-summary (summary-of (sort-by first returns-rows))
                         combined (performance/chart-series-data {} chart-summary returns-summary)]
                     (and (= (:returns (performance/chart-series-data {} returns-summary))
                             (:returns combined))
                          (= (:account-value (performance/chart-series-data {} chart-summary))
                             (:account-value combined))
                          (= (:pnl (performance/chart-series-data {} chart-summary))
                             (:pnl combined)))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- expected-strategy-window
  [rows range-key]
  (let [cutoff (months-before (:time-ms (last rows)) (get returns-range-months range-key))
        anchor (last (filter #(<= (:time-ms %) cutoff) rows))
        inside (filterv #(> (:time-ms %) cutoff) rows)]
    (if anchor
      (into [(assoc anchor :time-ms cutoff)] inside)
      inside)))

(def ^:private section-case-gen
  (gen/let [c returns-context-case-gen
            candle-start-days (gen/choose -60 400)
            candle-steps (gen/vector (gen/tuple (gen/choose 3 25)
                                                (gen/double* {:infinite? false :NaN? false
                                                              :min 0.5 :max 10000}))
                                     1 40)]
    (assoc c :candles (vec (rest (reductions (fn [{:keys [t]} [gap close]]
                                               {:t (+ t (* gap day-ms)) :c close})
                                             {:t (+ base-time-ms (* candle-start-days day-ms))}
                                             candle-steps))))))

(defn- returns-chart-section-for
  [{:keys [range candles]} details]
  (let [interval (:interval (portfolio-actions/returns-benchmark-candle-request range))
        state {:vaults-ui {:detail-returns-benchmark-coins ["BTC"]
                           :detail-returns-benchmark-search ""}
               :asset-selector {:markets [{:coin "BTC" :symbol "BTC" :dex "hl"
                                           :market-type :perp :openInterest 1000}]}
               :candles {"BTC" {interval candles}}
               :vaults {:merged-index-rows []}}]
    (binding [performance/*compute-metrics-sync* (constantly nil)]
      (chart-section/build-vault-detail-chart-section
       state range :about :returns details nil
       {:return-for-range (constantly nil)}
       "Vault"
       {:preset range}))))

(deftest vault-detail-returns-chart-draws-strategy-and-benchmarks-over-the-windowed-all-time-history-property-test
  (let [property (prop/for-all [c section-case-gen]
                   (reset-detail-caches!)
                   (let [section (returns-chart-section-for c (returns-details c))
                         [strategy benchmark] (get-in section [:chart :series])
                         window (expected-strategy-window (:rows c) (:range c))
                         expected-benchmark (mapv #(update % :value round-to-hundredths)
                                                  (expected-market-returns (:candles c)
                                                                           (months-before (:time-ms (last (:rows c)))
                                                                                          (get returns-range-months (:range c)))
                                                                           (:time-ms (last (:rows c)))))]
                     (and (= :returns (get-in section [:chart :selected-series]))
                          (= :strategy (:id strategy))
                          (= (mapv :time-ms window) (mapv :time-ms (:points strategy)))
                          (points-match? expected-benchmark (:points benchmark)))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private month-only-case-gen
  (gen/let [end-days (gen/choose 0 400)
            offsets (gen/fmap (comp vec sort distinct)
                              (gen/vector (gen/choose 1 29) 1 10))
            values (gen/vector (gen/tuple (gen/double* {:infinite? false :NaN? false
                                                        :min 1 :max 1e6})
                                          (gen/double* {:infinite? false :NaN? false
                                                        :min -1e5 :max 1e5}))
                               11)
            range-key (gen/elements [:day :week :three-month :six-month :one-year :two-year])
            candle-lead-days (gen/choose 31 800)
            candle-steps (gen/vector (gen/tuple (gen/choose 1 10)
                                                (gen/double* {:infinite? false :NaN? false
                                                              :min 0.5 :max 10000}))
                                     1 40)]
    (let [last-time (+ base-time-ms (* end-days day-ms))
          times (conj (mapv #(- last-time (* % day-ms)) (reverse offsets)) last-time)
          rows (mapv (fn [time-ms [account pnl]] {:time-ms time-ms :account account :pnl pnl})
                     times
                     values)]
      {:rows rows
       :range range-key
       :candles (vec (rest (reductions (fn [{:keys [t]} [gap close]]
                                         {:t (+ t (* gap day-ms)) :c close})
                                       {:t (- last-time (* candle-lead-days day-ms))}
                                       candle-steps)))})))

(defn- month-only-details
  [rows]
  {:portfolio {:month {:accountValueHistory (mapv (juxt :time-ms :account) rows)
                       :pnlHistory (mapv (juxt :time-ms :pnl) rows)}}})

(deftest benchmarks-follow-the-month-window-the-strategy-falls-back-to-property-test
  (let [property (prop/for-all [c month-only-case-gen]
                   (reset-detail-caches!)
                   (let [section (returns-chart-section-for c (month-only-details (:rows c)))
                         [strategy benchmark] (get-in section [:chart :series])
                         last-time (:time-ms (last (:rows c)))
                         expected-benchmark (mapv #(update % :value round-to-hundredths)
                                                  (expected-market-returns (:candles c)
                                                                           (- last-time (* 30 day-ms))
                                                                           last-time))]
                     (and (= (mapv :time-ms (:rows c)) (mapv :time-ms (:points strategy)))
                          (points-match? expected-benchmark (:points benchmark)))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
