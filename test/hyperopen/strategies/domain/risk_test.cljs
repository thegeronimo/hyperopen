(ns hyperopen.strategies.domain.risk-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.domain.risk :as risk]))

(defn- breached? [verdict] (:breached? verdict))

(deftest verdict-shape-test
  (let [v (risk/run-loss-limit {:run-pnl-usd -3000 :equity-usd 10000 :limit-fraction 0.25})]
    (is (= :run-loss-limit (:control v)))
    (is (true? (:breached? v)))
    (is (= :close-all (:action v)))
    (is (= :risk-control (:attribution v)))
    (is (string? (:reason v))))
  (testing "an unbreached verdict has no action"
    (is (= :none (:action (risk/run-loss-limit {:run-pnl-usd 0 :equity-usd 10000 :limit-fraction 0.25}))))))

(deftest run-loss-limit-boundary-test
  (let [check #(breached? (risk/run-loss-limit {:run-pnl-usd % :equity-usd 10000 :limit-fraction 0.25}))]
    (is (false? (check -2499)) "just under the limit")
    (is (true? (check -2500)) "at the limit")
    (is (true? (check -2501)) "over the limit")
    (is (false? (check 500)) "a gain")))

(deftest margin-ceiling-boundary-test
  (let [run #(risk/margin-ceiling {:margin-used-usd % :equity-usd 10000 :ceiling-fraction 0.5})]
    (is (false? (breached? (run 4999))))
    (is (false? (breached? (run 5000))) "at the ceiling is fine")
    (is (true? (breached? (run 5001))))
    (is (= :reduce-all (:action (run 5001))))
    (is (= 0.5 (:factor (run 10000))) "reduce every position to ceiling over used")
    (is (= 1 (:factor (run 4000))))))

(deftest net-exposure-boundary-test
  (let [run #(risk/net-exposure {:long-usd %1 :short-usd %2 :gross-usd 10000 :tolerance-fraction 0.25})]
    (is (false? (breached? (run 6249 3751))))
    (is (false? (breached? (run 6250 3750))) "a gap at the tolerance is fine")
    (is (true? (breached? (run 6251 3749))))
    (is (true? (breached? (run 3749 6251))) "either side")
    (is (= :alert (:action (run 6251 3749))))
    (is (= 2502 (:gap-usd (run 6251 3749))))))

(deftest price-bound-boundary-test
  (let [run #(risk/price-bound {:coin "xyz:NVDA" :mid % :reference-px 100 :max-leverage 10})]
    (is (false? (breached? (run 109.9))))
    (is (false? (breached? (run 109.99989))) "just under the bound less the tolerance")
    (is (true? (breached? (run 109.99991))) "within the float tolerance of the bound")
    (is (true? (breached? (run 110))) "at the bound")
    (is (true? (breached? (run 112))) "past the bound")
    (is (true? (breached? (run 90))) "the lower bound")
    (is (= :exclude (:action (run 110))))
    (is (= "xyz:NVDA" (:coin (run 110)))))
  (testing "twenty-times leverage bounds at five percent"
    (is (true? (breached? (risk/price-bound {:mid 105 :reference-px 100 :max-leverage 20}))))
    (is (false? (breached? (risk/price-bound {:mid 104.9 :reference-px 100 :max-leverage 20}))))))

(deftest cost-ceiling-boundary-test
  (let [run #(risk/cost-ceiling {:taker-fee-bps %1 :half-spread-bps %2 :ceiling-bps 10})]
    (is (false? (breached? (run 2.5 2.25))))
    (is (false? (breached? (run 2.5 2.5))) "a cost at the ceiling is fine")
    (is (true? (breached? (run 2.5 2.75))))
    (is (= :pause-entries (:action (run 2.5 2.75))))
    (is (= 11 (:cost-bps (run 2.5 3))))))

(deftest drawdown-stop-boundary-test
  (let [run #(risk/drawdown-stop {:equity-usd % :peak-equity-usd 10000 :stop-fraction 0.25})]
    (is (false? (breached? (run 7501))))
    (is (true? (breached? (run 7500))) "at the stop")
    (is (true? (breached? (run 7499))))
    (is (= :pause-entries (:action (run 7500))))
    (is (false? (breached? (run 12000))) "above the peak")))

(deftest missing-inputs-are-not-breaches-test
  (is (false? (breached? (risk/run-loss-limit {:run-pnl-usd nil :equity-usd 10000 :limit-fraction 0.25}))))
  (is (false? (breached? (risk/price-bound {:mid 100 :reference-px 0 :max-leverage 10}))))
  (is (false? (breached? (risk/drawdown-stop {:equity-usd 1 :peak-equity-usd 0 :stop-fraction 0.1})))))

(deftest evaluate-all-test
  (let [verdicts (risk/evaluate-all
                  {:run-loss-limit {:run-pnl-usd -100 :equity-usd 10000 :limit-fraction 0.25}
                   :margin-ceiling {:margin-used-usd 6000 :equity-usd 10000 :ceiling-fraction 0.5}
                   :net-exposure {:long-usd 5000 :short-usd 5000 :gross-usd 10000 :tolerance-fraction 0.25}
                   :price-bound [{:coin "xyz:A" :mid 100 :reference-px 100 :max-leverage 10}
                                 {:coin "xyz:B" :mid 111 :reference-px 100 :max-leverage 10}]
                   :cost-ceiling {:taker-fee-bps 2.5 :half-spread-bps 2.5 :ceiling-bps 10}
                   :drawdown-stop {:equity-usd 7000 :peak-equity-usd 10000 :stop-fraction 0.25}})]
    (is (= 7 (count verdicts)))
    (is (= [:margin-ceiling :price-bound :drawdown-stop] (mapv :control (filter :breached? verdicts))))
    (is (= [true true true false false false false] (mapv :breached? verdicts)) "breached first")
    (is (= "xyz:B" (:coin (second verdicts))))
    (is (= [:reduce-all :exclude :pause-entries] (risk/breached-actions verdicts)))
    (is (every? #(= :risk-control (:attribution %)) verdicts)))
  (testing "absent controls are not evaluated"
    (is (= [] (risk/evaluate-all {})))))
