(ns hyperopen.portfolio.metrics.builder-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.metrics :as metrics]
            [hyperopen.portfolio.metrics.test-utils :refer [approx= fixture-daily-rows day->ms quantstats-returns quantstats-benchmark]]))

(def ^:private test-day-ms
  (* 24 60 60 1000))

(defn- cumulative-percent-rows-from-interval-returns
  [start-day interval-days returns]
  (let [start-ms (day->ms start-day)]
    (loop [idx 0
           factor 1
           remaining returns
           rows [[start-ms 0]]]
      (if (empty? remaining)
        rows
        (let [factor* (* factor (+ 1 (first remaining)))
              time-ms (+ start-ms (* (inc idx) interval-days test-day-ms))
              percent (* 100 (- factor* 1))]
          (recur (inc idx)
                 factor*
                 (rest remaining)
                 (conj rows [time-ms percent])))))))

(defn- benchmark-daily-rows-at-interval-ends
  [start-day interval-days returns]
  (let [start-ms (day->ms start-day)]
    (mapv (fn [idx value]
            {:time-ms (+ start-ms (* (inc idx) interval-days test-day-ms))
             :return value})
          (range)
          returns)))

(deftest metric-rows-propagates-status-and-reason-metadata-test
  (let [rows (->> (metrics/metric-rows {:cagr 0.123
                                        :metric-status {:cagr :ok
                                                        :sharpe :suppressed}
                                        :metric-reason {:sharpe :core-gate-failed}})
                  (mapcat :rows)
                  vec)
        cagr-row (first (filter #(= :cagr (:key %)) rows))
        sharpe-row (first (filter #(= :sharpe (:key %)) rows))]
    (is (= 0.123 (:value cagr-row)))
    (is (= "Annualized compounded growth rate over the selected window."
           (:description cagr-row)))
    (is (= :ok (:status cagr-row)))
    (is (nil? (:reason cagr-row)))
    (is (= "Risk-adjusted return using excess return divided by volatility."
           (:description sharpe-row)))
    (is (= :suppressed (:status sharpe-row)))
    (is (= :core-gate-failed (:reason sharpe-row)))))

(deftest compute-performance-metrics-cagr-uses-period-count-annualization-test
  (let [returns (vec (concat (repeat 20 0.01)
                             (repeat 20 -0.005)))
        rows (fixture-daily-rows returns)
        total-return (metrics/comp returns)
        t-years (/ (count returns) 365.2425)
        expected-cagr (- (js/Math.pow (+ 1 total-return)
                                      (/ 1 t-years))
                         1)
        metrics* (metrics/compute-performance-metrics {:strategy-daily-rows rows
                                                       :rf 0
                                                       :periods-per-year 365})
        cumulative (:cumulative-return metrics*)
        cagr (:cagr metrics*)]
    (is (approx= cumulative total-return 1e-12))
    (is (approx= cagr expected-cagr 1e-12))
    (is (not (approx= cagr cumulative 1e-12)))
    (is (#{:ok :low-confidence} (get-in metrics* [:metric-status :cagr])))))

(deftest compute-performance-metrics-ignores-cagr-years-override-key-test
  (let [rows [{:day "2023-01-01"
               :time-ms (day->ms "2023-01-01")
               :return 0.10}
              {:day "2023-01-15"
               :time-ms (day->ms "2023-01-15")
               :return -0.05}
              {:day "2023-02-01"
               :time-ms (day->ms "2023-02-01")
               :return -0.20}]
        baseline (metrics/compute-performance-metrics {:strategy-daily-rows rows
                                                       :rf 0
                                                       :periods-per-year 365})
        with-override (metrics/compute-performance-metrics {:strategy-daily-rows rows
                                                            :rf 0
                                                            :periods-per-year 365
                                                            :cagr-years 1})]
    (is (nil? (:cagr baseline)))
    (is (nil? (:cagr with-override)))
    (is (= :suppressed (get-in baseline [:metric-status :cagr])))
    (is (= :core-gate-failed (get-in baseline [:metric-reason :cagr])))))

(deftest compute-performance-metrics-window-boundaries-use-timestamp-anchors-test
  (let [rows [{:day "2024-03-30"
               :time-ms (.getTime (js/Date. "2024-03-30T18:00:00.000Z"))
               :return 0.10}
              {:day "2024-06-30"
               :time-ms (.getTime (js/Date. "2024-06-30T12:00:00.000Z"))
               :return 0.05}]
        metrics* (metrics/compute-performance-metrics {:strategy-daily-rows rows
                                                       :rf 0
                                                       :periods-per-year 365})]
    (is (approx= (:m3 metrics*) 0.155 1e-12))))

(deftest compute-performance-metrics-var-and-cvar-follow-quantstats-report-sign-test
  (let [returns [0.01 0.012 0.011 0.013 0.009]
        metrics* (metrics/compute-performance-metrics {:strategy-daily-rows (fixture-daily-rows returns)
                                                       :rf 0
                                                       :periods-per-year 365
                                                       :quality-gates {:daily-min-points 1
                                                                       :daily-min-coverage 0
                                                                       :daily-max-missing-streak 999
                                                                       :core-min-intervals 1
                                                                       :core-min-span-days 0}})
        raw-var (metrics/value-at-risk returns)
        raw-cvar (metrics/expected-shortfall returns)]
    (is (number? raw-var))
    (is (number? raw-cvar))
    (is (approx= (:daily-var metrics*) (- (js/Math.abs raw-var)) 1e-12))
    (is (approx= (:expected-shortfall metrics*) (- (js/Math.abs raw-cvar)) 1e-12))
    (is (neg? (:daily-var metrics*)))
    (is (neg? (:expected-shortfall metrics*)))))

(deftest compute-performance-metrics-emits-quality-diagnostics-and-gates-test
  (let [returns (vec (concat (repeat 14 0.01)
                             (repeat 14 -0.005)))
        metrics* (metrics/compute-performance-metrics {:strategy-daily-rows (fixture-daily-rows returns)
                                                       :rf 0
                                                       :periods-per-year 365})
        quality (:quality metrics*)]
    (is (map? quality))
    (is (number? (:interval-count quality)))
    (is (number? (:span-days quality)))
    (is (contains? quality :core-min?))
    (is (contains? quality :daily-min?))
    (is (contains? quality :drawdown-reliable?))))

(deftest compute-performance-metrics-keeps-daily-horizon-metrics-as-low-confidence-when-coverage-gates-fail-test
  (let [rows [[(day->ms "2024-01-01") 0]
              [(day->ms "2024-01-15") 5]
              [(day->ms "2024-01-29") 3]
              [(day->ms "2024-02-12") 9]
              [(day->ms "2024-02-26") 8]
              [(day->ms "2024-03-11") 12]
              [(day->ms "2024-03-25") 10]
              [(day->ms "2024-04-08") 15]
              [(day->ms "2024-04-22") 12]
              [(day->ms "2024-05-06") 18]
              [(day->ms "2024-05-20") 16]]
        metrics* (metrics/compute-performance-metrics {:strategy-cumulative-rows rows
                                                       :rf 0
                                                       :periods-per-year 365})]
    (is (number? (:omega metrics*)))
    (is (number? (:gain-pain-ratio metrics*)))
    (is (number? (:prob-sharpe-ratio metrics*)))
    (is (= :low-confidence (get-in metrics* [:metric-status :omega])))
    (is (= :daily-coverage-gate-failed (get-in metrics* [:metric-reason :omega])))))

(deftest compute-performance-metrics-estimates-benchmark-relative-metrics-from-sparse-portfolio-intervals-test
  (let [strategy-returns (vec (take 24 (cycle [0.04 -0.02 0.03 0.01 -0.015 0.05 -0.01 0.025 -0.03 0.02 0.035 -0.005])))
        benchmark-returns (vec (take 24 (cycle [0.03 -0.015 0.02 0.005 -0.01 0.04 -0.02 0.015 -0.025 0.018 0.025 -0.01])))
        metrics* (metrics/compute-performance-metrics
                  {:strategy-cumulative-rows (cumulative-percent-rows-from-interval-returns
                                              "2024-01-01"
                                              14
                                              strategy-returns)
                   :benchmark-daily-rows (benchmark-daily-rows-at-interval-ends
                                          "2024-01-01"
                                          14
                                          benchmark-returns)
                   :rf 0
                   :periods-per-year 365})]
    (is (false? (get-in metrics* [:quality :daily-min?])))
    (is (number? (:r2 metrics*)))
    (is (<= 0 (:r2 metrics*) 1))
    (is (= :low-confidence (get-in metrics* [:metric-status :r2])))
    (is (= :benchmark-sparse-intervals (get-in metrics* [:metric-reason :r2])))
    (is (number? (:information-ratio metrics*)))
    (is (= :low-confidence (get-in metrics* [:metric-status :information-ratio])))
    (is (= :benchmark-sparse-intervals
           (get-in metrics* [:metric-reason :information-ratio])))
    (doseq [metric-key [:beta :alpha :correlation :treynor-ratio]]
      (is (number? (get metrics* metric-key))
          (str "missing sparse benchmark metric " metric-key))
      (is (= :low-confidence (get-in metrics* [:metric-status metric-key])))
      (is (= :benchmark-sparse-intervals
             (get-in metrics* [:metric-reason metric-key]))))))

(deftest compute-performance-metrics-suppresses-benchmark-relative-metrics-for-short-sparse-windows-test
  (let [strategy-returns (vec (take 13 (cycle [0.04 -0.02 0.03 0.01 -0.015 0.05 -0.01])))
        benchmark-returns (vec (take 13 (cycle [0.03 -0.015 0.02 0.005 -0.01 0.04 -0.02])))
        metrics* (metrics/compute-performance-metrics
                  {:strategy-cumulative-rows (cumulative-percent-rows-from-interval-returns
                                              "2024-01-01"
                                              7
                                              strategy-returns)
                   :benchmark-daily-rows (benchmark-daily-rows-at-interval-ends
                                          "2024-01-01"
                                          7
                                          benchmark-returns)
                   :rf 0
                   :periods-per-year 365})]
    (is (false? (get-in metrics* [:quality :daily-min?])))
    (is (nil? (:r2 metrics*)))
    (is (= :suppressed (get-in metrics* [:metric-status :r2])))
    (is (= :benchmark-coverage-gate-failed (get-in metrics* [:metric-reason :r2])))
    (is (nil? (:information-ratio metrics*)))
    (is (= :suppressed (get-in metrics* [:metric-status :information-ratio])))
    (is (= :benchmark-coverage-gate-failed
           (get-in metrics* [:metric-reason :information-ratio])))
    (doseq [metric-key [:beta :alpha :correlation :treynor-ratio]]
      (is (nil? (get metrics* metric-key))
          (str "unexpected short sparse benchmark metric " metric-key))
      (is (= :suppressed (get-in metrics* [:metric-status metric-key])))
      (is (= :benchmark-coverage-gate-failed
             (get-in metrics* [:metric-reason metric-key]))))))

(deftest compute-performance-metrics-parity-test
  (let [metrics* (metrics/compute-performance-metrics
                  {:strategy-daily-rows (fixture-daily-rows quantstats-returns)
                   :benchmark-daily-rows (fixture-daily-rows quantstats-benchmark)
                   :rf 0
                   :periods-per-year 252})]
    (is (approx= (:cumulative-return metrics*) 0.05288342670115531 1e-12))
    (is (nil? (:volatility-ann metrics*)))
    (is (nil? (:sharpe metrics*)))
    (is (nil? (:sortino metrics*)))
    (is (number? (:r2 metrics*)))
    (is (number? (:information-ratio metrics*)))
    (is (= :suppressed (get-in metrics* [:metric-status :volatility-ann])))
    (is (= :core-gate-failed (get-in metrics* [:metric-reason :volatility-ann])))
    (is (= :low-confidence (get-in metrics* [:metric-status :r2])))
    (is (= :daily-coverage-gate-failed (get-in metrics* [:metric-reason :r2])))
    (is (approx= (:mtd metrics*) 0.05288342670115531 1e-12))
    (is (approx= (:ytd metrics*) 0.05288342670115531 1e-12))))

(deftest compute-performance-metrics-preserves-row-shape-and-benchmark-status-contract-test
  (let [quality-gates {:core-min-intervals 1
                       :core-min-span-days 0
                       :core-high-min-intervals 1
                       :core-high-min-span-days 0
                       :core-high-max-cv-gap 999
                       :core-high-max-gap-days 999
                       :sortino-min-intervals 1
                       :sortino-min-downside 1
                       :daily-min-points 1
                       :daily-min-coverage 0
                       :daily-max-missing-streak 999
                       :psr-min-points 1
                       :drawdown-max-gap-days 999
                       :drawdown-min-daily-points 1
                       :benchmark-min-points 1
                       :rolling-min-fraction 0
                       :structural-gap-days 999}
        metrics* (metrics/compute-performance-metrics
                  {:strategy-daily-rows (fixture-daily-rows quantstats-returns)
                   :benchmark-daily-rows (fixture-daily-rows quantstats-benchmark)
                   :rf 0
                   :periods-per-year 252
                   :quality-gates quality-gates})
        groups (metrics/metric-rows metrics*)
        rows-by-key (into {}
                          (map (juxt :key identity))
                          (mapcat :rows groups))
        r2-row (get rows-by-key :r2)
        information-ratio-row (get rows-by-key :information-ratio)
        daily-var-row (get rows-by-key :daily-var)
        full-report-keys [:best-day
                          :worst-day
                          :best-month
                          :worst-month
                          :best-year
                          :worst-year
                          :avg-drawdown
                          :avg-drawdown-days
                          :recovery-factor
                          :ulcer-index
                          :serenity-index
                          :avg-up-month
                          :avg-down-month
                          :win-days
                          :win-month
                          :win-quarter
                          :win-year
                          :beta
                          :alpha
                          :correlation
                          :treynor-ratio]]
    (is (= [:overview
            :risk-adjusted
            :drawdown-and-risk
            :expectation-and-var
            :streaks-and-pain
            :trade-shape
            :period-returns
            :period-extremes
            :win-rates
            :benchmark-relative]
           (mapv :id groups)))
    (is (= [:time-in-market :cumulative-return :cagr]
           (mapv :key (:rows (first groups)))))
    (is (= [:max-drawdown
            :max-dd-date
            :max-dd-period-start
            :max-dd-period-end
            :longest-dd-days
            :avg-drawdown
            :avg-drawdown-days
            :recovery-factor
            :ulcer-index
            :serenity-index
            :volatility-ann
            :r2
            :information-ratio
            :calmar
            :skew
            :kurtosis]
           (mapv :key (:rows (first (filter #(= :drawdown-and-risk (:id %))
                                            groups))))))
    (is (number? (:value r2-row)))
    (is (= :ok (:status r2-row)))
    (is (nil? (:reason r2-row)))
    (is (number? (:value information-ratio-row)))
    (is (= :ok (:status information-ratio-row)))
    (is (nil? (:reason information-ratio-row)))
    (is (number? (:value daily-var-row)))
    (is (= :ok (:status daily-var-row)))
    (is (nil? (:reason daily-var-row)))
    (doseq [metric-key full-report-keys]
      (is (contains? metrics* metric-key)
          (str "missing computed metric " metric-key))
      (is (contains? rows-by-key metric-key)
          (str "missing catalog row " metric-key)))))

(deftest compute-performance-metrics-annualizes-multi-year-windows-test
  (let [weekly-growth-rows (mapv (fn [week]
                                   [(* week 7 test-day-ms)
                                    (* 100 (- (js/Math.pow 1.002 week) 1))])
                                 (range 210))
        metrics* (metrics/compute-performance-metrics {:strategy-cumulative-rows weekly-growth-rows})]
    (testing "a steady four-year series annualizes its trailing three years at the steady rate"
      (is (approx= (:cagr metrics*) (:y3-ann metrics*) 1e-9))
      (is (not= :suppressed (get-in metrics* [:metric-status :y3-ann]))))
    (testing "the ten-year window stays suppressed on a four-year series"
      (is (= :rolling-window-span-insufficient (get-in metrics* [:metric-reason :y10-ann]))))))

(deftest a-series-that-never-falls-has-a-zero-max-drawdown-test
  (let [stats (metrics/max-drawdown-stats (fixture-daily-rows [0.01 0 0.02 0.005]))]
    (is (= 0 (:max-drawdown stats)))
    (is (= 0 (:longest-dd-days stats)))
    (is (nil? (:max-dd-date stats))))
  (is (nil? (metrics/max-drawdown-stats []))))

(defn- months-before-ms
  [time-ms months]
  (let [date (js/Date. time-ms)]
    (.setUTCMonth date (- (.getUTCMonth date) months))
    (.getTime date)))

(deftest a-fortnightly-series-measures-its-windows-from-the-boundary-test
  (let [step-ms (* 14 test-day-ms)
        start-ms (.getTime (js/Date. "2023-01-04T00:00:00.000Z"))
        rows (mapv (fn [step]
                     [(+ start-ms (* step step-ms))
                      (* 100 (- (js/Math.pow 1.01 step) 1))])
                   (range 60))
        last-ms (first (peek rows))
        steady-return (fn [from-ms]
                        (- (js/Math.pow 1.01 (/ (- last-ms from-ms) step-ms)) 1))
        metrics* (metrics/compute-performance-metrics {:strategy-cumulative-rows rows})]
    (testing "six months and one year compound at the steady rate from the boundary, not from the sample before it"
      (is (approx= (steady-return (months-before-ms last-ms 6)) (:m6 metrics*) 1e-9))
      (is (approx= (steady-return (months-before-ms last-ms 12)) (:y1 metrics*) 1e-9)))
    (testing "six months back lands on a sample, so that window's base is observed"
      (is (= :ok (get-in metrics* [:metric-status :m6]))))
    (testing "one year back falls between samples 14 days apart, so that window is marked estimated"
      (is (= :low-confidence (get-in metrics* [:metric-status :y1])))
      (is (= :interpolated-window-base (get-in metrics* [:metric-reason :y1]))))))

(deftest a-daily-series-measures-its-windows-as-observed-test
  (let [start-ms (.getTime (js/Date. "2023-01-04T12:00:00.000Z"))
        rows (mapv (fn [day]
                     [(+ start-ms (* day test-day-ms))
                      (* 100 (- (js/Math.pow 1.001 day) 1))])
                   (range 800))
        metrics* (metrics/compute-performance-metrics {:strategy-cumulative-rows rows})]
    (doseq [k [:mtd :m3 :m6 :ytd :y1]]
      (is (= :ok (get-in metrics* [:metric-status k])) (str k))
      (is (nil? (get-in metrics* [:metric-reason k])) (str k)))))

(deftest a-sample-on-the-boundary-is-the-window-base-test
  (let [rows [[(.getTime (js/Date. "2024-02-15T00:00:00.000Z")) 0]
              [(.getTime (js/Date. "2024-03-01T00:00:00.000Z")) 5]
              [(.getTime (js/Date. "2024-03-02T00:00:00.000Z")) 5]]
        metrics* (metrics/compute-performance-metrics {:strategy-cumulative-rows rows})]
    (is (approx= 0 (:mtd metrics*) 1e-12))
    (is (= :ok (get-in metrics* [:metric-status :mtd])))))
