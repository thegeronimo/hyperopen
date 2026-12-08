(ns hyperopen.strategies.domain.sizing-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.domain.sizing :as sizing]))

(defn- near? [expected actual]
  (< (js/Math.abs (- expected actual)) 1e-9))

(deftest contracts-for-target-rounds-toward-zero-test
  (is (= 392.156 (sizing/contracts-for-target 40000 102 3)))
  (is (= -392.156 (sizing/contracts-for-target -40000 102 3)))
  (is (= 100 (sizing/contracts-for-target 10000 100 3)))
  (is (= 99.502 (sizing/contracts-for-target 10000 100.5 3)))
  (is (= -99.502 (sizing/contracts-for-target -10000 100.5 3)))
  (is (= 3 (sizing/contracts-for-target 0.3 0.1 0)) "exact decimal division, no float shortfall")
  (is (= 2.9 (sizing/contracts-for-target 29.99 10 1)))
  (testing "no mid or bad decimals gives zero"
    (is (= 0 (sizing/contracts-for-target 1000 nil 3)))
    (is (= 0 (sizing/contracts-for-target 1000 0 3)))
    (is (= 0 (sizing/contracts-for-target 1000 100 nil)))))

(deftest drop-below-minimum-test
  (let [rows [{:coin "a" :size 0.099 :mid 100}
              {:coin "b" :size 0.1 :mid 100}
              {:coin "c" :size -0.2 :mid 100}
              {:coin "d" :size 0 :mid 100}]
        result (sizing/drop-below-minimum rows)]
    (is (= 10 sizing/min-order-value-usd))
    (is (= [:below-minimum nil nil :below-minimum] (mapv :dropped result)))
    (is (= [nil :below-minimum] (mapv :dropped (sizing/drop-below-minimum [{:size 1 :mid 50} {:size 1 :mid 49}] 50))))))

(deftest project-initial-margin-test
  (let [rows [{:coin "a" :target-usd 40000 :market {:max-leverage 10}}
              {:coin "b" :target-usd -10000 :market {:max-leverage 20}}
              {:coin "c" :target-usd 5000 :market {:max-leverage 10} :dropped :below-minimum}]]
    (is (= 4500 (sizing/project-initial-margin rows)))
    (testing "an account-leverage override applies to its coin"
      (is (= 5000 (sizing/project-initial-margin rows {"b" 10}))))
    (testing "a market with no leverage counts at 1x"
      (is (= 1000 (sizing/project-initial-margin [{:coin "z" :target-usd -1000 :market {}}]))))))

(deftest scale-to-margin-ceiling-test
  (let [rows [{:coin "a" :target-usd 40000 :mid 100 :size 400 :market {:max-leverage 2 :sz-decimals 2}}
              {:coin "b" :target-usd -40000 :mid 100 :size -400 :market {:max-leverage 2 :sz-decimals 2}}]]
    (testing "within the ceiling nothing changes"
      (let [{:keys [scaled? factor] :as result} (sizing/scale-to-margin-ceiling rows 100000 0.5)]
        (is (false? scaled?))
        (is (= 1 factor))
        (is (= 40000 (:projected-margin-usd result)))
        (is (= rows (:rows result)))))
    (testing "exactly at the ceiling is not scaled"
      (is (false? (:scaled? (sizing/scale-to-margin-ceiling rows 80000 0.5)))))
    (testing "over the ceiling every target scales by ceiling over projected"
      (let [{:keys [scaled? factor] :as result} (sizing/scale-to-margin-ceiling rows 50000 0.5)]
        (is (true? scaled?))
        (is (near? 0.625 factor))
        (is (= 25000 (:ceiling-usd result)))
        (is (= [25000 -25000] (mapv :target-usd (:rows result))))
        (is (= [250 -250] (mapv :size (:rows result))))
        (is (near? 25000 (sizing/project-initial-margin (:rows result))))))))
