(ns hyperopen.portfolio.metrics.returns-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.metrics :as metrics]
            [hyperopen.portfolio.metrics.drawdown :as drawdown]
            [hyperopen.portfolio.metrics.history :as history]
            [hyperopen.portfolio.metrics.returns :as returns]))

(defn- close?
  [expected actual]
  (and (number? actual)
       (<= (js/Math.abs (- expected actual))
           (* 1e-9 (max 1 (js/Math.abs expected))))))

(def ^:private returns-gen
  (gen/vector (gen/double* {:min -0.1 :max 0.1 :NaN? false :infinite? false}) 1 60))

(def ^:private years-gen
  (gen/double* {:min 0.05 :max 10 :NaN? false :infinite? false}))

(def ^:private periods-per-year-gen
  (gen/elements [252 365 12]))

(def ^:private any-periods-per-year-gen
  (gen/elements [252 365 12 1 0 -1 nil]))

(defn- reference-growth
  [rs years]
  (let [total (dec (reduce (fn [acc r] (* acc (+ 1 r))) 1 rs))]
    (dec (js/Math.pow (js/Math.abs (+ 1 total)) (/ 1 years)))))

(deftest cagr-annualises-over-the-explicit-window-years-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rs returns-gen
                               years years-gen
                               ppy any-periods-per-year-gen]
                  (let [actual (returns/cagr rs {:years years :periods-per-year ppy})]
                    (and (close? (reference-growth rs years) actual)
                         (= actual (returns/cagr rs {:years years :periods-per-year 1}))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest cagr-without-valid-years-infers-years-from-sample-count-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rs returns-gen
                               ppy periods-per-year-gen
                               bad-years (gen/elements [nil 0 -1 -0.5 "x" ##NaN])]
                  (let [expected (reference-growth rs (/ (count rs) ppy))]
                    (and (close? expected (returns/cagr rs {:periods-per-year ppy}))
                         (close? expected (returns/cagr rs {:periods-per-year ppy
                                                            :years bad-years}))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest calmar-uses-explicit-window-years-for-growth-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rs returns-gen
                               years years-gen]
                  (let [max-dd (drawdown/max-drawdown rs)
                        actual (drawdown/calmar rs {:years years})]
                    (if (and (number? max-dd) (neg? max-dd))
                      (close? (/ (reference-growth rs years) (js/Math.abs max-dd)) actual)
                      (nil? actual)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private day-ms (* 24 60 60 1000))

(def ^:private cumulative-curve-gen
  (gen/let [steps (gen/vector (gen/tuple (gen/choose 1 30)
                                         (gen/double* {:min -0.2 :max 0.3 :NaN? false :infinite? false}))
                              1 40)]
    (reduce (fn [rows [gap-days r]]
              (let [[t pct] (peek rows)]
                (conj rows [(+ t (* gap-days day-ms))
                            (* 100 (dec (* (+ 1 (/ pct 100)) (+ 1 r))))])))
            [[1700000000000 0]]
            steps)))

(defn- reference-elapsed-cagr
  [rows]
  (let [[t0 p0] (first rows)
        [t1 p1] (last rows)
        years (/ (- t1 t0) history/ms-per-year)]
    (dec (js/Math.pow (/ (+ 1 (/ p1 100)) (+ 1 (/ p0 100))) (/ 1 years)))))

(defn- insert-midpoints-on-curve
  [rows picks]
  (reduce (fn [acc [[ta pa] [tb pb] pick]]
            (if (and pick (> (- tb ta) 2))
              (let [fa (+ 1 (/ pa 100))
                    fb (+ 1 (/ pb 100))
                    tm (+ ta (quot (- tb ta) 2))
                    fm (* fa (js/Math.sqrt (/ fb fa)))]
                (conj acc [tm (* 100 (dec fm))] [tb pb]))
              (conj acc [tb pb])))
          [(first rows)]
          (map vector rows (rest rows) (concat picks (repeat false)))))

(defn- rel-close?
  [expected actual]
  (and (number? actual)
       (<= (js/Math.abs (- expected actual))
           (* 1e-7 (max 1 (js/Math.abs expected))))))

(deftest interval-cagr-annualises-over-elapsed-time-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows cumulative-curve-gen]
                  (let [intervals (history/cumulative-rows->irregular-intervals rows)]
                    (rel-close? (reference-elapsed-cagr rows)
                                (returns/interval-cagr intervals)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest interval-cagr-ignores-extra-samples-on-the-same-curve-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows cumulative-curve-gen
                               picks (gen/vector gen/boolean 1 40)]
                  (let [denser (insert-midpoints-on-curve rows (cons true picks))
                        base (returns/interval-cagr (history/cumulative-rows->irregular-intervals rows))
                        dense (returns/interval-cagr (history/cumulative-rows->irregular-intervals denser))]
                    (and (> (count denser) (count rows))
                         (rel-close? base dense)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private open-core-gates
  {:core-min-intervals 1
   :core-min-span-days 0
   :structural-gap-days 100000})

(def ^:private sparse-curve-gen
  (gen/let [steps (gen/vector (gen/tuple (gen/choose 2 30)
                                         (gen/double* {:min -0.2 :max 0.3 :NaN? false :infinite? false}))
                              2 40)]
    (reduce (fn [rows [gap-days r]]
              (let [[t pct] (peek rows)]
                (conj rows [(+ t (* gap-days day-ms))
                            (* 100 (dec (* (+ 1 (/ pct 100)) (+ 1 r))))])))
            [[1700000000000 0]]
            steps)))

(deftest pipeline-cagr-annualises-over-elapsed-time-on-sparse-history-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [rows sparse-curve-gen
                               ppy periods-per-year-gen]
                  (let [metrics* (metrics/compute-performance-metrics
                                  {:strategy-cumulative-rows rows
                                   :periods-per-year ppy
                                   :quality-gates open-core-gates})
                        expected (reference-elapsed-cagr rows)]
                    (and (rel-close? expected (:cagr metrics*))
                         (rel-close? expected (:all-time-ann metrics*))
                         (rel-close? expected (:expected-yearly metrics*))
                         (not= :suppressed (get-in metrics* [:metric-status :cagr]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
