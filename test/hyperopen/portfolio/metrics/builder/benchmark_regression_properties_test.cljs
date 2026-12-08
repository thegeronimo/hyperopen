(ns hyperopen.portfolio.metrics.builder.benchmark-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [clojure.walk :as walk]
            [hyperopen.portfolio.application.metrics-bridge :as metrics-bridge]
            [hyperopen.portfolio.metrics :as metrics]
            [hyperopen.portfolio.metrics.builder.benchmark :as benchmark]
            [hyperopen.portfolio.worker]
            [hyperopen.views.portfolio.low-confidence :as low-confidence]
            [hyperopen.views.portfolio.vm.performance :as vm-performance]))

(def ^:private day-ms
  (* 24 60 60 1000))

(def ^:private base-day-index
  19000)

(defn- close?
  [expected actual]
  (and (number? actual)
       (<= (js/Math.abs (- expected actual))
           (* 1e-9 (max 1 (js/Math.abs expected))))))

(defn- intervals-from-gaps
  [first-day gaps returns]
  (loop [start-day first-day
         remaining (map vector gaps returns)
         acc []]
    (if-let [[gap r] (first remaining)]
      (let [end-day (+ start-day gap)]
        (recur end-day
               (rest remaining)
               (conj acc {:start-ms (* start-day day-ms)
                          :end-ms (* end-day day-ms)
                          :dt-days gap
                          :simple-return r})))
      acc)))

(defn- reference-aligned
  [intervals benchmark-rows]
  (vec (keep (fn [{:keys [start-ms end-ms simple-return]}]
               (let [in-window (keep (fn [{:keys [time-ms return]}]
                                       (when (and (> time-ms start-ms)
                                                  (<= time-ms end-ms))
                                         return))
                                     benchmark-rows)]
                 (when (seq in-window)
                   {:start-ms start-ms
                    :end-ms end-ms
                    :strategy-return simple-return
                    :benchmark-return (dec (reduce (fn [acc v] (* acc (+ 1 v))) 1 in-window))})))
             intervals)))

(def ^:private alignment-case-gen
  (gen/bind
   (gen/tuple (gen/choose 0 40)
              (gen/vector (gen/choose 1 30) 1 10))
   (fn [[offset gaps]]
     (let [span (reduce + gaps)]
       (gen/tuple
        (gen/return (+ base-day-index offset))
        (gen/return gaps)
        (gen/vector (gen/double* {:min -0.3 :max 0.3 :NaN? false :infinite? false})
                    (count gaps))
        (gen/vector (gen/tuple (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])
                               (gen/double* {:min -0.1 :max 0.1 :NaN? false :infinite? false}))
                    (inc span)))))))

(def ^:private open-gates
  {:benchmark-min-points 1
   :core-high-min-intervals 1
   :core-high-min-span-days 0})

(deftest sparse-benchmark-alignment-compounds-daily-returns-inside-each-interval-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[first-day gaps returns day-flags] alignment-case-gen]
                  (let [intervals (intervals-from-gaps first-day gaps returns)
                        benchmark-rows (vec (keep-indexed
                                             (fn [idx [present? value]]
                                               (when present?
                                                 {:time-ms (* (+ first-day idx) day-ms)
                                                  :return value}))
                                             day-flags))
                        context (benchmark/build-benchmark-context [] benchmark-rows intervals open-gates)
                        actual (:sparse-aligned-benchmark context)
                        sparse? (boolean (some #(> (:dt-days %) 1.5) intervals))
                        expected (if sparse? (reference-aligned intervals benchmark-rows) [])]
                    (and (= sparse? (:sparse-interval-history? context))
                         (= (count expected) (count actual))
                         (every? true?
                                 (map (fn [e a]
                                        (and (= (:start-ms e) (:start-ms a))
                                             (= (:end-ms e) (:end-ms a))
                                             (= (:strategy-return e) (:strategy-return a))
                                             (close? (:benchmark-return e) (:benchmark-return a))))
                                      expected
                                      actual))
                         (= (mapv :strategy-return actual) (:sparse-strategy-aligned context))
                         (= (mapv :benchmark-return actual) (:sparse-benchmark-aligned context))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- sparse-estimate-statuses?
  [metrics*]
  (every? (fn [key]
            (and (= (if (nil? (get metrics* key)) :suppressed :low-confidence)
                    (get-in metrics* [:metric-status key]))
                 (= :benchmark-sparse-intervals (get-in metrics* [:metric-reason key]))))
          [:r2 :information-ratio]))

(def ^:private sparse-metrics-case-gen
  (gen/tuple (gen/vector (gen/choose 2 30) 1 12)
             (gen/choose 1 6)
             (gen/choose 1 6)
             (gen/choose 0 120)
             (gen/vector (gen/choose -300 300) 12)))

(defn- sparse-metrics-for
  [gaps min-points min-intervals min-span returns]
  (let [returns* (mapv #(/ % 1000) (take (count gaps) returns))
        intervals (intervals-from-gaps base-day-index gaps returns*)
        benchmark-rows (mapv (fn [{:keys [end-ms simple-return]}]
                               {:time-ms end-ms :return simple-return})
                             intervals)
        gates {:benchmark-min-points min-points
               :core-high-min-intervals min-intervals
               :core-high-min-span-days min-span}
        context (merge (benchmark/build-benchmark-context [] benchmark-rows intervals gates)
                       {:benchmark-enabled? true
                        :benchmark-high-confidence? false
                        :rf 0
                        :periods-per-year 365})]
    {:returns returns*
     :metrics (benchmark/add-benchmark-relative-metrics {} context)}))

(deftest sparse-history-benchmark-metrics-follow-sparse-gates-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[gaps min-points min-intervals min-span returns] sparse-metrics-case-gen]
                  (let [{returns* :returns metrics* :metrics}
                        (sparse-metrics-for gaps min-points min-intervals min-span returns)
                        gates-met? (and (>= (count gaps) (max min-points min-intervals))
                                        (>= (reduce + gaps) min-span))
                        varied? (> (count (distinct returns*)) 1)]
                    (if gates-met?
                      (and (sparse-estimate-statuses? metrics*)
                           (or (not varied?)
                               (and (close? 1 (:r2 metrics*))
                                    (close? 1 (:correlation metrics*))
                                    (close? 1 (:beta metrics*)))))
                      (and (nil? (:r2 metrics*))
                           (nil? (:information-ratio metrics*))
                           (= :suppressed (get-in metrics* [:metric-status :r2]))
                           (= :benchmark-coverage-gate-failed
                              (get-in metrics* [:metric-reason :r2])))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- compound
  [rs]
  (dec (reduce (fn [acc v] (* acc (+ 1 v))) 1 rs)))

(def ^:private daily-return-gen
  (gen/fmap #(/ % 10000) (gen/choose -800 800)))

(def ^:private pipeline-case-gen
  (gen/let [gaps (gen/vector (gen/choose 2 12) 1 12)
            days (gen/vector (gen/tuple (gen/frequency [[6 (gen/return true)] [1 (gen/return false)]])
                                        daily-return-gen)
                             (reduce + gaps))
            min-points (gen/choose 1 5)
            min-intervals (gen/choose 1 5)
            min-span (gen/choose 0 60)]
    {:gaps gaps :days days :min-points min-points :min-intervals min-intervals :min-span min-span}))

(defn- pipeline-fixture
  [{:keys [gaps days]}]
  (let [benchmark-rows (vec (keep-indexed (fn [idx [present? r]]
                                            (when present?
                                              {:time-ms (* (+ base-day-index idx 1) day-ms) :return r}))
                                          days))
        boundaries (vec (reductions + 0 gaps))
        windows (mapv (fn [a b]
                        {:gap (- b a)
                         :returns (vec (keep (fn [{:keys [time-ms return]}]
                                               (when (and (> time-ms (* (+ base-day-index a) day-ms))
                                                          (<= time-ms (* (+ base-day-index b) day-ms)))
                                                 return))
                                             benchmark-rows))})
                      boundaries
                      (rest boundaries))
        cumulative-rows (mapv (fn [day factor]
                                [(* (+ base-day-index day) day-ms) (* 100 (dec factor))])
                              boundaries
                              (reductions (fn [factor {:keys [returns]}]
                                            (* factor (+ 1 (compound returns))))
                                          1
                                          windows))]
    {:benchmark-rows benchmark-rows
     :cumulative-rows cumulative-rows
     :aligned (filterv (comp seq :returns) windows)}))

(defn- relative-metric-expectation
  [metrics* gates-met? aligned]
  (if gates-met?
    (and (sparse-estimate-statuses? metrics*)
         (or (< (count (distinct (map (comp compound :returns) aligned))) 2)
             (<= (js/Math.abs (- 1 (:r2 metrics*))) 1e-6)))
    (and (nil? (:r2 metrics*))
         (nil? (:information-ratio metrics*))
         (every? #(= :benchmark-coverage-gate-failed (get-in metrics* [:metric-reason %])) [:r2 :information-ratio]))))

(deftest compute-performance-metrics-estimates-relative-metrics-from-sparse-intervals-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [min-points min-intervals min-span] :as case*} pipeline-case-gen]
                  (let [{:keys [benchmark-rows cumulative-rows aligned]} (pipeline-fixture case*)
                        metrics* (metrics/compute-performance-metrics
                                  {:strategy-cumulative-rows cumulative-rows
                                   :benchmark-daily-rows benchmark-rows
                                   :rf 0
                                   :periods-per-year 365
                                   :quality-gates {:benchmark-min-points min-points
                                                   :core-high-min-intervals min-intervals
                                                   :core-high-min-span-days min-span}})
                        gates-met? (and (>= (count aligned) (max min-points min-intervals))
                                        (>= (reduce + (map :gap aligned)) min-span))]
                    (relative-metric-expectation metrics* gates-met? aligned))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private relative-keys
  [:r2 :information-ratio :beta :alpha :correlation :treynor-ratio])

(def ^:private metric-value-gen
  (gen/one-of [(gen/return nil) (gen/double* {:min -5 :max 5 :NaN? false :infinite? false})]))

(def ^:private status-gen
  (gen/elements [nil :ok :low-confidence :suppressed]))

(def ^:private reason-gen
  (gen/elements [nil :benchmark-sparse-intervals :benchmark-coverage-gate-failed :daily-coverage-gate-failed]))

(def ^:private metric-map-gen
  (gen/let [keys* (gen/vector-distinct (gen/elements (into relative-keys [:cagr :sharpe :volatility])))
            entries (gen/vector (gen/tuple gen/boolean metric-value-gen status-gen reason-gen) (count keys*))]
    (reduce (fn [acc [k [value-present? v st re]]]
              (cond-> acc
                value-present? (assoc k v)
                st (assoc-in [:metric-status k] st)
                re (assoc-in [:metric-reason k] re)))
            {:metric-status {} :metric-reason {}}
            (map vector keys* entries))))

(deftest benchmark-column-takes-relative-metrics-from-the-portfolio-comparison-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [benchmark-values metric-map-gen
                               relative-values metric-map-gen]
                  (let [merged (metrics/merge-benchmark-column-relative-metrics benchmark-values relative-values)]
                    (every? true?
                            (for [k (into relative-keys [:cagr :sharpe :volatility])]
                              (let [from-relative? (and (some #{k} relative-keys)
                                                        (or (contains? relative-values k)
                                                            (contains? (:metric-status relative-values) k)
                                                            (contains? (:metric-reason relative-values) k)))
                                    source (if from-relative? relative-values benchmark-values)]
                                (and (= (get source k) (get merged k))
                                     (= (get-in source [:metric-status k]) (get-in merged [:metric-status k]))
                                     (= (get-in source [:metric-reason k]) (get-in merged [:metric-reason k])))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- nan-safe
  [x]
  (walk/postwalk #(if (and (number? %) (js/isNaN %)) ::nan %) x))

(def ^:private column-case-gen
  (gen/let [gaps (gen/vector (gen/choose 2 6) 3 8)
            benchmark-returns (gen/vector daily-return-gen (reduce + gaps))
            portfolio-returns (gen/vector (gen/fmap #(/ % 1000) (gen/choose -150 150)) (count gaps))]
    {:portfolio-cumulative (mapv (fn [day factor]
                                   [(* (+ base-day-index day) day-ms) (* 100 (dec factor))])
                                 (reductions + 0 gaps)
                                 (reductions (fn [f r] (* f (+ 1 r))) 1 portfolio-returns))
     :benchmark-cumulative (mapv (fn [idx factor]
                                   [(* (+ base-day-index idx) day-ms) (* 100 (dec factor))])
                                 (range)
                                 (reductions (fn [f r] (* f (+ 1 r))) 1 benchmark-returns))}))

(def ^:private column-gates
  {:benchmark-min-points 2
   :core-high-min-intervals 2
   :core-high-min-span-days 0})

(defn- expected-benchmark-column
  [portfolio-cumulative benchmark-cumulative]
  (let [benchmark-daily (metrics/daily-compounded-returns benchmark-cumulative)
        own (metrics/compute-performance-metrics {:strategy-cumulative-rows benchmark-cumulative
                                                  :strategy-daily-rows benchmark-daily
                                                  :rf 0
                                                  :periods-per-year 365})
        versus (metrics/compute-performance-metrics {:strategy-cumulative-rows portfolio-cumulative
                                                     :strategy-daily-rows (metrics/daily-compounded-returns portfolio-cumulative)
                                                     :benchmark-daily-rows benchmark-daily
                                                     :rf 0
                                                     :mar 0
                                                     :periods-per-year 365
                                                     :quality-gates column-gates})]
    {:versus versus
     :column (reduce (fn [acc k]
                       (-> acc
                           (assoc k (get versus k))
                           (assoc-in [:metric-status k] (get-in versus [:metric-status k]))
                           (assoc-in [:metric-reason k] (get-in versus [:metric-reason k]))))
                     own
                     [:r2 :information-ratio])}))

(def ^:private compared-column-keys
  [:r2 :information-ratio :cagr :sharpe :cumulative-return])

(defn- column-matches?
  [expected actual]
  (and (number? (get-in expected [:versus :r2]))
       (number? (get-in expected [:versus :information-ratio]))
       (= (nan-safe (select-keys (:column expected) compared-column-keys))
          (nan-safe (select-keys actual compared-column-keys)))
       (every? (fn [k]
                 (and (= (get-in expected [:column :metric-status k]) (get-in actual [:metric-status k]))
                      (= (get-in expected [:column :metric-reason k]) (get-in actual [:metric-reason k]))))
               [:r2 :information-ratio])))

(defn- column-request
  [portfolio-cumulative benchmark-cumulative]
  {:portfolio-request {:strategy-cumulative-rows portfolio-cumulative
                       :benchmark-cumulative-rows benchmark-cumulative
                       :quality-gates column-gates}
   :benchmark-requests [{:coin "SPY"
                         :request {:strategy-cumulative-rows benchmark-cumulative}}]})

(deftest metrics-bridge-benchmark-column-shows-portfolio-versus-benchmark-relative-metrics-property-test
  (let [result (tc/quick-check
                40
                (prop/for-all [{:keys [portfolio-cumulative benchmark-cumulative]} column-case-gen]
                  (let [actual (metrics-bridge/compute-metrics-sync
                                (column-request portfolio-cumulative benchmark-cumulative))]
                    (column-matches? (expected-benchmark-column portfolio-cumulative benchmark-cumulative)
                                     (get-in actual [:benchmark-values-by-coin "SPY"])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest worker-benchmark-column-shows-portfolio-versus-benchmark-relative-metrics-property-test
  (let [result (tc/quick-check
                40
                (prop/for-all [{:keys [portfolio-cumulative benchmark-cumulative]} column-case-gen]
                  (let [actual (#'hyperopen.portfolio.worker/metrics-result-payload
                                (column-request portfolio-cumulative benchmark-cumulative))]
                    (column-matches? (expected-benchmark-column portfolio-cumulative benchmark-cumulative)
                                     (get-in actual [:benchmark-values-by-coin "SPY"])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private row-keys
  [:r2 :information-ratio :cagr :sharpe :volatility])

(def ^:private columns-gen
  (gen/vector (gen/tuple (gen/elements ["SPY" "QQQ" "BTC"]) metric-map-gen) 0 3))

(deftest portfolio-column-leaves-relative-metrics-to-benchmark-columns-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [portfolio-values metric-map-gen
                               columns columns-gen
                               keys* (gen/vector (gen/elements row-keys) 1 6)]
                  (let [benchmark-columns (mapv (fn [[coin values]] {:coin coin :values values}) columns)
                        groups [{:rows (mapv (fn [k] {:key k}) keys*)}]
                        rows (:rows (first (vm-performance/with-performance-metric-columns
                                             groups portfolio-values benchmark-columns)))]
                    (every? (fn [{:keys [key] :as row}]
                              (let [suppressed? (and (seq benchmark-columns)
                                                     (contains? #{:r2 :information-ratio} key))
                                    shown (fn [v] (when-not suppressed? v))]
                                (and (= (shown (get portfolio-values key)) (:portfolio-value row))
                                     (= (shown (get-in portfolio-values [:metric-status key])) (:portfolio-status row))
                                     (= (shown (get-in portfolio-values [:metric-reason key])) (:portfolio-reason row))
                                     (= (get-in (first columns) [1 key]) (:benchmark-value row)))))
                            rows))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private known-reason-order
  [:daily-coverage-gate-failed
   :psr-gate-failed
   :drawdown-reliability-gate-failed
   :drawdown-unavailable
   :rolling-window-span-insufficient
   :benchmark-coverage-gate-failed
   :benchmark-sparse-intervals])

(deftest sparse-interval-reason-is-a-known-benchmark-overlap-reason-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [reasons (gen/vector (gen/elements (into known-reason-order [:aaa-unknown :zzz-unknown nil])) 0 8)
                               benchmark-reasons (gen/not-empty
                                                  (gen/set (gen/elements [:benchmark-coverage-gate-failed
                                                                          :benchmark-sparse-intervals])))]
                  (let [reason-set (disj (set reasons) nil)
                        expected-order (vec (concat (filter reason-set known-reason-order)
                                                    (sort (remove (set known-reason-order) reason-set))))]
                    (and (= expected-order (low-confidence/ordered-low-confidence-reasons reasons))
                         (= "Estimated from sparse portfolio intervals."
                            (low-confidence/low-confidence-metric-title :benchmark-sparse-intervals))
                         (= "Some metrics are estimated from limited benchmark overlap."
                            (#'low-confidence/low-confidence-banner-summary benchmark-reasons))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest portfolio-request-carries-no-benchmark-series-of-its-own-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [portfolio-cumulative benchmark-cumulative]} column-case-gen
                               coins (gen/vector-distinct (gen/elements ["SPY" "QQQ" "BTC" "ETH"]) {:max-elements 3})]
                  (let [rows-by-coin (into {} (map-indexed (fn [idx coin]
                                                             [coin (vec (drop idx benchmark-cumulative))])
                                                           coins))
                        {:keys [portfolio-request benchmark-requests]}
                        (vm-performance/build-metrics-request-data portfolio-cumulative rows-by-coin coins)]
                    (and (not (contains? portfolio-request :benchmark-cumulative-rows))
                         (not (contains? portfolio-request :benchmark-daily-rows))
                         (= portfolio-cumulative (:strategy-cumulative-rows portfolio-request))
                         (= (mapv (fn [coin] {:coin coin
                                              :request {:strategy-cumulative-rows (get rows-by-coin coin)}})
                                  coins)
                            benchmark-requests)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
