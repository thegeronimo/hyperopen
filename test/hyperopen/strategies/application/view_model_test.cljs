(ns hyperopen.strategies.application.view-model-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.actions-test :as at]
            [hyperopen.strategies.application.view-model :as vm]
            [hyperopen.strategies.fixtures :as fx]))

(def saturday-11 (:saturday-11-00 fx/january))

(defn- with-sleeve []
  (let [state (at/base-state)]
    (at/apply-effects state (actions/add-sleeve state :weekend-reversal saturday-11))))

(def sleeve-id (str "sleeve-weekend-reversal-" saturday-11))

(deftest home-model-test
  (let [model (vm/home-model (at/base-state) saturday-11)
        strategy (first (:strategies model))]
    (is (= 1 (count (:strategies model))))
    (is (= [:weekend-reversal "Weekend Relative Reversal" 1] ((juxt :id :name :version) strategy)))
    (is (= [] (:sleeves strategy))))
  (let [sleeve (-> (vm/home-model (with-sleeve) saturday-11) :strategies first :sleeves first)]
    (is (= [sleeve-id :paper false 0 "Main account" nil]
           ((juxt :id :mode :armed? :allocated-usd :account-label :last-run-summary) sleeve)))
    (is (= :entry (get-in sleeve [:next-step :id])))))

(deftest current-run-model-test
  (let [model (vm/current-run-model (with-sleeve) sleeve-id saturday-11)
        header (:header model)]
    (is (= [] (:table model)))
    (is (= vm/empty-table-reason (:empty-reason model)))
    (is (= {:id :entry :kind :enter :label "Entry" :at-ms (:saturday-12-00 fx/january) :countdown-ms fx/hour-ms}
           (:next-step header)))
    (is (= "01:00:00" (:countdown-label header)))
    (is (= "Sat 12:00 ET" (:zone-clock header)))
    (is (string? (:local-clock header)))
    (is (true? (:paper-only-warning? header)))
    (is (= [0 0] ((juxt :long-usd :short-usd) header))))
  (testing "after the week's last step the next step is next Friday's reference snapshot"
    (let [step (:next-step (:header (vm/current-run-model (with-sleeve) sleeve-id (+ (:sunday-20-30 fx/january) fx/hour-ms))))]
      (is (= :reference (:id step)))
      (is (= (+ (:friday-16-00 fx/january) (* 7 24 fx/hour-ms)) (:at-ms step)))))
  (testing "rows from a run's signal table"
    (let [state (assoc-in (with-sleeve) [:strategies :runs "r1"]
                          {:id "r1" :sleeve-id sleeve-id :state :signal-taken :cycle-start-ms 1
                           :signal-table [{:coin "xyz:NVDA" :target-usd 500 :eligible? true}
                                          {:coin "xyz:TSLA" :target-usd -500 :eligible? true}
                                          {:coin "xyz:MU" :eligible? false :exclusion-reason :has-signal-price}]})
          model (vm/current-run-model state sleeve-id saturday-11)]
      (is (= ["NVDA" "TSLA" "MU"] (mapv :ticker (:table model))))
      (is (= [500 500] ((juxt :long-usd :short-usd) (:header model))))
      (is (nil? (:empty-reason model)))
      (is (every? string? (map :trade-href (:table model)))))))

(deftest settings-model-test
  (let [model (vm/settings-model (with-sleeve) sleeve-id)
        params (:parameters model)]
    (is (= :universe-coins (:key (first params))))
    (is (= (count (:parameters fx/document)) (count params)))
    (is (every? #{:backtest :suggested} (map :basis params)))
    (is (= :backtest (:basis (first params))))
    (is (= "1" (:text (some #(when (= :leverage (:key %)) %) params))))
    (is (false? (:can-arm? model)))
    (is (= {:placement-built? false :placement-armed? false} (:gate model)))))

(deftest countdown-label-test
  (is (= "04:05:06" (vm/countdown-label (* 1000 (+ (* 4 3600) (* 5 60) 6)))))
  (is (= "3d 04:05:06" (vm/countdown-label (* 1000 (+ (* 3 86400) (* 4 3600) (* 5 60) 6)))))
  (is (= "now" (vm/countdown-label -1))))
