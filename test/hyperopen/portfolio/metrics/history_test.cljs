(ns hyperopen.portfolio.metrics.history-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.metrics :as metrics]
            [hyperopen.portfolio.metrics.test-utils :refer [approx=]]))

(deftest returns-history-rows-implies-cashflows-from-account-and-pnl-deltas-test
  (let [summary {:accountValueHistory [[1 4]
                                       [2 205]
                                       [3 204]
                                       [4 205]]
                 :pnlHistory [[1 0]
                              [2 0]
                              [3 -1]
                              [4 0]]}
        rows (metrics/returns-history-rows {} summary :all)
        values (mapv second rows)]
    (is (= [1 2 3 4]
           (mapv first rows)))
    (is (approx= 0 (nth values 0) 1e-12))
    (is (approx= 0 (nth values 1) 1e-12))
    (is (approx= -0.48780487804878053 (nth values 2) 1e-12))
    (is (approx= 0 (nth values 3) 1e-12))))

(deftest returns-history-rows-uses-shared-account-and-pnl-timestamps-test
  (let [summary {:accountValueHistory [[1 100]
                                       [2 120]
                                       [4 140]]
                 :pnlHistory [[1 0]
                              [3 10]
                              [4 20]]}
        rows (metrics/returns-history-rows {} summary :all)]
    (is (= [1 4]
           (mapv first rows)))
    (is (approx= 0 (second (first rows)) 1e-12))
    (is (approx= 18.181818181818183 (second (second rows)) 1e-12))))

(deftest returns-history-rows-neutralizes-high-flow-invalid-dietz-denominator-test
  (let [summary {:accountValueHistory [[1 10]
                                       [2 1]
                                       [3 2]]
                 :pnlHistory [[1 0]
                              [2 20]
                              [3 21]]}
        rows (metrics/returns-history-rows {} summary :all)]
    (is (= [1 2 3]
           (mapv first rows)))
    (is (= [0 0 100]
           (mapv second rows)))))

(deftest returns-history-rows-summary-helper-is-compatible-test
  (let [summary {:accountValueHistory [[1 100]
                                       [2 105]
                                       [3 110]]
                 :pnlHistory [[1 0]
                              [2 5]
                              [3 10]]}]
    (is (= (metrics/returns-history-rows-from-summary summary)
           (metrics/returns-history-rows {} summary :all)))))

(deftest returns-history-rows-skips-leading-nonpositive-account-values-test
  (let [summary {:accountValueHistory [[1 0]
                                       [2 -10]
                                       [3 100]
                                       [4 110]]
                 :pnlHistory [[1 0]
                              [2 0]
                              [3 0]
                              [4 10]]}
        rows (metrics/returns-history-rows {} summary :all)]
    (is (= [3 4]
           (mapv first rows)))
    (is (approx= 0 (second (first rows)) 1e-12))
    (is (approx= 10 (second (second rows)) 1e-12))))

(deftest returns-history-rows-empty-without-positive-account-anchor-test
  (let [summary {:accountValueHistory [[1 0]
                                       [2 -10]]
                 :pnlHistory [[1 0]
                              [2 5]]}]
    (is (= []
           (metrics/returns-history-rows {} summary :all)))))

(deftest returns-history-rows-clamps-losses-below-negative-one-hundred-percent-test
  (let [summary {:accountValueHistory [[1 100]
                                       [2 0]]
                 :pnlHistory [[1 0]
                              [2 -200]]}
        rows (metrics/returns-history-rows {} summary :all)]
    (is (= [1 2]
           (mapv first rows)))
    (is (approx= 0 (second (first rows)) 1e-12))
    (is (approx= -99.9999 (second (second rows)) 1e-9))))

(deftest returns-history-rows-neutralizes-large-implied-cash-flow-intervals-test
  (let [summary {:accountValueHistory [[1 1000]
                                       [2 60001000]
                                       [3 63001000]]
                 :pnlHistory [[1 0]
                              [2 -100]
                              [3 2999900]]}
        rows (metrics/returns-history-rows {} summary :all)
        values (mapv second rows)]
    (is (= [1 2 3]
           (mapv first rows)))
    (is (approx= 0 (nth values 0) 1e-12))
    (is (approx= 0 (nth values 1) 1e-12))
    (is (approx= 4.999916668055526 (nth values 2) 1e-9))))

(deftest returns-history-rows-last-write-wins-for-duplicate-timestamps-test
  (let [summary {:accountValueHistory [[1 100]
                                       [2 120]
                                       [2 130]
                                       [3 143]]
                 :pnlHistory [[1 0]
                              [2 10]
                              [2 15]
                              [3 28]]}
        rows (metrics/returns-history-rows {} summary :all)
        values (mapv second rows)]
    (is (= [1 2 3]
           (mapv first rows)))
    (is (approx= 0 (nth values 0) 1e-12))
    (is (approx= 13.953488372093023 (nth values 1) 1e-12))
    (is (approx= 25.348837209302324 (nth values 2) 1e-12))))

(deftest returns-history-rows-neutralizes-consecutive-large-positive-rebases-test
  (let [summary {:accountValueHistory [[1 100]
                                       [2 1100]
                                       [3 2100]
                                       [4 2310]]
                 :pnlHistory [[1 0]
                              [2 0]
                              [3 0]
                              [4 210]]}
        rows (metrics/returns-history-rows {} summary :all)
        values (mapv second rows)]
    (is (= [1 2 3 4]
           (mapv first rows)))
    (is (approx= 0 (nth values 0) 1e-12))
    (is (approx= 0 (nth values 1) 1e-12))
    (is (approx= 0 (nth values 2) 1e-12))
    (is (approx= 10 (nth values 3) 1e-12))))

(deftest returns-history-rows-neutralizes-high-magnitude-ambiguous-flows-before-fallback-test
  (let [summary {:accountValueHistory [[1 1000]
                                       [2 100]
                                       [3 100]
                                       [4 150]]
                 :pnlHistory [[1 0]
                              [2 6000]
                              [3 5230]
                              [4 5280]]}
        rows (metrics/returns-history-rows {} summary :all)
        values (mapv second rows)]
    (is (= [1 2 3 4]
           (mapv first rows)))
    (is (approx= 0 (nth values 0) 1e-12))
    (is (approx= 0 (nth values 1) 1e-12))
    (is (approx= 0 (nth values 2) 1e-12))
    (is (approx= 50 (nth values 3) 1e-12))))

(deftest daily-compounded-returns-builds-canonical-daily-series-test
  (let [rows [[1000 0]
              [2000 10]
              [3000 21]]
        interval-returns (metrics/cumulative-percent-rows->interval-returns rows)
        daily-returns (metrics/daily-compounded-returns rows)]
    (testing "interval return extraction"
      (is (= [2000 3000]
             (mapv :time-ms interval-returns)))
      (is (approx= 0.1 (get-in interval-returns [0 :return]) 1e-12))
      (is (approx= 0.1 (get-in interval-returns [1 :return]) 1e-12)))
    (testing "daily compounding"
      (is (= 1 (count daily-returns)))
      (is (= "1970-01-01"
             (get-in daily-returns [0 :day])))
      (is (approx= 0.21 (get-in daily-returns [0 :return]) 1e-12)))))

(defn- single-period-percent
  [[prev-av prev-pnl] [cur-av cur-pnl]]
  (second (last (metrics/returns-history-rows {}
                                              {:accountValueHistory [[1 prev-av] [2 cur-av]]
                                               :pnlHistory [[1 prev-pnl] [2 cur-pnl]]}
                                              :all))))

(deftest a-flow-that-swamps-a-dust-balance-is-indeterminate-test
  (is (= 0 (single-period-percent [0.001 0] [0.399 0.4]))))

(deftest a-period-that-starts-below-a-dollar-records-no-return-test
  (is (= 0 (single-period-percent [0.001 0] [0.401 0.4])))
  (is (= 0 (single-period-percent [0.99 0] [0.5 -0.49]))))

(deftest a-balance-of-a-dollar-or-more-screens-flows-as-before-test
  (is (approx= 10 (single-period-percent [100 0] [110 10]) 1e-9))
  (is (= 0 (single-period-percent [1 0] [11 0.5]))))
