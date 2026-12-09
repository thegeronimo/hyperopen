(ns hyperopen.strategies.application.evaluation-model-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.application.evaluation-model :as model]
            [hyperopen.strategies.fixtures :as fx]))

(def sleeve
  {:id "sleeve-a" :strategy-id (:id fx/document) :strategy-version (:version fx/document)
   :account {:address "" :kind :main :vault-address nil} :mode :paper :armed? true
   :allocated-usd 10000 :parameters {} :created-at-ms 1})

(defn- run [id provenance cycle net & [extra]]
  (merge {:id id :sleeve-id "sleeve-a" :strategy-id (:id fx/document) :strategy-version (:version fx/document)
          :provenance provenance :state :reconciled :cycle-id cycle :cycle-start-ms 0
          :result {:gross-return-bps (+ net 4) :cost-bps 4 :funding-bps 0 :net-return-bps net
                   :realised-cost-bps 4 :risk-intervention-bps 0 :allocated-usd 10000}}
         extra))

(def runs
  [(run "run-sleeve-a-2026-W47" :paper "2026-W47" 30)
   (run "run-sleeve-a-2026-W48" :paper "2026-W48" -10)
   (run "replay-sleeve-a-2026-W47" :replay "2026-W47" 55)
   (run "replay-sleeve-a-2026-W46" :replay "2026-W46" 20)
   (assoc (run "run-sleeve-a-2026-W49" :paper "2026-W49" 99) :state :skipped)])

(def state
  {:strategies {:registry {:documents {[(:id fx/document) (:version fx/document)] fx/document}}
                :sleeves {"sleeve-a" sleeve}
                :runs (into {} (map (juxt :id identity)) runs)
                :ui {:persisted? true}}})

(deftest groups-split-by-provenance-test
  (let [groups (model/run-groups state)]
    (is (= [["sleeve-a" :paper] ["sleeve-a" :replay]] (mapv :key groups)))
    (is (every? #(re-find #"sleeve-a" (:label %)) groups))
    (testing "a run whose sleeve is gone is dropped"
      (is (empty? (model/run-groups (assoc-in state [:strategies :sleeves] {})))))))

(deftest report-model-test
  (let [groups (model/run-groups state)
        report (model/report-model (first groups))]
    (is (= 2 (count (:rows report))) "the skipped run does not count")
    (is (= ["2026-W47" "2026-W48"] (mapv :cycle-id (:rows report))))
    (is (= "+20.0" (:cumulative (second (:rows report)))))
    (is (= [0 30 20] (mapv :cumulative-bps (:curve report))))
    (is (= [0 22.6 45.2] (mapv :expected-bps (:curve report))))
    (is (= 2 (get-in report [:summary :runs])))
    (is (= "50%" (get-in report [:summary :hit-rate])))
    (is (false? (:idealised-fills? report)))
    (is (true? (:idealised-fills? (model/report-model (second groups)))))))

(deftest selected-group-follows-ui-test
  (let [groups (model/run-groups state)]
    (is (= ["sleeve-a" :paper] (:key (model/selected-group state groups))))
    (is (= ["sleeve-a" :replay]
           (:key (model/selected-group (assoc-in state model/report-group-path ["sleeve-a" :replay]) groups))))
    (is (= ["sleeve-a" :paper]
           (:key (model/selected-group (assoc-in state model/report-group-path ["nope" :live]) groups))))))

(deftest compare-model-test
  (let [live-sleeve (assoc sleeve :id "sleeve-live" :mode :live)
        live-runs [(run "run-sleeve-live-2026-W47" :live "2026-W47" 10 {:sleeve-id "sleeve-live"})
                   (run "run-sleeve-live-2026-W40" :live "2026-W40" 70 {:sleeve-id "sleeve-live"})]
        state* (-> state
                   (assoc-in [:strategies :sleeves "sleeve-live"] live-sleeve)
                   (update-in [:strategies :runs] into (map (juxt :id identity)) live-runs))
        rows (model/compare-model (model/run-groups state*))
        by-key (into {} (map (juxt :key identity)) rows)]
    (is (= 3 (count rows)))
    (is (= "--" (:paper-live-gap (get by-key ["sleeve-a" :paper]))))
    (is (= "-20.0 over 1 matched" (:paper-live-gap (get by-key ["sleeve-live" :live])))
        "only the shared W47 cycle is compared: live 10 against paper 30")
    (is (= "Inside" (:inside-band (get by-key ["sleeve-live" :live]))))))

(deftest review-model-test
  (let [review (model/review-model (model/run-groups state))]
    (is (= 1 (count review)))
    (is (= [["sleeve-a" :paper]] (mapv :key (:rows (first review)))) "replay never feeds the review rule")
    (let [row (first (:rows (first review)))]
      (is (= 8 (get-in row [:rule :min-runs])))
      (is (= 339 (get-in row [:rule :max-shortfall-bps])) "2 * 60 * sqrt 8")
      (is (= 2 (:runs row)))
      (is (= 6 (:remaining-runs row)))
      (is (= "+25.2" (:shortfall row)))
      (is (false? (:triggered? row))))
    (testing "a sleeve rule overrides the default and can trigger"
      (let [state* (assoc-in state [:strategies :sleeves "sleeve-a" :review-rule] {:min-runs 2 :max-shortfall-bps 10})
            row (first (:rows (first (model/review-model (model/run-groups state*)))))]
        (is (true? (:triggered? row)))
        (is (= "Review rule triggered" (when (:triggered? row) "Review rule triggered")))))))

(deftest tab-model-and-csv-test
  (let [tab (model/tab-model state)]
    (is (= :report (:view tab)))
    (is (= :compare (:view (model/tab-model (assoc-in state model/portfolio-view-path :compare)))))
    (is (= :report (:view (model/tab-model (assoc-in state model/portfolio-view-path :bogus)))))
    (is (true? (:loaded? tab)))
    (is (= 2 (count (:groups tab))))
    (let [csv (model/report-csv (:report tab))
          lines (clojure.string/split-lines csv)]
      (is (= 3 (count lines)))
      (is (= "cycle,gross_bps,cost_bps,funding_bps,net_bps,realised_cost_bps,risk_intervention_bps,cumulative_net_bps" (first lines)))
      (is (= "2026-W47,+34.0,+4.0,0.0,+30.0,+4.0,0.0,+30.0" (second lines))))
    (is (= "strategy-report-sleeve-a-paper.csv" (model/report-filename (:report tab))))))
