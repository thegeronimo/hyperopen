(ns hyperopen.strategies.evaluation-actions-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.application.evaluation-model :as model]
            [hyperopen.strategies.evaluation-actions :as actions]
            [hyperopen.strategies.fixtures :as fx]))

(def sleeve
  {:id "sleeve-a" :strategy-id (:id fx/document) :strategy-version (:version fx/document)
   :account {:address "" :kind :main :vault-address nil} :mode :paper :armed? true
   :allocated-usd 10000 :parameters {} :created-at-ms 1})

(def run
  {:id "run-sleeve-a-2026-W47" :sleeve-id "sleeve-a" :strategy-id (:id fx/document)
   :strategy-version (:version fx/document) :provenance :paper :state :reconciled
   :cycle-id "2026-W47" :cycle-start-ms 0
   :result {:gross-return-bps 34 :cost-bps 4 :funding-bps 0 :net-return-bps 30
            :realised-cost-bps 4 :risk-intervention-bps 0 :allocated-usd 10000}})

(def state
  {:strategies {:registry {:documents {[(:id fx/document) (:version fx/document)] fx/document}}
                :sleeves {"sleeve-a" sleeve}
                :runs {(:id run) run}
                :ui {:persisted? true}}})

(deftest group-value-round-trips-test
  (is (= ["sleeve-a" :replay] (actions/value->group-key (actions/group-key->value ["sleeve-a" :replay]))))
  (is (= ["sleeve-weekend-reversal-17|x" :live] (actions/value->group-key "sleeve-weekend-reversal-17|x|live")))
  (is (nil? (actions/value->group-key "nonsense")))
  (is (nil? (actions/value->group-key ""))))

(deftest ensure-loaded-test
  (is (= [[:effects/strategies-io :load-persisted {}]] (actions/ensure-loaded {})))
  (is (= [] (actions/ensure-loaded state))))

(deftest view-and-group-selection-test
  (is (= [[:effects/save model/portfolio-view-path :compare]] (actions/set-portfolio-view state "compare")))
  (is (= [] (actions/set-portfolio-view state :bogus)))
  (is (= [[:effects/save model/report-group-path ["sleeve-a" :paper]]]
         (actions/select-report-group state "sleeve-a|paper")))
  (is (= [] (actions/select-report-group state "x"))))

(deftest set-review-rule-test
  (testing "a typed value is stored on the sleeve and persisted"
    (let [effects (actions/set-review-rule state "sleeve-a" :min-runs "6")
          [[_ path sleeves] io] effects]
      (is (= [:strategies :sleeves] path))
      (is (= 6 (get-in sleeves ["sleeve-a" :review-rule :min-runs])))
      (is (= [:effects/strategies-io :persist-sleeves
              {:sleeves (select-keys sleeves ["sleeve-a"])
               :before (select-keys (get-in state [:strategies :sleeves]) ["sleeve-a"])}]
             io))))
  (testing "a decimal shortfall keeps its fraction, min-runs rounds"
    (is (= 12.5 (get-in (actions/set-review-rule state "sleeve-a" "max-shortfall-bps" "12.5") [0 2 "sleeve-a" :review-rule :max-shortfall-bps])))
    (is (= 7 (get-in (actions/set-review-rule state "sleeve-a" :min-runs "6.6") [0 2 "sleeve-a" :review-rule :min-runs]))))
  (testing "blank text returns the field to the default"
    (let [state* (assoc-in state [:strategies :sleeves "sleeve-a" :review-rule] {:min-runs 3 :max-shortfall-bps 10})
          sleeves (get-in (actions/set-review-rule state* "sleeve-a" :min-runs "") [0 2])]
      (is (= {:max-shortfall-bps 10} (get-in sleeves ["sleeve-a" :review-rule])))))
  (testing "garbage, zero, unknown fields and unknown sleeves change nothing"
    (is (= [] (actions/set-review-rule state "sleeve-a" :min-runs "abc")))
    (is (= [] (actions/set-review-rule state "sleeve-a" :min-runs "0")))
    (is (= [] (actions/set-review-rule state "sleeve-a" :colour "3")))
    (is (= [] (actions/set-review-rule state "nope" :min-runs "3"))))
  (testing "before storage has loaded nothing is persisted"
    (is (= 1 (count (actions/set-review-rule (assoc-in state [:strategies :ui :persisted?] false) "sleeve-a" :min-runs "6"))))))

(deftest export-report-test
  (let [[[effect op params]] (actions/export-report state)]
    (is (= [:effects/strategies-io :download-text] [effect op]))
    (is (= "strategy-report-sleeve-a-paper.csv" (:filename params)))
    (is (re-find #"2026-W47,\+34.0" (:text params))))
  (is (= [] (actions/export-report (assoc-in state [:strategies :runs] {})))))
