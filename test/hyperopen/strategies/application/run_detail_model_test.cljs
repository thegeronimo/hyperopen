(ns hyperopen.strategies.application.run-detail-model-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.actions-test :as at]
            [hyperopen.strategies.application.run-detail-model :as model]
            [hyperopen.strategies.fixtures :as fx]))

(def saturday-11 (:saturday-11-00 fx/january))
(def sleeve-id (str "sleeve-weekend-reversal-" saturday-11))

(def live-run
  {:id "r1" :sleeve-id sleeve-id :strategy-id :weekend-reversal :provenance :live :state :reconciled
   :cycle-id "2027-W02" :cycle-start-ms 1
   :step-log [{:step-id :reference :at-ms (:friday-16-00 fx/january) :outcome :live}
              {:step-id :signal :at-ms (:saturday-11-00 fx/january) :outcome :reconstructed}
              {:step-id :reconcile :at-ms (:sunday-20-30 fx/january) :outcome :reconciled}]
   :orders {"c2" {:cloid "c2" :coin "xyz:TSLA" :side :sell :size 4 :limit-px 99 :kind :entry :status :rejected
                  :filled-size 0 :error "Insufficient margin" :mid-at-send 100 :sent-at-ms 6}
            "c1" {:cloid "c1" :coin "xyz:NVDA" :side :buy :size 10 :limit-px 101 :kind :entry :status :filled
                  :filled-size 10 :avg-px 100.5 :mid-at-send 100 :sent-at-ms 5}}
   :result {:pnl-usd 80 :fees-usd 3 :risk-intervention-bps 20 :result-usd 77
            :net-return-bps 7.7 :gross-return-bps 8 :cost-bps 0.3
            :paper {:pnl-usd 120 :missed-notional-usd 400}
            :venue-fills [{:cloid "c1" :coin "xyz:NVDA" :time-ms (:saturday-12-00 fx/january) :fee 1.25
                           :oracle-session :after-handover}
                          {:cloid "c1" :coin "xyz:NVDA" :time-ms (+ 1000 (:saturday-12-00 fx/january)) :fee 0.5
                           :oracle-session :after-handover}]}})

(defn- state-with
  [run]
  (-> (at/apply-effects (at/base-state) (actions/add-sleeve (at/base-state) :weekend-reversal saturday-11))
      (assoc-in [:strategies :sleeves sleeve-id :allocated-usd] 10000)
      (assoc-in [:strategies :runs (:id run)] run)))

(deftest unknown-run-is-nil-test
  (is (nil? (model/run-detail-model (state-with live-run) "nope"))))

(deftest run-detail-header-test
  (let [m (model/run-detail-model (state-with live-run) "r1")]
    (is (= ["r1" "2027-W02" :live "live" :reconciled "Weekend Relative Reversal"]
           ((juxt :run-id :cycle-id :provenance :provenance-label :state :strategy-name) m)))
    (is (= 77 (get-in m [:result :result-usd])))
    (is (= (actions/strategy-path :weekend-reversal) (:back-href m)))))

(deftest run-detail-decomposition-test
  (let [rows (:decomposition (model/run-detail-model (state-with live-run) "r1"))
        by-key (into {} (map (juxt :key :usd)) rows)]
    (is (= [:paper-pnl :actual-pnl :missed-notional :fees :funding :risk :net] (mapv :key rows)))
    (is (= {:paper-pnl 120 :actual-pnl 80 :missed-notional 400 :fees 3 :funding 0 :risk 20 :net 77} by-key))
    (is (= "Funding (not yet read)" (:label (nth rows 4)))))
  (testing "a paper run has only the paper line and its net"
    (let [paper (-> live-run (assoc :provenance :paper :orders nil :result {:pnl-usd 55 :result-usd 50}))
          by-key (into {} (map (juxt :key :usd)) (:decomposition (model/run-detail-model (state-with paper) "r1")))]
      (is (= 55 (:paper-pnl by-key)))
      (is (nil? (:actual-pnl by-key)))
      (is (nil? (:risk by-key)))
      (is (= 50 (:net by-key))))))

(deftest run-detail-orders-test
  (let [[first-row second-row :as rows] (:orders (model/run-detail-model (state-with live-run) "r1"))]
    (is (= ["c1" "c2"] (mapv :cloid rows)))
    (is (= ["NVDA" "entry" :buy 10 101 10 100.5 50 1.75 "after hand-over" 0 "filled"]
           ((juxt :ticker :kind :side :size :limit-px :filled :avg-px :cost-bps :fee :oracle-session :unfilled :status)
            first-row)))
    (is (string? (:fill-clock first-row)))
    (is (= ["TSLA" 4 "-" nil "rejected" "Insufficient margin"]
           ((juxt :ticker :unfilled :oracle-session :fee :status :error) second-row)))
    (is (nil? (:fill-clock second-row)))))

(deftest run-detail-paper-orders-test
  (let [paper {:id "p1" :sleeve-id sleeve-id :strategy-id :weekend-reversal :provenance :paper :state :reconciled
               :cycle-start-ms 1
               :fills {:entry [{:coin "xyz:NVDA" :side :buy :size 3 :px 100 :kind :entry :at-ms 10}]
                       :exit [{:coin "xyz:NVDA" :side :sell :size 3 :px 101 :kind :exit :at-ms 20}]}}
        rows (:orders (model/run-detail-model (state-with paper) "p1"))]
    (is (= ["entry" "exit"] (mapv :kind rows)))
    (is (every? #(= "paper" (:status %)) rows))
    (is (= [100 101] (mapv :avg-px rows)))
    (is (every? #(zero? (:unfilled %)) rows))))

(deftest run-detail-snapshots-test
  (let [rows (:snapshots (model/run-detail-model (state-with live-run) "r1"))]
    (is (= [:reference :signal] (mapv :step-id rows)))
    (is (= ["live" "reconstructed"] (mapv :provenance rows)))
    (is (= "Fri 16:00 ET" (:zone-clock (first rows))))
    (is (every? string? (map :local-clock rows)))
    (is (= "Reference snapshot" (:label (first rows))))))
