(ns hyperopen.portfolio.optimizer.actions.other-account-result-test
  "A finished run and the plan staged from it, when another account is shown by
  the time they are used. The orders are sized from the holdings of the account
  the run was made for."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.account.context :as account-context]
            [hyperopen.portfolio.optimizer.actions.execution :as execution-actions]
            [hyperopen.portfolio.optimizer.actions.run :as run-actions]
            [hyperopen.portfolio.optimizer.application.execution-account :as execution-account]
            [hyperopen.portfolio.optimizer.application.run-identity :as run-identity]
            [hyperopen.portfolio.optimizer.application.scenario-workflow :as scenario-workflow]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.view-model.workspace :as workspace]
            [hyperopen.portfolio.optimizer.arrived-holdings :as arrived-holdings]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.trading-settings :as trading-settings]))

(def ^:private account "0x1111111111111111111111111111111111111111")
(def ^:private other-account "0x2222222222222222222222222222222222222222")
(def ^:private subaccount "0x3333333333333333333333333333333333333333")

(def ^:private setup
  (arrived-holdings/with-arrived-holdings
   {:router {:path "/portfolio/optimize/draft"}
    :wallet {:address account
             :agent {:status :ready}}
    :portfolio {:optimizer
                {:draft {:id "draft-1"
                         :universe [{:instrument-id "perp:BTC" :market-type :perp :coin "BTC"}]
                         :objective {:kind :minimum-variance}
                         :return-model {:kind :historical-mean}
                         :risk-model {:kind :diagonal-shrink}
                         :constraints {:long-only? true :max-asset-weight 1.0}
                         :metadata {:dirty? false}}
                 :history-data {:candle-history-by-coin
                                {"BTC" [{:time 1000 :close "100"}
                                        {:time 2000 :close "110"}]}
                                :funding-history-by-coin
                                {"BTC" [{:time-ms 1000 :funding-rate-raw 0}]}
                                :loaded-at-ms 2100}
                 :runtime {:as-of-ms 3000 :stale-after-ms 60000}}}}))

(defn- run-finished
  "`state` with a finished run for the account it shows."
  [state]
  (let [signature (run-identity/build-request-signature
                   (:request (setup-readiness/build-readiness state)))]
    (-> state
        (assoc-in contracts/run-state-path {:status :succeeded :request-signature signature})
        (assoc-in contracts/last-successful-run-path
                  {:request-signature signature
                   :computed-at-ms 3000
                   :result {:status :solved
                            :instrument-ids ["perp:BTC"]
                            :current-weights [0]
                            :target-weights [0.5]}}))))

(defn- saved
  [state effects]
  (reduce (fn [state [effect path value]]
            (if (= :effects/save effect) (assoc-in state path value) state))
          state
          effects))

(def ^:private own-run
  (run-finished setup))

(def ^:private own-plan-staged
  (saved own-run (execution-actions/open-portfolio-optimizer-execution own-run)))

(defn- showing
  [state address]
  (assoc-in state [:wallet :address] address))

(defn- trading-subaccount
  "`state` with the subaccount of `account` selected."
  [state]
  (assoc-in state [:account-context :subaccounts]
            {:selected-address subaccount
             :rows [{:sub-account-user subaccount :master account}]}))

(defn- watching
  "`state` in Spectate Mode for `address`. The wallet still trades its own account."
  [state address]
  (assoc-in state [:account-context :spectate-mode] {:active? true :address address}))

(defn- confirm
  "What confirming the armed plan does."
  [state]
  (execution-actions/confirm-portfolio-optimizer-execution
   (assoc-in state (conj contracts/execution-modal-path :phase) :armed)))

(defn- sent-rows
  "The orders `effects` send, or nil."
  [effects]
  (some (fn [[effect plan]]
          (when (= :effects/execute-portfolio-optimizer-plan effect)
            (mapv (juxt :instrument-id :side) (:rows plan))))
        effects))

(defn- refusal
  [effects]
  (some (fn [[effect path message]]
          (when (and (= :effects/save effect)
                     (= contracts/execution-modal-error-path path))
            message))
        effects))

(defn- judged
  [state]
  (let [readiness (setup-readiness/build-readiness state)]
    {:current? (boolean (workspace/current-result? state readiness))
     :stale? (boolean (workspace/scenario-stale? state readiness))
     :other-accounts? (boolean (workspace/other-accounts-result? state readiness))
     :saved-with-a-scenario? (some? (#'scenario-workflow/attachable-saved-run
                                     state
                                     (get-in state contracts/draft-path)))
     :recalculated? (boolean (seq (run-actions/auto-recompute-stale-portfolio-optimizer-scenario
                                   state)))}))

(def ^:private current
  {:current? true
   :stale? false
   :other-accounts? false
   :saved-with-a-scenario? true
   :recalculated? false})

(def ^:private of-another-account
  {:current? false
   :stale? true
   :other-accounts? true
   :saved-with-a-scenario? false
   :recalculated? false})

(deftest a-result-is-current-only-for-the-account-it-was-made-for-test
  (is (= current (judged own-run)))
  (is (= of-another-account (judged (showing own-run other-account))))
  (is (= current (judged (-> own-run (showing other-account) (showing account))))
      "it is still there when the account comes back")
  (is (= current (judged (showing own-run nil)))
      "nothing is known without an account")
  (let [watched (watching setup other-account)]
    (is (= current (judged (run-finished watched))))
    (is (:other-accounts? (judged (update (run-finished watched) :account-context
                                          dissoc :spectate-mode)))
        "one of an account that was watched"))
  (is (= of-another-account (judged (showing (run-finished (showing setup nil)) account)))
      "a run without an account knew no holdings")
  (is (= {:stale? true :other-accounts? false :recalculated? true}
         (select-keys (judged (assoc-in (showing own-run other-account)
                                        contracts/draft-dirty-path
                                        true))
                      [:stale? :other-accounts? :recalculated?]))
      "an edited draft is calculated again for whoever is shown")
  (doseq [part [:account-type :spot-balances :base-perps]]
    (testing part
      (is (= {:stale? true :other-accounts? false :recalculated? false}
             (select-keys (judged (-> (showing own-run other-account)
                                      (assoc-in contracts/draft-dirty-path true)
                                      (arrived-holdings/without-part part)))
                          [:stale? :other-accounts? :recalculated?]))
          "but not before their holdings are there"))))

(deftest a-plan-is-only-sent-for-the-account-it-was-made-for-test
  (let [open execution-actions/open-portfolio-optimizer-execution
        shown-other (showing own-plan-staged other-account)]
    (is (= [["perp:BTC" :buy]] (sent-rows (confirm own-plan-staged))))
    (testing "staged before the account changed"
      (is (nil? (sent-rows (confirm shown-other))))
      (is (= execution-actions/stale-recommendation-message (refusal (confirm shown-other))))
      (is (= [[:effects/save (conj contracts/execution-modal-path :phase) :staged]
              [:effects/save contracts/execution-modal-error-path
               execution-actions/stale-recommendation-message]]
             (execution-actions/set-portfolio-optimizer-execution-phase shown-other :armed))))
    (testing "staged from the other account's run"
      (let [state (showing own-run other-account)
            plan (get-in (saved state (open state)) (conj contracts/execution-modal-path :plan))]
        (is (= [true :stale-recommendation]
               ((juxt :execution-disabled? :disabled-reason) plan)))))
    (testing "calculated before a wallet was there"
      (let [no-wallet (run-finished (showing setup nil))
            connected (run-finished (showing (saved no-wallet (open no-wallet)) account))
            opened-later (showing no-wallet account)]
        (is (= execution-account/other-accounts-plan-message (refusal (confirm connected))))
        (is (nil? (sent-rows (confirm connected))))
        (is (nil? (get-in (saved opened-later (open opened-later))
                          (conj contracts/execution-modal-path :plan :account-address)
                          :none))
            "it stays nobody's")))
    (testing "staged from a run that noted no account"
      (let [watched (update-in (run-finished (watching setup other-account))
                               (conj contracts/last-successful-run-path
                                     :request-signature :request :current-portfolio)
                               dissoc :address)]
        (is (= other-account
               (get-in (saved watched (open watched))
                       (conj contracts/execution-modal-path :plan :account-address)))
            "it is that of the account shown")))
    (testing "still there when a run for the shown account has finished"
      (let [state (run-finished shown-other)]
        (is (true? (:current? (judged state))))
        (is (nil? (sent-rows (confirm state))))
        (is (= execution-account/other-accounts-plan-message (refusal (confirm state))))
        (is (= [["perp:BTC" :buy]] (sent-rows (confirm (saved state (open state)))))
            "opening the tab again plans for the shown account")))
    (testing "without an account, which has its own message later"
      (is (nil? (refusal (confirm (showing own-plan-staged nil))))))
    (testing "once the account is back"
      (is (= [["perp:BTC" :buy]] (sent-rows (confirm (showing shown-other account))))))))

(def ^:private ledger
  {:rows [{:row-id "perp:BTC"
           :instrument-id "perp:BTC"
           :instrument-type :perp
           :coin "BTC"
           :side :buy
           :quantity 2
           :delta-notional-usd 200
           :status :failed}
          {:row-id "perp:ETH"
           :instrument-id "perp:ETH"
           :instrument-type :perp
           :coin "ETH"
           :side :buy
           :quantity 3
           :delta-notional-usd 300
           :status :submitted
           :response {:status "ok"
                      :response {:data {:statuses [{:filled {:avgPx "100" :totalSz "3"}}]}}}}
          {:row-id "perp:SOL"
           :instrument-id "perp:SOL"
           :instrument-type :perp
           :coin "SOL"
           :side :buy
           :quantity 5
           :price 20
           :delta-notional-usd 100
           :order-type :limit
           :status :resting
           :request {:action {:type "order" :orders [{:a 5 :b true :s "5"}]}}
           :response {:status "ok"
                      :response {:data {:statuses [{:resting {:oid 7}}]}}}}]})

(def ^:private halted-run
  "What the run of `own-plan-staged` has left: an order to resume, one to revert and
  one to update."
  (-> own-plan-staged
      (assoc-in contracts/execution-history-path [(assoc ledger :account-address account)])
      (assoc-in [:asset-selector :market-by-key "perp:SOL"]
                {:coin "SOL" :szDecimals 1 :markRaw "20" :asset-id 5})
      (assoc :orders {:open-orders-hydrated? true
                      :open-orders [{:oid 7 :coin "SOL" :sz "5" :limitPx "20"}]})))

(def ^:private follow-ups
  {"resume" execution-actions/resume-portfolio-optimizer-execution
   "revert" execution-actions/revert-portfolio-optimizer-execution-filled
   "amend" #(execution-actions/amend-portfolio-optimizer-execution-order % "perp:SOL")})

(def ^:private plan-path (conj contracts/execution-modal-path :plan))

(deftest what-follows-a-run-is-only-sent-for-its-account-test
  (doseq [[label act] follow-ups
          :let [refused-with (fn [message state]
                               (is (= [[:effects/save contracts/execution-modal-error-path message]]
                                      (act state))))]]
    (testing label
      (is (some? (sent-rows (act halted-run))))
      (testing "with another account shown"
        (refused-with execution-account/other-accounts-orders-message
                      (showing halted-run other-account)))
      (testing "when the orders went out while the tab was opened for another account"
        (let [state (assoc-in (showing halted-run other-account)
                              (conj plan-path :account-address)
                              other-account)]
          (refused-with execution-account/other-accounts-orders-message state)
          (refused-with execution-account/other-accounts-plan-message (showing state account))))
      (testing "for orders that note no account"
        (let [state (update-in halted-run contracts/execution-history-path
                               (partial mapv #(dissoc % :account-address)))]
          (is (some? (sent-rows (act state))))
          (refused-with execution-account/other-accounts-plan-message
                        (showing state other-account))
          (is (some? (sent-rows (act (update-in (showing state other-account) plan-path
                                                dissoc :account-address))))
              "nor does their plan"))))))

(deftest nothing-is-sent-from-an-account-that-may-not-trade-test
  (doseq [[where message state]
          [["the wallet watches its own account"
            account-context/spectate-mode-read-only-message
            (watching halted-run account)]
           ["its own account is watched while its subaccount is selected"
            account-context/spectate-mode-read-only-message
            (watching (trading-subaccount halted-run) account)]
           ["another wallet watches the account"
            account-context/spectate-mode-read-only-message
            (watching (showing halted-run other-account) account)]
           ["the page of the account as a trader"
            account-context/trader-portfolio-read-only-message
            (assoc-in halted-run [:router :path] (str "/portfolio/trader/" account))]
           ["a subaccount is selected whose row is gone"
            account-context/selected-subaccount-unavailable-message
            (assoc-in (trading-subaccount halted-run) [:account-context :subaccounts :rows] [])]]]
    (testing where
      (doseq [[label act] (assoc follow-ups
                                 "confirm" confirm
                                 "arm" #(execution-actions/set-portfolio-optimizer-execution-phase
                                         % :armed)
                                 "smaller"
                                 execution-actions/restage-portfolio-optimizer-execution-smaller)
              :let [effects (act state)]]
        (testing label
          (is (= message (refusal effects)))
          (is (not-any? #{:armed} (map last effects)))
          (is (= #{:effects/save} (set (map first effects)))))))))

(deftest a-subaccount-does-not-send-what-was-planned-for-its-wallet-test
  (let [locked (assoc-in own-plan-staged [:wallet :agent :status] :locked)
        selected (trading-subaccount own-plan-staged)]
    (is (nil? (sent-rows (confirm selected))))
    (testing "a passkey asked for before the subaccount was selected"
      (is (some #{:effects/unlock-agent-trading} (map first (confirm locked))))
      (is (nil? (sent-rows (confirm (assoc-in (trading-subaccount locked)
                                              [:wallet :agent :status] :ready))))))
    (testing "a draft without assets by now"
      (let [state (assoc-in selected contracts/draft-universe-path [])
            plan (get-in (saved state (execution-actions/open-portfolio-optimizer-execution state))
                         plan-path)]
        (is (true? (:other-accounts? (judged state))))
        (is (= [true :stale-recommendation account]
               ((juxt :execution-disabled? :disabled-reason :account-address) plan))
            "a plan belongs to the account its run was made for")
        (is (nil? (sent-rows (confirm state))))))
    (testing "half of it"
      (let [state (assoc-in (trading-subaccount halted-run)
                            (conj plan-path :account-address)
                            subaccount)]
        (is (= [[:effects/save contracts/execution-modal-error-path
                 execution-account/other-accounts-orders-message]]
               (execution-actions/restage-portfolio-optimizer-execution-smaller state)))
        (is (some? (some #{[:effects/save (conj contracts/execution-modal-path :phase) :staged]}
                         (execution-actions/restage-portfolio-optimizer-execution-smaller
                          halted-run))))))))

(deftest marks-made-for-one-account-stay-out-of-the-plan-for-another-test
  (let [close-instead #(execution-actions/set-portfolio-optimizer-execution-exit
                        % ["perp:ETH"] true)
        newer-books execution-actions/restage-portfolio-optimizer-execution-plan
        marks #(get-in % (conj contracts/execution-modal-path :exit-instrument-ids))
        marked (saved own-plan-staged (close-instead own-plan-staged))
        run-for-other (run-finished (showing marked other-account))
        watched (run-finished (watching setup other-account))
        simulated (saved watched
                         (execution-actions/open-portfolio-optimizer-execution watched))]
    (is (= #{"perp:ETH"} (marks marked)))
    (is (= [[:effects/save plan-path]] (map #(take 2 %) (newer-books marked))))
    (is (true? (:current? (judged run-for-other))))
    (doseq [act [close-instead newer-books]]
      (is (= [] (act run-for-other)))
      (is (seq (act simulated)) "a watched account's plan can be tried out"))
    (is (= #{} (marks (saved run-for-other
                             (execution-actions/open-portfolio-optimizer-execution
                              run-for-other)))))))

(deftest the-choice-to-close-what-is-left-out-is-not-made-beside-a-plan-of-another-account-test
  (let [toggled #(mapv (fn [effect] (vec (take 2 effect)))
                       (execution-actions/set-portfolio-optimizer-execution-auto-exit % false))
        others (showing own-plan-staged other-account)]
    (is (= [[:effects/save [:trading-settings]]
            [:effects/local-storage-set-json trading-settings/storage-key]]
           (take 2 (toggled own-plan-staged))))
    (is (some #{[:effects/save plan-path]} (toggled own-plan-staged)))
    (is (= [] (toggled others)) "the plan would stay as it is and contradict the choice")
    (is (= [] (toggled (run-finished others))))))
