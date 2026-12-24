(ns hyperopen.strategies.application.view-model-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.actions-test :as at]
            [hyperopen.strategies.application.view-model :as vm]
            [hyperopen.strategies.catalog.weekend-reversal :as weekend]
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
    (is (= [:weekend-reversal "Weekend Relative Reversal" 2] ((juxt :id :name :version) strategy)) "the latest shipped version")
    (is (= [] (:sleeves strategy))))
  (let [sleeve (-> (vm/home-model (with-sleeve) saturday-11) :strategies first :sleeves first)]
    (is (= [sleeve-id :paper false 0 "Main account" nil]
           ((juxt :id :mode :armed? :allocated-usd :account-label :last-run-summary) sleeve)))
    (is (= :entry (get-in sleeve [:next-step :id])))
    (is (true? (:removable? sleeve)))))

(deftest pending-action-reaches-the-sleeve-screens-test
  (let [held (assoc-in (with-sleeve) [:strategies :runs "r1"]
                       {:id "r1" :sleeve-id sleeve-id :strategy-id :weekend-reversal :strategy-version 1 :provenance :paper
                        :state :holding :cycle-start-ms 1 :held-step {:step-id :exit}
                        :attention [{:id "r1/held-exit/2" :kind :held-exit :at-ms 2 :message "The exit is late."}]})
        model (vm/current-run-model held sleeve-id saturday-11 false)]
    (is (= {:kind :held-exit :label "Confirm and close now" :action [[:actions/strategies-confirm-resume sleeve-id]] :message "The exit is late."}
           (:pending-action model)))
    (is (true? (-> (vm/home-model held saturday-11) :strategies first :sleeves first :needs-action?)))
    (is (nil? (:pending-action (vm/current-run-model (with-sleeve) sleeve-id saturday-11 false))))))

(deftest home-sleeve-removable-test
  (let [home-sleeve (fn [state] (-> (vm/home-model state saturday-11) :strategies first :sleeves first))
        armed (assoc-in (with-sleeve) [:strategies :sleeves sleeve-id :armed?] true)
        holding (assoc-in (with-sleeve) [:strategies :runs "r1"]
                          {:id "r1" :sleeve-id sleeve-id :strategy-id :weekend-reversal :state :holding :provenance :paper :cycle-start-ms 1})
        ended (assoc-in (with-sleeve) [:strategies :runs "r1"]
                        {:id "r1" :sleeve-id sleeve-id :strategy-id :weekend-reversal :state :reconciled :provenance :paper :cycle-start-ms 1})]
    (is (false? (:removable? (home-sleeve armed))))
    (is (false? (:removable? (home-sleeve holding))))
    (is (true? (:removable? (home-sleeve ended))))))

(def ^:private on-the-second-account
  {:id "r1" :sleeve-id sleeve-id :strategy-id :weekend-reversal :state :holding :provenance :live :cycle-start-ms 1
   :account {:address at/sub-address :kind :subaccount :vault-address at/sub-address}})

(deftest screens-name-the-account-of-the-open-run-test
  (let [state (assoc-in (with-sleeve) [:strategies :runs "r1"] on-the-second-account)
        ended (assoc-in state [:strategies :runs "r1" :state] :reconciled)
        header-label (fn [state] (get-in (vm/current-run-model state sleeve-id saturday-11 false) [:header :account-label]))
        home-label (fn [state] (-> (vm/home-model state saturday-11) :strategies first :sleeves first :account-label))]
    (is (= ["Weekend" "Main account"] (mapv header-label [state ended])))
    (is (= ["Weekend" "Main account"] (mapv home-label [state ended])))
    (testing "the settings show the account of the next run and say that the open one stays"
      (is (= "Main account" (:account-label (vm/settings-model state sleeve-id))))
      (is (= "The open run stays on Weekend. A change here applies to the next run."
             (:account-note (vm/settings-model state sleeve-id))))
      (is (nil? (:account-note (vm/settings-model ended sleeve-id))))
      (is (nil? (:account-note (vm/settings-model (update-in state [:strategies :runs "r1"] dissoc :account) sleeve-id)))
          "a run without an account of its own follows the setting"))))

(deftest a-removal-names-the-account-to-connect-test
  (let [state (-> (with-sleeve)
                  (assoc-in [:strategies :runs "r1"] on-the-second-account)
                  (assoc-in [:account-context :subaccounts :rows] []))
        pressed (at/apply-effects state (actions/remove-sleeve state sleeve-id))]
    (is (= "This run is still open and may hold positions on 0x2222…2222. Connect that account, press Flatten and wait until the run has ended, then remove the sleeve."
           (:remove-error (vm/settings-model pressed sleeve-id))))))

(deftest a-refused-removal-names-the-way-out-test
  (let [with-run (fn [state run-state]
                   (assoc-in state [:strategies :runs "r1"]
                             {:id "r1" :sleeve-id sleeve-id :strategy-id :weekend-reversal :state run-state :provenance :paper :cycle-start-ms 1}))
        pressed (fn [state] (at/apply-effects state (actions/remove-sleeve state sleeve-id)))
        error-of (fn [state] (:remove-error (vm/settings-model state sleeve-id)))
        open (with-run (with-sleeve) :holding)]
    (is (nil? (error-of open)) "nothing is said before the button is pressed")
    (is (= "This run is still open and may hold positions. Press Flatten and wait until the run has ended, then remove the sleeve."
           (error-of (pressed open))))
    (is (= "This run has closed its positions and waits for its result. Arm the sleeve until the run has ended, then remove the sleeve."
           (error-of (pressed (with-run (with-sleeve) :flat)))))
    (testing "the message follows the state it was written for"
      (is (= "Pause the sleeve before you remove it."
             (error-of (-> (pressed open) (with-run :aborted) (assoc-in [:strategies :sleeves sleeve-id :armed?] true)))))
      (is (nil? (error-of (-> (pressed open) (with-run :aborted))))))))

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

(deftest current-run-model-run-fields-test
  (let [reconciled {:id "r1" :sleeve-id sleeve-id :state :reconciled :cycle-id "2026-W01" :cycle-start-ms 1
                    :runner-health :ok :runner-note "all good"
                    :step-log [{:step-id :reference :at-ms (:friday-16-00 fx/january) :outcome :live :note "taken"}
                               {:step-id :reconcile :at-ms (:sunday-20-30 fx/january) :outcome :reconciled}]
                    :result {:net-return-bps 12.5 :gross-return-bps 15 :cost-bps 2.5 :result-usd 125}}
        model (vm/current-run-model (assoc-in (with-sleeve) [:strategies :runs "r1"] reconciled) sleeve-id saturday-11 true)]
    (is (= [:reconciled "2026-W01" "all good"] ((juxt :run-state :cycle-id :runner-note) model)))
    (is (= :ok (get-in model [:header :runner-health])))
    (is (= [12.5 15 2.5 125] ((juxt :net-bps :gross-bps :cost-bps :result-usd) (:result model))))
    (is (= 2 (count (:step-log model))))
    (is (= ["Reference" "live" "taken"] ((juxt :step-label :outcome :note) (first (:step-log model)))))
    (is (every? string? (map :zone-clock (:step-log model))))
    (is (every? string? (map :local-clock (:step-log model)))))
  (let [skipped {:id "r2" :sleeve-id sleeve-id :state :skipped :skip-reason "Too few markets" :cycle-start-ms 1}
        model (vm/current-run-model (assoc-in (with-sleeve) [:strategies :runs "r2"] skipped) sleeve-id saturday-11 false)]
    (is (= [:skipped "Too few markets" nil] ((juxt :run-state :skip-reason :result) model)))
    (is (false? (get-in model [:dev-clock :enabled?]))))
  (testing "no run"
    (let [model (vm/current-run-model (with-sleeve) sleeve-id saturday-11 true)]
      (is (nil? (:run-state model)))
      (is (= [] (:step-log model)))
      (is (= {:enabled? true :clock-ms nil :label "system" :next-at-ms (:saturday-12-00 fx/january)}
             (:dev-clock model)))
      (is (= {:status nil :rows []} (select-keys (:replay model) [:status :rows])))))
  (testing "the dev clock drives the countdown"
    (let [state (assoc-in (with-sleeve) [:strategies :dev :clock-ms] (+ saturday-11 (quot fx/hour-ms 2)))
          model (vm/current-run-model state sleeve-id saturday-11 true)]
      (is (= (+ saturday-11 (quot fx/hour-ms 2)) (get-in model [:dev-clock :clock-ms])))
      (is (not= "01:00:00" (get-in model [:header :countdown-label])))))
  (testing "replay status and rows"
    (let [replayed (fn [id start net] {:id id :sleeve-id sleeve-id :state :reconciled :provenance :replay
                                       :cycle-id id :cycle-start-ms start :signal {:eligible-count 6}
                                       :result {:net-return-bps net :result-usd (* 10 net)}})
          state (-> (with-sleeve)
                    (assoc-in [:strategies :runs "a"] (replayed "a" 1 5))
                    (assoc-in [:strategies :runs "b"] (replayed "b" 2 7))
                    (assoc-in [:strategies :replay sleeve-id] {:status :done :count 2}))
          replay (:replay (vm/current-run-model state sleeve-id saturday-11 false))]
      (is (= ["b" "a"] (mapv :id (:rows replay))))
      (is (= [6 7 70] ((juxt :eligible-count :net-bps :result-usd) (first (:rows replay)))))
      (is (= "2 replay runs" (:label replay)))
      (is (= "Sized at $10000 because the sleeve has no allocation yet." (:sizing-note replay)))
      (is (nil? (:sizing-note (:replay (vm/current-run-model (assoc-in state [:strategies :sleeves sleeve-id :allocated-usd] 500) sleeve-id saturday-11 false)))))
      (is (false? (:busy? replay)))
      (is (nil? (:result (vm/current-run-model state sleeve-id saturday-11 false))))
      (is (true? (:busy? (:replay (vm/current-run-model (assoc-in state [:strategies :replay sleeve-id :status] :running)
                                                         sleeve-id saturday-11 false)))))
      (is (= "Replay failed: boom"
             (:label (:replay (vm/current-run-model (assoc-in state [:strategies :replay sleeve-id] {:status :error :message "boom"})
                                                    sleeve-id saturday-11 false))))))))

(deftest settings-model-test
  (let [model (vm/settings-model (with-sleeve) sleeve-id)
        params (:parameters model)]
    (is (= :excluded-coins (:key (first params))))
    (is (= (count (:parameters weekend/document)) (count params)))
    (is (every? #{:backtest :suggested} (map :basis params)))
    (is (= :backtest (:basis (second params))))
    (is (= "1" (:text (some #(when (= :leverage (:key %)) %) params))))
    (is (false? (:can-arm? model)))
    (is (= {:placement-built? false :placement-armed? false} (:gate model)))
    (is (= :off-in-build (:gate-status model)))
    (is (false? (:can-flatten? model)))))

(deftest settings-model-gate-and-flatten-test
  (let [state (assoc-in (with-sleeve) [:strategies :runs "r1"]
                        {:id "r1" :sleeve-id sleeve-id :state :holding :provenance :live :cycle-start-ms 1})
        model (vm/settings-model state sleeve-id :on)]
    (is (= :on (:gate-status model)))
    (is (= {:placement-built? true :placement-armed? true} (:gate model)))
    (is (true? (:can-flatten? model)))
    (is (= {:placement-built? true :placement-armed? false}
           (:gate (vm/settings-model state sleeve-id :not-armed))))))

(def live-orders
  {"c1" {:cloid "c1" :coin "xyz:NVDA" :side :buy :size 10 :limit-px 101 :kind :entry :status :filled
         :filled-size 10 :avg-px 100.5 :mid-at-send 100 :sent-at-ms 5}
   "c2" {:cloid "c2" :coin "xyz:TSLA" :side :sell :size 4 :limit-px 99 :kind :entry :status :resting
         :filled-size 2 :avg-px 99.5 :mid-at-send 100 :sent-at-ms 6}})

(defn- live-state
  [run]
  (-> (with-sleeve)
      (assoc-in [:strategies :sleeves sleeve-id :mode] :live)
      (assoc-in [:strategies :runs "r1"]
                (merge {:id "r1" :sleeve-id sleeve-id :strategy-id :weekend-reversal :provenance :live
                        :cycle-start-ms 1 :cycle-id "2027-W02"
                        :signal-table [{:coin "xyz:NVDA" :target-usd 1000 :eligible? true}
                                       {:coin "xyz:TSLA" :target-usd -1000 :eligible? true}
                                       {:coin "xyz:MU" :eligible? false :exclusion-reason :thin}]
                        :intents {:entry [{:coin "xyz:NVDA"} {:coin "xyz:TSLA"}]}
                        :entry-window-end-ms (:saturday-12-00 fx/january)}
                       run))))

(deftest cost-bps-vs-mid-test
  (is (= 50 (vm/cost-bps-vs-mid :buy 100.5 100)))
  (is (= 50 (vm/cost-bps-vs-mid :sell 99.5 100)))
  (is (= -50 (vm/cost-bps-vs-mid :buy 99.5 100)))
  (is (nil? (vm/cost-bps-vs-mid :buy nil 100)))
  (is (nil? (vm/cost-bps-vs-mid :buy 100 0))))

(deftest current-run-model-approval-test
  (let [model (vm/current-run-model (live-state {:state :entry-pending}) sleeve-id saturday-11 false :on)
        approval (:approval model)]
    (is (= :pending (:state approval)))
    (is (= [2 1000 1000] ((juxt :orders-count :long-usd :short-usd) approval)))
    (is (= "Sat 12:00 ET" (:window-end-clock approval)))
    (is (nil? (:refusal approval)))
    (doseq [gate-status [:off-in-build :not-armed]]
      (is (= "Placing orders is switched off. This entry cannot be approved."
             (get-in (vm/current-run-model (live-state {:state :entry-pending}) sleeve-id saturday-11 false gate-status) [:approval :refusal]))
          (name gate-status)))
    (is (false? (:show-orders? model)))
    (is (= :on (get-in model [:header :gate-status]))))
  (let [approval (:approval (vm/current-run-model (live-state {:state :entering :orders live-orders})
                                                  sleeve-id saturday-11 false :on))]
    (is (= :approved (:state approval)))
    (is (= [2 2] ((juxt :answered :total) approval))))
  (is (= 1 (:answered (:approval (vm/current-run-model
                                  (live-state {:state :entering :orders (dissoc live-orders "c2")})
                                  sleeve-id saturday-11 false :on)))))
  (testing "paper runs and other states carry no approval"
    (is (nil? (:approval (vm/current-run-model (live-state {:state :holding}) sleeve-id saturday-11 false :on))))
    (is (nil? (:approval (vm/current-run-model (live-state {:state :entry-pending :provenance :paper})
                                               sleeve-id saturday-11 false :on))))))

(deftest current-run-model-order-columns-test
  (let [model (vm/current-run-model (live-state {:state :entering :orders live-orders}) sleeve-id saturday-11 false :on)
        [nvda tsla mu] (:table model)]
    (is (true? (:show-orders? model)))
    (is (= [10 100.5 50 :filled] ((juxt :order-filled :order-avg-px :order-cost-bps :order-status) nvda)))
    (is (= [-2 99.5 50 :resting] ((juxt :order-filled :order-avg-px :order-cost-bps :order-status) tsla)))
    (is (= [nil nil nil nil] ((juxt :order-filled :order-avg-px :order-cost-bps :order-status) mu)))
    (testing "an order that never left is not shown as filled"
      (let [orders (-> live-orders (assoc-in ["c1" :status] :not-sent) (assoc-in ["c1" :filled-size] 0))
            table (:table (vm/current-run-model (live-state {:state :entering :orders orders}) sleeve-id saturday-11 false :on))]
        (is (= [0 :not-sent] ((juxt :order-filled :order-status) (first table))))))))

(deftest current-run-model-gate-residual-and-detail-path-test
  (is (nil? (get-in (vm/current-run-model (with-sleeve) sleeve-id saturday-11 false :on) [:header :gate-status])))
  (is (= :not-armed (get-in (vm/current-run-model (live-state {:state :holding}) sleeve-id saturday-11 false :not-armed)
                            [:header :gate-status])))
  (is (= :off-in-build (get-in (vm/current-run-model (live-state {:state :holding}) sleeve-id saturday-11)
                               [:header :gate-status])))
  (testing "residual positions after an exit pass"
    (is (= 2 (:residual-count (vm/current-run-model
                               (live-state {:state :exit-submitted :unpriced ["xyz:NVDA" "xyz:MU"]})
                               sleeve-id saturday-11 false :on))))
    (is (= 1 (:residual-count (vm/current-run-model
                               (live-state {:state :exit-submitted :orders live-orders :venue-positions {"xyz:NVDA" 3 "xyz:MU" 5}})
                               sleeve-id saturday-11 false :on)))
        "a position the run did not open is not counted")
    (is (nil? (:residual-count (vm/current-run-model (live-state {:state :exit-submitted}) sleeve-id saturday-11 false :on))))
    (is (nil? (:residual-count (vm/current-run-model
                                (live-state {:state :holding :unpriced ["xyz:NVDA"]}) sleeve-id saturday-11 false :on)))))
  (testing "run detail path only for a finished run"
    (is (nil? (:run-detail-path (vm/current-run-model (live-state {:state :holding}) sleeve-id saturday-11 false :on))))
    (is (= (actions/run-path :weekend-reversal "r1")
           (:run-detail-path (vm/current-run-model (live-state {:state :reconciled}) sleeve-id saturday-11 false :on))))))

(deftest countdown-label-test
  (is (= "04:05:06" (vm/countdown-label (* 1000 (+ (* 4 3600) (* 5 60) 6)))))
  (is (= "3d 04:05:06" (vm/countdown-label (* 1000 (+ (* 3 86400) (* 4 3600) (* 5 60) 6)))))
  (is (= "now" (vm/countdown-label -1))))
