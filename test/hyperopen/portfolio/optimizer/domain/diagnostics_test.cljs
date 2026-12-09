(ns hyperopen.portfolio.optimizer.domain.diagnostics-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.portfolio.optimizer.domain.diagnostics :as diagnostics]))

(defn- near?
  [expected actual]
  (< (js/Math.abs (- expected actual)) 0.0000001))

(deftest portfolio-diagnostics-compute-exposure-concentration-turnover-and-binding-constraints-test
  (let [result (diagnostics/portfolio-diagnostics
                {:instrument-ids ["A" "B"]
                 :current-weights [0.6 0.4]
                 :target-weights [0.5 0.5]
                 :expected-returns [0.1 0.2]
                 :lower-bounds [0 0]
                 :upper-bounds [0.5 0.8]
                 :covariance [[1 0]
                              [0 4]]})]
    (is (near? 1 (:gross-exposure result)))
    (is (near? 1 (:net-exposure result)))
    (is (near? 2 (:effective-n result)))
    (is (near? 0.5 (:max-weight result)))
    (is (near? 0.1 (:turnover result)))
    (is (= [{:instrument-id "A"
             :constraint :upper-bound
             :weight 0.5
             :bound 0.5}]
           (:binding-constraints result)))
    (is (= :ok (get-in result [:covariance-conditioning :status])))
    (is (contains? (:weight-sensitivity-by-instrument result) "A"))))

(deftest binding-constraints-absorb-solver-convergence-noise-test
  (let [result (diagnostics/portfolio-diagnostics
                {:instrument-ids ["MU" "EWZ" "MID"]
                 :current-weights [0.485 0.22 0.3]
                 :target-weights [-2.84e-10 0.4999999997 0.3]
                 :expected-returns [0.1 0.1 0.1]
                 :lower-bounds [0 -0.5 0]
                 :upper-bounds [0.5 0.5 0.5]
                 :covariance [[1 0 0]
                              [0 1 0]
                              [0 0 1]]})]
    (is (= [{:instrument-id "MU" :constraint :lower-bound :bound 0}
            {:instrument-id "EWZ" :constraint :upper-bound :bound 0.5}]
           (mapv #(dissoc % :weight) (:binding-constraints result)))
        "near-bound solver noise binds; a genuinely interior weight does not")))

(deftest portfolio-diagnostics-reports-signed-exposure-summary-test
  (let [result (diagnostics/portfolio-diagnostics
                {:instrument-ids ["A" "B" "C"]
                 :current-weights [0 0 0]
                 :target-weights [0.7 -0.2 0.1]
                 :lower-bounds [-0.5 -0.5 0]
                 :upper-bounds [1 1 1]
                 :covariance [[1 0 0]
                              [0 1 0]
                              [0 0 1]]})]
    (is (near? 0.8 (:long-exposure result)))
    (is (near? 0.2 (:short-exposure result)))
    (is (near? 1.0 (:gross-exposure result)))
    (is (near? 0.6 (:net-exposure result)))))

(deftest exposure-summary-splits-long-short-gross-and-net-exposure-test
  (let [summary (diagnostics/exposure-summary [0.7 -0.2 0.1 0])]
    (is (near? 0.8 (:long-exposure summary)))
    (is (near? 0.2 (:short-exposure summary)))
    (is (near? 1.0 (:gross-exposure summary)))
    (is (near? 0.6 (:net-exposure summary)))))

(deftest weight-sensitivity-perturbs-top-weights-and-reports-return-range-test
  (let [result (diagnostics/weight-sensitivity
                {:instrument-ids ["A" "B"]
                 :weights [0.7 0.3]
                 :expected-returns [0.1 0.2]
                 :shock 0.01
                 :top-n 1})]
    (is (= ["A"] (mapv :instrument-id result)))
    (is (near? 0.13 (:base-expected-return (first result))))
    (is (near? 0.1303030303 (:down-expected-return (first result))))
    (is (near? 0.1297029703 (:up-expected-return (first result))))
    (is (near? 0.01 (:shock (first result))))))

(defn- sensitivity-rows
  [weights expected-returns]
  (into {}
        (map (juxt :instrument-id identity))
        (diagnostics/weight-sensitivity {:instrument-ids ["A" "B" "C"]
                                         :weights weights
                                         :expected-returns expected-returns
                                         :shock 0.01
                                         :top-n 3})))

(defn- gross-preserving-closed-form
  [gross base side mu shock]
  {:up (/ (* gross (+ base (* side shock mu))) (+ gross shock))
   :down (/ (* gross (- base (* side shock mu))) (- gross shock))})

(defn- straddles-base?
  [{:keys [base-expected-return up-expected-return down-expected-return]}]
  (or (<= down-expected-return base-expected-return up-expected-return)
      (<= up-expected-return base-expected-return down-expected-return)))

(deftest weight-sensitivity-perturbs-short-legs-on-their-own-side-test
  (let [rows (sensitivity-rows [0.5 -0.5] [0.1 0.05])
        a (gross-preserving-closed-form 1 0.025 1 0.1 0.01)
        b (gross-preserving-closed-form 1 0.025 -1 0.05 0.01)]
    (is (near? 0.025 (get-in rows ["A" :base-expected-return])))
    (is (near? (:up a) (get-in rows ["A" :up-expected-return])))
    (is (near? (:down a) (get-in rows ["A" :down-expected-return])))
    (is (near? (:up b) (get-in rows ["B" :up-expected-return])))
    (is (near? (:down b) (get-in rows ["B" :down-expected-return])))
    (is (every? straddles-base? (vals rows)))))

(deftest weight-sensitivity-keeps-a-levered-book-at-its-own-gross-test
  (let [rows (sensitivity-rows [1.5 1.5] [0.1 0.05])
        a (gross-preserving-closed-form 3 0.225 1 0.1 0.01)
        b (gross-preserving-closed-form 3 0.225 1 0.05 0.01)]
    (is (near? 0.225 (get-in rows ["A" :base-expected-return])))
    (is (near? (:up a) (get-in rows ["A" :up-expected-return])))
    (is (near? (:down a) (get-in rows ["A" :down-expected-return])))
    (is (near? (:up b) (get-in rows ["B" :up-expected-return])))
    (is (near? (:down b) (get-in rows ["B" :down-expected-return])))
    (is (every? straddles-base? (vals rows)))))

(deftest weight-sensitivity-closes-a-small-short-without-flipping-it-long-test
  (let [rows (sensitivity-rows [0.6 0.405 -0.005] [0.1 0.05 0.2])]
    (is (near? (/ (* 1.01 (+ 0.06 0.02025)) 1.005)
               (get-in rows ["C" :down-expected-return])))))

(deftest effective-n-is-invariant-to-leverage-and-sign-test
  (let [effective-n (fn [weights]
                      (let [n (count weights)]
                        (:effective-n (diagnostics/portfolio-diagnostics
                                       {:instrument-ids (vec (take n ["A" "B" "C"]))
                                        :current-weights (vec (repeat n 0))
                                        :target-weights weights
                                        :covariance (mapv (fn [i]
                                                            (mapv #(if (= i %) 1 0) (range n)))
                                                          (range n))}))))]
    (is (near? 2 (effective-n [1.5 1.5])))
    (is (near? 2 (effective-n [0.5 -0.5])))
    (is (near? (/ 4 1.42) (effective-n [0.9 0.6 -0.5])))
    (is (near? (effective-n [0.6 0.3 0.1]) (effective-n [1.2 0.6 0.2])))))
