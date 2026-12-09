(ns hyperopen.funding.predictability-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.active-asset.funding-insights :as funding-insights]
            [hyperopen.active-asset.funding-policy :as funding-policy]
            [hyperopen.funding.predictability :as predictability]))

(def ^:private hour-ms
  (* 60 60 1000))

(def ^:private day-ms
  (* 24 hour-ms))

(defn- close?
  [expected actual]
  (and (number? actual)
       (<= (js/Math.abs (- expected actual))
           (+ 1e-15 (* 1e-9 (js/Math.abs expected))))))

(defn- utc-day-start
  [time-ms]
  (* day-ms (js/Math.floor (/ time-ms day-ms))))

(def ^:private rate-gen
  (gen/fmap #(/ % 1000000.0) (gen/choose -10000 10000)))

(defn- day-rows-gen
  [day-start-ms]
  (gen/fmap (fn [hour-rates]
              (mapv (fn [[hour rate]]
                      {:time (+ day-start-ms (* hour hour-ms))
                       :funding-rate-raw rate})
                    (into (sorted-map) hour-rates)))
            (gen/vector (gen/tuple (gen/choose 0 23) rate-gen) 1 8)))

(def ^:private window-case-gen
  (gen/let [now-day (gen/choose 19000 21000)
            now-offset-ms (gen/choose 0 (dec day-ms))
            day-rows (gen/vector (gen/choose 0 2) 31)]
    (let [now-ms (+ (* now-day day-ms) now-offset-ms)
          first-day-ms (* (- now-day 30) day-ms)]
      (gen/fmap (fn [rows-by-day]
                  {:now-ms now-ms
                   :rows (vec (mapcat identity rows-by-day))})
                (apply gen/tuple
                       (map-indexed (fn [i density]
                                      (if (zero? density)
                                        (gen/return [])
                                        (day-rows-gen (+ first-day-ms (* i day-ms)))))
                                    day-rows))))))

(defn- reference-daily-rates
  [rows now-ms]
  (let [window-start (- (utc-day-start now-ms) (* 29 day-ms))]
    (->> rows
         (filter #(<= window-start (:time %) now-ms))
         (group-by #(utc-day-start (:time %)))
         (into {} (map (fn [[day day-rows]]
                         [day (* 24 (/ (reduce + (map :funding-rate-raw day-rows)) (count day-rows)))]))))))

(defn- sample-stddev
  [values]
  (let [n (count values)
        mean (/ (reduce + values) n)]
    (js/Math.sqrt (/ (reduce + (map #(let [d (- % mean)] (* d d)) values))
                     (dec n)))))

(deftest daily-rate-is-twenty-four-times-that-days-mean-hourly-rate-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [rows now-ms]} window-case-gen]
                  (let [reference (reference-daily-rates rows now-ms)
                        series (:daily-funding-series (predictability/compute-30d-summary rows now-ms))]
                    (and (= 30 (count series))
                         (every? (fn [{:keys [day-start-ms daily-rate]}]
                                   (if-let [expected (get reference day-start-ms)]
                                     (close? expected daily-rate)
                                     (nil? daily-rate)))
                                 series)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest summary-mean-and-stddev-are-taken-over-daily-rates-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [rows now-ms]} window-case-gen]
                  (let [daily-rates (vals (reference-daily-rates rows now-ms))
                        {:keys [mean stddev daily-count]} (predictability/compute-30d-summary rows now-ms)]
                    (and (= (count daily-rates) daily-count)
                         (case (count daily-rates)
                           0 (and (nil? mean) (nil? stddev))
                           1 (close? (first daily-rates) mean)
                           (and (close? (/ (reduce + daily-rates) (count daily-rates)) mean)
                                (<= (js/Math.abs (- (sample-stddev daily-rates) stddev))
                                    (+ 1e-12 (* 1e-6 (sample-stddev daily-rates))))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private constant-rate-case-gen
  (gen/let [now-day (gen/choose 19000 21000)
            rate rate-gen
            hours-per-day (gen/choose 1 24)
            days (gen/choose 2 30)]
    (let [now-ms (+ (* now-day day-ms) (* 23 hour-ms))
          rows (vec (for [day (range days)
                          hour (range hours-per-day)]
                      {:time (+ (* (- now-day day) day-ms) (* hour hour-ms))
                       :fundingRate (str rate)}))]
      {:rate rate :now-ms now-ms :rows rows :days days})))

(deftest constant-hourly-rate-extrapolates-to-a-daily-and-annual-rate-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [rate now-ms rows days]} constant-rate-case-gen]
                  (let [summary (predictability/compute-30d-summary rows now-ms)
                        chart (funding-insights/history-chart-model (:daily-funding-series summary))
                        annual-percent (* rate 24 365 100)]
                    (and (close? (* 24 rate) (:mean summary))
                         (<= (js/Math.abs (:stddev summary)) 1e-12)
                         (= days (:days-with-data chart))
                         (close? annual-percent (:mean-apy chart))
                         (every? #(close? annual-percent (:apy %))
                                 (remove :undefined? (:points chart)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- expected-projection-rate
  [tooltip-model row-id]
  (some #(when (= row-id (:id %)) (:rate %))
        (:expected-projection-rows tooltip-model)))

(deftest tooltip-average-rate-reads-the-summary-mean-as-a-daily-rate-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [rate now-ms rows]} constant-rate-case-gen]
                  (let [summary (predictability/compute-30d-summary rows now-ms)
                        tooltip (funding-policy/funding-tooltip-model
                                 nil nil "BTC" 100 0.01 {:summary summary} nil "en-US")
                        hourly-percent (* rate 100)]
                    (and (close? hourly-percent
                                 (#'hyperopen.active-asset.funding-policy/average-hourly-rate summary))
                         (close? (* hourly-percent 24 30)
                                 (expected-projection-rate tooltip "next-30d"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest lag-one-autocorrelation-pairs-adjacent-days-with-daily-rates-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [rows now-ms]} window-case-gen]
                  (let [reference (reference-daily-rates rows now-ms)
                        first-day (- (utc-day-start now-ms) (* 29 day-ms))
                        days (map #(+ first-day (* % day-ms)) (range 30))
                        adjacent-pairs (count (filter (fn [[earlier later]]
                                                        (and (contains? reference earlier)
                                                             (contains? reference later)))
                                                      (partition 2 1 days)))
                        lag-1 (get-in (predictability/compute-30d-summary rows now-ms)
                                      [:autocorrelation :lag-1d])]
                    (if (< (count reference) 2)
                      (true? (:insufficient? lag-1))
                      (and (false? (:insufficient? lag-1))
                           (= adjacent-pairs (:pair-count lag-1)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
