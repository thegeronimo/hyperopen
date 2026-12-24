(ns hyperopen.portfolio.optimizer.execution-sent-once-test
  "The orders of a recommendation reach the exchange once, whatever the trader does with
  the Execution tab afterwards."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.portfolio.optimizer.actions.execution :as execution-actions]
            [hyperopen.portfolio.optimizer.application.execution-holdings :as execution-holdings]
            [hyperopen.portfolio.optimizer.application.execution-refusal :as execution-refusal]
            [hyperopen.portfolio.optimizer.application.scenario-state :as scenario-state]
            [hyperopen.portfolio.optimizer.application.scenario-workflow :as scenario-workflow]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.stand-in-trader :as trader]
            [hyperopen.test-support.async :as async-support]))

(def ^:private both
  {"perp:BTC" 0.2 "perp:ETH" 0.3})

(def ^:private both-orders
  [["BTC" true "2"] ["ETH" true "3"]])

(defn- trader-with-recommendation
  ([]
   (trader-with-recommendation {}))
  ([answers]
   (doto (trader/new-trader (trader/new-exchange answers))
     (trader/optimizer-finishes! 5000 both))))

(defn- finally!
  [promise done]
  (-> promise
      (.catch (async-support/unexpected-error (fn [])))
      (.then done)))

(deftest a-finished-run-is-shown-again-instead-of-planned-again-test
  (async done
    (-> (reduce
         (fn [chain [answers status]]
           (.then chain
                  (fn []
                    (let [me (trader-with-recommendation answers)]
                      (-> (trader/sends-all! me)
                          (.then (fn []
                                   (is (= both-orders (trader/orders (:exchange me))))
                                   (is (= status (trader/run-status me)))
                                   (trader/sends-all! me)))
                          (.then (fn []
                                   (testing "before the app has read the account again"
                                     (is (= both-orders (trader/orders (:exchange me))))
                                     (is (= status (trader/run-status me)))
                                     (is (= :staged (:phase (trader/modal me)))))
                                   (trader/account-data-arrives! me)
                                   (trader/sends-all! me)))
                          (.then (fn []
                                   (testing "after that"
                                     (is (= both-orders (trader/orders (:exchange me))))
                                     (is (= status (trader/run-status me)))))))))))
         (js/Promise.resolve nil)
         [[{} :executed]
          [{"BTC" :rest "ETH" :rest} :resting]
          [{"BTC" :rest} :resting]
          [{"BTC" :lose-answer "ETH" :lose-answer} :failed]
          [{"ETH" :lose-answer} :partially-executed]])
        (finally! done))))

(deftest confirming-again-sends-nothing-test
  (async done
    (let [me (trader-with-recommendation)
          sent #(trader/orders (:exchange me))]
      (trader/opens-tab! me)
      (trader/confirms! me)
      (is (= [] (sent)) "the plan has to be armed first")
      (trader/arms! me)
      (let [run (trader/confirms! me)]
        (testing "while the orders are on their way"
          (trader/confirms! me)
          (trader/opens-tab! me)
          (is (= :submitting (trader/run-status me)))
          (is (true? (:submitting? (trader/modal me))) "the run stays on screen")
          (trader/arms! me)
          (trader/confirms! me))
        (-> run
            (.then (fn []
                     (is (= both-orders (sent)))
                     (testing "on the finished run"
                       (trader/confirms! me)
                       (trader/arms! me)
                       (trader/confirms! me))))
            (.then (fn []
                     (is (= both-orders (sent)))))
            (finally! done))))))

(deftest confirming-again-while-the-orders-rest-on-the-book-sends-nothing-test
  (async done
    (let [me (trader-with-recommendation {"BTC" :rest "ETH" :rest})]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (is (= :armed (:phase (trader/modal me))))
                   (trader/confirms! me)))
          (.then (fn []
                   (is (= both-orders (trader/orders (:exchange me))))
                   (is (= [] (trader/requests (:exchange me) "cancel")))))
          (finally! done)))))

(deftest a-visit-to-another-account-does-not-bring-the-orders-back-test
  (async done
    (let [me (trader-with-recommendation {"ETH" :reject})
          sent #(trader/orders (:exchange me))]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (is (= both-orders (sent)))
                   (trader/shows-account! me trader/other-account)
                   (trader/sends-all! me)))
          (.then (fn []
                   (is (= both-orders (sent)) "nothing is sent for the other account")
                   (trader/shows-account! me trader/account)
                   (trader/sends-all! me)))
          (.then (fn []
                   (is (= both-orders (sent)))
                   (is (= {"BTC" [:submitted nil] "ETH" [:failed nil]}
                          (trader/row-statuses me))
                       "the halted run is back")
                   (trader/answers! (:exchange me) {})
                   (trader/does! me execution-actions/resume-portfolio-optimizer-execution)))
          (.then (fn []
                   (is (= (conj both-orders ["ETH" true "3"]) (sent))
                       "and goes on with what is missing")
                   (is (= {"BTC" [:skipped :already-filled] "ETH" [:submitted nil]}
                          (trader/row-statuses me)))))
          (finally! done)))))

(deftest a-reload-does-not-bring-the-orders-back-test
  (async done
    (let [me (trader-with-recommendation {"BTC" :rest})
          sent #(trader/orders (:exchange me))]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (trader/reloads! me)
                   (trader/sends-all! me)))
          (.then (fn []
                   (is (= both-orders (sent)))
                   (is (= execution-holdings/positions-changed-message
                          (:error (trader/modal me))))
                   (is (= :staged (:phase (trader/modal me))))
                   (testing "and after a new calculation the order on the book is replaced"
                     (trader/optimizer-finishes! me 6000 both))
                   (trader/answers! (:exchange me) {})
                   (trader/sends-all! me)))
          (.then (fn []
                   (is (= (conj both-orders ["BTC" true "2"]) (sent)))
                   (is (= [[101]] (trader/requests (:exchange me) "cancel")))
                   (is (= {"BTC" 2 "ETH" 3}
                          (get-in @(:exchange me) [:positions trader/account])))))
          (finally! done)))))

(deftest a-saved-recommendation-is-still-known-as-sent-test
  (async done
    (let [me (trader-with-recommendation {"BTC" :rest})
          store (:store me)
          saved (fn []
                  (:scenario-record
                   (scenario-workflow/continue-save-after-index
                    {:state @store
                     :address trader/account
                     :scenario-id "scn_1"
                     :scenario-name "Mine"
                     :started-at-ms 9000
                     :loaded-index nil})))]
      (is (= [] (:execution-ledger (saved) [])) "nothing has been sent yet")
      (-> (trader/sends-all! me)
          (.then (fn []
                   (let [record (saved)]
                     (is (= 5000 (get-in record [:saved-run :computed-at-ms])))
                     (trader/reloads! me)
                     (swap! store scenario-state/apply-scenario-load-success
                            "scn_1" record 9100 9200)
                     (trader/sends-all! me))))
          (.then (fn []
                   (is (= both-orders (trader/orders (:exchange me))))
                   (is (= :resting (trader/run-status me)) "its run is shown")))
          (finally! done)))))

(deftest a-recommendation-that-was-replaced-is-not-sent-test
  (async done
    (let [me (trader-with-recommendation)
          sent #(trader/orders (:exchange me))]
      (trader/opens-tab! me)
      (trader/arms! me)
      (trader/optimizer-finishes! me 6000 {"perp:BTC" 0.1})
      (trader/confirms! me)
      (is (= [] (sent)))
      (is (= execution-refusal/replaced-plan-message (:error (trader/modal me))))
      (testing "nor changed"
        (let [plan (:plan (trader/modal me))]
          (trader/does! me execution-actions/set-portfolio-optimizer-execution-exit
                        ["perp:SOL"] true)
          (is (= plan (:plan (trader/modal me))))
          (is (= execution-refusal/replaced-plan-message (:error (trader/modal me))))))
      (-> (trader/sends-all! me)
          (.then (fn []
                   (is (= [["BTC" true "1"]] (sent)) "opening the tab again plans the new one")))
          (finally! done)))))

(deftest a-run-that-breaks-off-ends-and-says-what-is-uncertain-test
  (async done
    (let [me (trader-with-recommendation)
          store (:store me)
          sending? (fn [state coin]
                     (some #(and (= coin (:coin %)) (= :working (:status %)))
                           (get-in state (conj contracts/execution-run-attempt-path :rows))))]
      (add-watch store ::breaks
                 (fn [_ _ _ state]
                   (when (sending? state "BTC")
                     (remove-watch store ::breaks)
                     (throw (js/Error. "The page broke.")))))
      (-> (trader/sends-all! me)
          (.then (fn []
                   (is (= [] (trader/orders (:exchange me))))
                   (is (= :failed (trader/run-status me)) "it does not stay under way")
                   (is (= [["BTC" :unknown "The run broke off while this order was sent. It may have been placed."]
                           ["ETH" :not-sent "The run broke off before this order was sent."]]
                          (map (juxt :coin :submit-outcome (comp :message :error))
                               (:rows (last (get-in @store contracts/execution-history-path))))))
                   (trader/does! me execution-actions/resume-portfolio-optimizer-execution)))
          (.then (fn []
                   (is (= [["ETH" true "3"]] (trader/orders (:exchange me))))))
          (finally! done)))))

(deftest a-refused-recommendation-can-be-sent-again-test
  (async done
    (-> (reduce
         (fn [chain answer]
           (.then chain
                  (fn []
                    (let [me (trader-with-recommendation {"BTC" answer "ETH" answer})]
                      (-> (trader/sends-all! me)
                          (.then (fn []
                                   (is (= {} (get-in @(:exchange me) [:positions])))
                                   (is (= :failed (trader/run-status me)))
                                   (is (= [] @(:read-again me)))
                                   (is (= "0 filled · 2 failed — review and resume from the Execution tab."
                                          (:detail (trader/toast me))))
                                   (trader/answers! (:exchange me) {})
                                   (trader/sends-all! me)))
                          (.then (fn []
                                   (is (= {"BTC" 2 "ETH" 3}
                                          (get-in @(:exchange me)
                                                  [:positions trader/account]))))))))))
         (js/Promise.resolve nil)
         [:reject :refuse :not-sent])
        (finally! done))))

(deftest an-order-that-was-not-confirmed-is-called-that-test
  (async done
    (let [me (trader-with-recommendation {"BTC" :lose-answer "ETH" :reject})]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (is (= "0 filled · 1 failed · 1 not confirmed — check your positions and open orders, then review from the Execution tab."
                          (:detail (trader/toast me))))
                   (is (= [:actions/load-user-data :actions/refresh-order-history :open-orders]
                          @(:read-again me)))))
          (finally! done)))))

(deftest a-new-recommendation-can-be-sent-test
  (async done
    (let [me (trader-with-recommendation)]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (trader/account-data-arrives! me)
                   (trader/optimizer-finishes! me 6000 {"perp:BTC" 0.1 "perp:ETH" 0.4})
                   (trader/sends-all! me)))
          (.then (fn []
                   (is (= (into both-orders [["BTC" false "1"] ["ETH" true "1"]])
                          (trader/orders (:exchange me))))))
          (finally! done)))))

(deftest a-recommendation-from-old-positions-is-not-sent-test
  (async done
    (let [me (trader-with-recommendation)
          sent #(trader/orders (:exchange me))]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (testing "calculated before the app knew of the fills"
                     (trader/optimizer-finishes! me 6000 both)
                     (trader/sends-all! me))))
          (.then (fn []
                   (is (= both-orders (sent)))
                   (is (= "Your positions changed since these orders were worked out. No orders were sent. Run the optimizer again."
                          (:error (trader/modal me))))
                   (is (= {"BTC" [:failed nil] "ETH" [:failed nil]}
                          (trader/row-statuses me)))
                   (trader/account-data-arrives! me)
                   (trader/sends-all! me)))
          (.then (fn []
                   (is (= both-orders (sent)))
                   (is (= execution-holdings/positions-changed-message
                          (:error (trader/modal me)))
                       "it can't even be armed once they are known")))
          (finally! done)))))

(deftest orders-wait-until-the-positions-could-be-checked-test
  (async done
    (let [me (trader-with-recommendation)
          exchange (:exchange me)
          answers (fn [answer] (swap! exchange assoc :holdings-answer answer))
          unknown "Your positions could not be checked. No orders were sent. Try again in a moment."]
      (-> (reduce
           (fn [chain answer]
             (.then chain
                    (fn []
                      (answers answer)
                      (-> (trader/sends-all! me)
                          (.then (fn []
                                   (is (= [] (trader/orders exchange)))
                                   (is (= unknown (:error (trader/modal me))))
                                   (is (= {"BTC" [:failed nil] "ETH" [:failed nil]}
                                          (trader/row-statuses me)))))))))
           (js/Promise.resolve nil)
           [#(js/Promise.reject (js/Error. "429"))
            #(js/Promise.resolve nil)
            #(js/Promise.resolve {:states-by-venue {"" {}}})
            #(throw (js/Error. "broken"))])
          (.then (fn []
                   (answers nil)
                   (trader/does! me execution-actions/resume-portfolio-optimizer-execution)))
          (.then (fn []
                   (is (= both-orders (trader/orders exchange)) "Resume tries again")
                   (is (= [{:venues #{""} :spot? false}] (distinct @(:asked me))))))
          (finally! done)))))

(deftest a-discarded-run-can-be-planned-again-as-long-as-nothing-traded-test
  (async done
    (let [me (trader-with-recommendation)
          sent #(trader/orders (:exchange me))
          discard! #(trader/does! me execution-actions/discard-portfolio-optimizer-execution)]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (trader/account-data-arrives! me)
                   (discard!)
                   (trader/sends-all! me)))
          (.then (fn []
                   (is (= both-orders (sent)) "the positions are there already")
                   (discard!)
                   (trader/trade! (:exchange me) trader/account "BTC" -2)
                   (trader/trade! (:exchange me) trader/account "ETH" -3)
                   (trader/account-data-arrives! me)
                   (trader/sends-all! me)))
          (.then (fn []
                   (is (= (into both-orders both-orders) (sent))
                       "after they were closed by hand")))
          (finally! done)))))
