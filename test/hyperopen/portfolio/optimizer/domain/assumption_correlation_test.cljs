(ns hyperopen.portfolio.optimizer.domain.assumption-correlation-test
  "Adding a conservative-assumption asset keeps every volatility and lowers
  only the assumed correlations the measured ones cannot hold."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.optimizer.domain.assumption-correlation :as ac]
            [hyperopen.portfolio.optimizer.domain.risk :as risk]))

(defn- near? [a b tol]
  (and (number? a) (number? b) (<= (js/Math.abs (- a b)) tol)))

(defn- diag [m] (mapv #(get-in m [% %]) (range (count m))))

(defn- correlation-of [cov r c]
  (/ (get-in cov [r c]) (js/Math.sqrt (* (get-in cov [r r]) (get-in cov [c c])))))

(defn- codes [result] (set (map :code (:warnings result))))

(defn- psd? [cov]
  (not= :not-positive-semidefinite (:status (risk/covariance-conditioning cov))))

(def ^:private conservative {"X" {:volatility 0.8 :correlation-floor 0.75}})

(deftest uncorrelated-assets-keep-their-volatility-test
  (let [base {:instrument-ids ["A" "B" "C"]
              :covariance [[0.25 0 0] [0 0.64 0] [0 0 1.44]]}
        out (risk/augment-risk-result-with-assumptions base conservative)
        cov (:covariance out)]
    (is (= ["A" "B" "C" "X"] (:instrument-ids out)))
    (is (every? true? (map #(near? %1 %2 1e-12) [0.25 0.64 1.44 0.64] (diag cov)))
        "no variance is inflated to fit the floor")
    (doseq [idx (range 3)]
      (is (near? (/ 1 (js/Math.sqrt 3)) (correlation-of cov idx 3) 1e-5)
          "each correlation comes down only to the largest the base allows"))
    (is (contains? (codes out) :assumption-correlation-lowered))
    (is (not (contains? (codes out) :psd-repair-applied)))
    (is (psd? cov))))

(deftest the-audit-counterexample-gives-the-closest-correlations-test
  (let [out (risk/augment-risk-result-with-assumptions
             {:instrument-ids ["A" "B"] :covariance [[0.04 0] [0 0.09]]}
             conservative)
        cov (:covariance out)]
    (is (near? 0.04 (get-in cov [0 0]) 1e-12))
    (is (near? 0.09 (get-in cov [1 1]) 1e-12))
    (is (near? (/ 1 (js/Math.sqrt 2)) (correlation-of cov 0 2) 1e-5))
    (is (near? (/ 1 (js/Math.sqrt 2)) (correlation-of cov 1 2) 1e-5))))

(deftest consistent-correlations-are-kept-exactly-test
  (let [base {:instrument-ids ["A" "B"]
              :covariance [[0.25 (* 0.75 0.5 0.8)] [(* 0.75 0.5 0.8) 0.64]]}
        out (risk/augment-risk-result-with-assumptions base conservative)
        cov (:covariance out)]
    (is (= (* 0.75 0.5 0.8) (get-in cov [0 2])))
    (is (= (* 0.75 0.8 0.8) (get-in cov [1 2])))
    (is (empty? (:warnings out)))))

(deftest a-repaired-base-does-not-turn-the-asset-into-a-free-diversifier-test
  (let [vols [0.5 0.8 1.2]
        corr [[1 0.9 0.9] [0.9 1 -0.9] [0.9 -0.9 1]]
        raw (mapv (fn [r] (mapv (fn [c] (* (get-in corr [r c]) (vols r) (vols c))) (range 3))) (range 3))
        base-cov (:covariance (risk/repair-psd raw))
        out (risk/augment-risk-result-with-assumptions
             {:instrument-ids ["A" "B" "C"] :covariance base-cov}
             conservative)
        cov (:covariance out)
        assumed (mapv #(correlation-of cov % 3) (range 3))]
    (is (every? true? (map #(near? %1 %2 1e-12) (conj (diag base-cov) 0.64) (diag cov)))
        "the repaired base keeps its variances and the asset keeps its own")
    (is (every? #(> % 0.4) assumed)
        "the correlations stay near the floor instead of collapsing toward zero")
    (is (not (contains? (codes out) :psd-repair-applied)))
    (is (psd? cov))))

(deftest a-replaced-row-uses-the-assumed-volatility-test
  (let [out (risk/augment-risk-result-with-assumptions
             {:instrument-ids ["A" "X"] :covariance [[0.25 -0.01] [-0.01 0.0009]]}
             conservative)
        cov (:covariance out)]
    (is (= ["A" "X"] (:instrument-ids out)))
    (is (near? 0.64 (get-in cov [1 1]) 1e-12))
    (is (= (* 0.75 0.5 0.8) (get-in cov [0 1])))))

(deftest two-assumption-assets-are-placed-against-each-other-test
  (let [out (risk/augment-risk-result-with-assumptions
             {:instrument-ids ["A" "B"] :covariance [[0.04 -0.03] [-0.03 0.09]]}
             {"X" {:volatility 0.8 :correlation-floor 0.75}
              "Y" {:volatility 1.0 :correlation-floor 0.5}})
        cov (:covariance out)]
    (is (= ["A" "B" "X" "Y"] (:instrument-ids out)))
    (is (every? true? (map #(near? %1 %2 1e-12) [0.04 0.09 0.64 1.0] (diag cov))))
    (is (psd? cov))
    (is (not (contains? (codes out) :psd-repair-applied)))))

(deftest closest-feasible-row-test
  (testing "a feasible row comes back unchanged"
    (is (= {:row [0.3 0.4] :lowered? false}
           (ac/closest-feasible-row [[1 0.2] [0.2 1]] [0.3 0.4]))))
  (testing "an infeasible row lands just inside the boundary"
    (let [{:keys [row lowered?]} (ac/closest-feasible-row [[1 0] [0 1]] [0.9 0.9])]
      (is lowered?)
      (is (near? (- 1 ac/slack) (reduce + (map * row row)) 1e-9)))))
