(ns hyperopen.portfolio.optimizer.application.pipeline-workflow-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.optimizer.application.progress :as progress]
            [hyperopen.portfolio.optimizer.application.pipeline-workflow :as workflow]
            [hyperopen.portfolio.optimizer.application.scenario-workflow :as scenario-workflow]
            [hyperopen.portfolio.optimizer.arrived-holdings :as arrived-holdings]
            [hyperopen.portfolio.optimizer.contracts :as contracts]))

(def btc-instrument
  {:instrument-id "perp:BTC"
   :market-type :perp
   :coin "BTC"})

(def eth-instrument
  {:instrument-id "perp:ETH"
   :market-type :perp
   :coin "ETH"})

(def hype-instrument
  {:instrument-id "perp:HYPE"
   :market-type :perp
   :coin "HYPE"})

(defn- runnable-state
  []
  {:portfolio {:optimizer
               {:draft {:id "draft-pipeline"
                        :universe [btc-instrument]
                        :objective {:kind :minimum-variance}
                        :return-model {:kind :historical-mean}
                        :risk-model {:kind :diagonal-shrink}
                        :constraints {:long-only? true
                                      :max-asset-weight 1.0}}
                :history-data {:candle-history-by-coin
                               {"BTC" [{:time 1000 :close "100"}
                                       {:time 2000 :close "110"}]}
                               :funding-history-by-coin
                               {"BTC" [{:time-ms 1000
                                        :funding-rate-raw 0}]}
                               :loaded-at-ms 2100}
                :runtime {:as-of-ms 3000
                          :stale-after-ms 60000}}}
   :webdata2 {:clearinghouseState
              {:marginSummary {:accountValue "1000"}
               :assetPositions []}}})

(defn- selected-ready-current-outside-state
  []
  (-> (runnable-state)
      (assoc-in [:portfolio :optimizer :draft :universe]
                [btc-instrument eth-instrument])
      (assoc-in [:portfolio :optimizer :history-data :candle-history-by-coin]
                {"BTC" [{:time 1000 :close "100"}
                        {:time 2000 :close "110"}]
                 "ETH" [{:time 1000 :close "200"}
                        {:time 2000 :close "220"}]})
      (assoc-in [:portfolio :optimizer :history-data :funding-history-by-coin]
                {})
      (assoc-in [:webdata2 :clearinghouseState]
                {:marginSummary {:accountValue "1000"}
                 :assetPositions [{:position {:coin "HYPE"
                                              :szi "1"
                                              :positionValue "250"}}]})
      (assoc-in [:asset-selector :market-by-key]
                {"perp:HYPE" hype-instrument})))

(deftest begin-run-loads-current-history-before-ready-selected-worker-run-test
  (let [result (workflow/begin-run
                {:state (selected-ready-current-outside-state)
                 :run-id "pipeline-run-current-history"
                 :started-at-ms 1000})]
    (is (= [{:command/type :optimizer.workflow/load-history
             :run-id "pipeline-run-current-history"}]
           (:commands result)))
    (is (= :running
           (get-in result [:state :portfolio :optimizer :optimization-progress :status])))))

(deftest begin-run-plans-history-idle-wait-while-selection-prefetch-active-test
  (let [state (-> (runnable-state)
                  (assoc-in [:portfolio :optimizer :history-load-state]
                            {:status :loading
                             :request-signature {:source :selection-prefetch}})
                  (assoc-in [:portfolio :optimizer :history-prefetch]
                            {:queue []
                             :active-instrument-id "perp:BTC"
                             :by-instrument-id
                             {"perp:BTC" {:status :loading
                                          :started-at-ms 900
                                          :completed-at-ms nil
                                          :error nil
                                          :warnings []}}}))
        result (workflow/begin-run {:state state
                                    :run-id "pipeline-run-1"
                                    :started-at-ms 1000
                                    :history-idle-poll-ms 7
                                    :history-idle-timeout-ms 99})]
    (is (= [{:command/type :optimizer.workflow/wait-for-history-idle
             :run-id "pipeline-run-1"
             :poll-ms 7
             :timeout-ms 99}]
           (:commands result)))
    (is (= :running
           (get-in result [:state :portfolio :optimizer :optimization-progress :status])))
    (is (= "pipeline-run-1"
           (get-in result [:state :portfolio :optimizer :optimization-progress :run-id])))))

(deftest after-history-idle-plans-worker-run-when-request-is-ready-test
  (let [state (assoc-in (runnable-state)
                        [:portfolio :optimizer :optimization-progress]
                        (progress/begin-progress
                         {:run-id "pipeline-run-1"
                          :scenario-id "draft-pipeline"
                          :request {:scenario-id "draft-pipeline"
                                    :universe [btc-instrument]
                                    :requested-universe [btc-instrument]
                                    :return-model {:kind :historical-mean}
                                    :risk-model {:kind :diagonal-shrink}
                                    :objective {:kind :minimum-variance}}
                          :started-at-ms 1000}))
        result (workflow/after-history-idle {:state state
                                             :run-id "pipeline-run-1"})]
    (is (= :optimizer.workflow/request-worker-run
           (get-in result [:commands 0 :command/type])))
    (is (= "pipeline-run-1"
           (get-in result [:commands 0 :run-id])))
    (is (= ["perp:BTC"]
           (mapv :instrument-id (get-in result [:commands 0 :request :universe]))))
    (is (map? (get-in result [:commands 0 :request-signature])))
    (is (= :running
           (get-in result
                   [:state
                    :portfolio
                    :optimizer
                    :optimization-progress
                    :steps
                    1
                    :status])))))

(deftest a-run-goes-on-after-its-history-only-while-nothing-took-its-place-test
  (doseq [[label go-on] [["waited for" workflow/after-history-idle]
                         ["loaded" workflow/after-history-loaded]
                         ["holdings waited for" workflow/after-holdings-wait]]]
    (let [state (:state (workflow/begin-run {:state (runnable-state)
                                             :run-id "pipeline-run-2"
                                             :started-at-ms 1000}))
          fresh (scenario-workflow/reset-workspace-state state)]
      (is (= [[:optimizer.workflow/request-worker-run "pipeline-run-2"]]
             (mapv (juxt :command/type :run-id)
                   (:commands (go-on {:state state :run-id "pipeline-run-2"}))))
          label)
      (is (= {:state state :commands []}
             (go-on {:state state :run-id "pipeline-run-1"}))
          (str label ", after a newer run"))
      (is (= {:state fresh :commands []}
             (go-on {:state fresh :run-id "pipeline-run-2"}))
          (str label ", after a fresh start")))))

(def ^:private account-state
  "The runnable state with an account that has arrived in full."
  (arrived-holdings/with-arrived-holdings
   (assoc-in (runnable-state) [:wallet :address] "0x1111111111111111111111111111111111111111")))

(defn- begin
  [state]
  (workflow/begin-run {:state state :run-id "run-1" :started-at-ms 1000}))

(def ^:private begun
  (:state (begin account-state)))

(defn- next-steps
  [result]
  (mapv (juxt :command/type :run-id) (:commands result)))

(def ^:private waits [[:optimizer.workflow/wait-for-holdings "run-1"]])
(def ^:private calculates [[:optimizer.workflow/request-worker-run "run-1"]])

(def ^:private venue-perp
  {:instrument-id "perp:xyz:CRCL" :market-type :perp :coin "xyz:CRCL"})

(defn- with-venue-perp
  [state]
  (update-in state contracts/draft-universe-path conj venue-perp))

(deftest a-run-waits-until-the-shown-account-is-there-test
  (is (= calculates (next-steps (begin account-state))))
  (doseq [part arrived-holdings/awaited-parts]
    (testing part
      (is (= [[:optimizer.workflow/load-history "run-1"]]
             (next-steps (begin (-> account-state
                                    with-venue-perp
                                    (dissoc :wallet)
                                    (arrived-holdings/without-part part)))))
          "without an account there is nothing to wait for")
      (let [{:keys [state] :as result} (begin (arrived-holdings/without-part account-state part))]
        (is (= waits (next-steps result)))
        (is (= :running (get-in state contracts/optimization-progress-status-path)))
        (is (true? (workflow/holdings-awaited? state "run-1")))
        (is (false? (workflow/holdings-awaited? state "run-0"))
            "a run that was given up waits for nothing"))
      (doseq [after-history [workflow/after-history-idle workflow/after-history-loaded]]
        (is (= waits
               (next-steps (after-history {:state (arrived-holdings/without-part begun part)
                                           :run-id "run-1"})))
            "the account changed while the history was loading")))))

(deftest a-run-goes-on-without-holdings-that-do-not-change-its-orders-test
  (let [after-wait #(workflow/after-holdings-wait {:state % :run-id "run-1"})
        still-loading #"Holdings are still loading"]
    (is (= calculates (next-steps (after-wait begun))))
    (doseq [parts [[:venue] [:venue-list :venue]]
            :let [without-parts (reduce arrived-holdings/without-part begun parts)
                  result (after-wait without-parts)]]
      (testing parts
        (is (= calculates (next-steps result)))
        (is (= calculates (next-steps (begin (:state result))))
            "the next run does not wait for it again")
        (doseq [state [without-parts (:state result)]
                :let [with-its-asset (with-venue-perp state)]]
          (is (= waits (next-steps (begin with-its-asset)))
              "unless it can hold an asset of the draft")
          (is (thrown-with-msg? js/Error still-loading (after-wait with-its-asset))))))
    (doseq [part [:account-type :spot-balances :base-perps]]
      (testing part
        (is (thrown-with-msg? js/Error still-loading
                              (after-wait (arrived-holdings/without-part begun part))))))))

(deftest a-run-still-waits-for-a-history-prefetch-after-the-holdings-test
  (is (= [{:command/type :optimizer.workflow/wait-for-history-idle
           :run-id "run-1"
           :poll-ms 7
           :timeout-ms 99}]
         (:commands (workflow/after-holdings-wait
                     {:state (-> begun
                                 (assoc-in contracts/history-load-state-status-path :loading)
                                 (assoc-in contracts/history-prefetch-active-instrument-id-path
                                           "perp:BTC"))
                      :run-id "run-1"
                      :history-idle-poll-ms 7
                      :history-idle-timeout-ms 99})))))
