(ns hyperopen.portfolio.optimizer.execution-run-after-run-stories-test
  "One run at a time sends orders for an account, and nothing that a run leaves unfinished
  stands in the way of the next one."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.portfolio.optimizer.actions.execution :as execution-actions]
            [hyperopen.portfolio.optimizer.application.execution-holdings :as execution-holdings]
            [hyperopen.portfolio.optimizer.application.scenario-records :as scenario-records]
            [hyperopen.portfolio.optimizer.application.scenario-state :as scenario-state]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.stand-in-trader :as trader]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.execution-records :as execution-records]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.web-locks :as web-locks]))

(def ^:private both
  {"perp:BTC" 0.2 "perp:ETH" 0.3})

(def ^:private both-orders
  [["BTC" true "2"] ["ETH" true "3"]])

(defn- trader-with-recommendation
  [exchange]
  (doto (trader/new-trader exchange)
    (trader/optimizer-finishes! 5000 both)))

(defn- resumes!
  [me]
  (trader/does! me execution-actions/resume-portfolio-optimizer-execution))

(defn- reverts!
  [me]
  (trader/does! me execution-actions/revert-portfolio-optimizer-execution-filled))

(defn- updates!
  [me]
  (trader/does! me execution-actions/amend-portfolio-optimizer-execution-order "perp:BTC"))

(defn- error
  [me]
  (:error (trader/modal me)))

(defn- finally!
  [promise done]
  (-> promise
      (.catch (async-support/unexpected-error (fn [])))
      (.then done)))

(defn- one-after-the-other
  [f xs]
  (reduce (fn [chain x] (.then chain #(f x)))
          (js/Promise.resolve nil)
          xs))

(deftest the-next-run-does-not-wait-until-the-last-one-is-saved-test
  (async done
    (let [me (trader-with-recommendation (trader/new-exchange {"ETH" :reject}))
          exchange (:exchange me)
          goes-on (atom nil)
          stops (js/Promise. (fn [resolve] (reset! goes-on resolve)))
          scenario {:id "draft-1" :config {:id "draft-1"}}]
      (swap! (:database me) assoc
             :reads (fn [kind _id]
                      (.then stops #(get-in @(:database me) [kind "draft-1"])))
             :scenarios {"draft-1" scenario})
      (-> (trader/sends-all! me)
          (.then (fn []
                   (is (false? (:submitting? (trader/modal me))))
                   (trader/answers! exchange {})
                   (resumes! me)))
          (.then (fn []
                   (is (= (conj both-orders ["ETH" true "3"]) (trader/orders exchange)))
                   (is (false? (:submitting? (trader/modal me))))
                   (trader/account-data-arrives! me)
                   (trader/optimizer-finishes! me 6000 {"perp:SOL" 0.4 "perp:BTC" 0.2})
                   (trader/sends-all! me)))
          (.then (fn []
                   (is (= ["SOL" true "4"] (last (trader/orders exchange))))
                   (is (= scenario (get-in @(:database me) [:scenarios "draft-1"])))
                   (@goes-on nil)
                   (execution-records/saved! (:store me))))
          (.then (fn []
                   (is (= [["ETH" :failed] ["ETH" :submitted] ["SOL" :submitted]]
                          (map (fn [{:keys [rows]}]
                                 ((juxt :coin :status) (last (remove #(= :skipped (:status %)) rows))))
                               (get-in @(:database me)
                                       [:scenarios "draft-1" :execution-ledger])))
                       "none of them is missing, and each was added to the ones before")))
          (finally! done)))))

(deftest a-press-on-a-locked-wallet-is-carried-out-once-after-unlocking-test
  (async done
    (-> (one-after-the-other
         (fn [[story press! orders-before orders-after]]
           (let [me (trader-with-recommendation (trader/new-exchange {"BTC" :rest "ETH" :reject}))
                 exchange (:exchange me)
                 sent #(trader/orders exchange)]
             (-> (trader/sends-all! me)
                 (.then (fn []
                          (when (= [] orders-before)
                            (swap! exchange assoc :requests [] :book {})
                            (trader/reloads! me)
                            (trader/opens-tab! me)
                            (trader/arms! me))
                          (trader/account-data-arrives! me)
                          (trader/answers! exchange {})
                          (trader/locks-trading! me)
                          (press! me)))
                 (.then (fn []
                          (testing story
                            (is (= orders-before (sent)) "nothing is sent, and nothing is used up")
                            (is (not (:submitting? (trader/modal me)))))
                          (press! me)))
                 (.then (fn []
                          (testing story
                            (is (= orders-before (sent)))
                            (is (re-find #"^Awaiting passkey" (error me))))
                          (trader/unlocks! me)))
                 (.then (fn []
                          (testing story
                            (is (= orders-after (sent)))
                            (is (nil? (error me)))))))))
         [["Confirm" trader/confirms! [] both-orders]
          ["Resume" resumes! both-orders (conj both-orders ["ETH" true "3"])]
          ["Update" updates! both-orders (conj both-orders ["BTC" true "2"])]])
        (finally! done))))

(deftest undoing-fills-waits-for-the-passkey-too-test
  (async done
    (let [me (trader-with-recommendation (trader/new-exchange {"ETH" :reject}))
          exchange (:exchange me)]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (trader/account-data-arrives! me)
                   (trader/locks-trading! me)
                   (reverts! me)))
          (.then (fn []
                   (is (= both-orders (trader/orders exchange)))
                   (trader/unlocks! me)))
          (.then (fn []
                   (is (= (conj both-orders ["BTC" false "2"]) (trader/orders exchange)))))
          (finally! done)))))

(deftest two-tabs-do-not-send-for-one-account-at-the-same-time-test
  (async done
    (let [exchange (trader/new-exchange)
          here (trader-with-recommendation exchange)
          there (trader-with-recommendation exchange)
          run-here (trader/sends-all! here)
          run-there (trader/sends-all! there)]
      (-> (js/Promise.all #js [run-here run-there])
          (.then (fn []
                   (is (= both-orders (trader/orders exchange)))
                   (is (= :executed (trader/run-status here)))
                   (is (= "Another tab is sending orders for this account, so none were sent from here. Try again when it is done."
                          (error there)))
                   (is (= {"BTC" [:failed nil] "ETH" [:failed nil]} (trader/row-statuses there)))
                   (resumes! there)))
          (.then (fn []
                   (is (= both-orders (trader/orders exchange)))
                   (is (= (execution-holdings/held-back-message :changed false) (error there))
                       "after that the positions tell")))
          (finally! done)))))

(deftest a-browser-that-refuses-locks-sends-the-orders-once-test
  (async done
    (let [me (trader-with-recommendation (trader/new-exchange))
          exchange (:exchange me)
          restore! (web-locks/stand-in!
                    {:request #(js/Promise.reject (js/Error. "Access to the Locks API is denied."))})]
      (-> (js/Promise.all #js [(trader/sends-all! me)
                               (trader/confirms! me)])
          (.then (fn []
                   (is (= both-orders (trader/orders exchange)))
                   (is (= :executed (trader/run-status me)))))
          (.catch (async-support/unexpected-error (fn [])))
          (.then (fn []
                   (restore!)
                   (done)))))))

(deftest one-account-does-not-wait-for-another-test
  (async done
    (let [exchange (trader/new-exchange)
          here (trader-with-recommendation exchange)
          there (doto (trader/new-trader exchange)
                  (trader/shows-account! trader/other-account)
                  (trader/optimizer-finishes! 5000 both))]
      (-> (js/Promise.all #js [(trader/sends-all! here) (trader/sends-all! there)])
          (.then (fn []
                   (is (= {trader/account 2 trader/other-account 2}
                          (frequencies (map :address (:requests @exchange)))))))
          (finally! done)))))

(deftest a-copy-of-a-scenario-does-not-send-its-orders-again-test
  (async done
    (-> (one-after-the-other
         (fn [[answers in-the-end]]
           (let [exchange (trader/new-exchange answers)
                 me (trader-with-recommendation exchange)
                 store (:store me)
                 copy (scenario-records/duplicate-scenario-record
                       {:source-record (scenario-records/build-saved-scenario-record
                                        {:address trader/account
                                         :scenario-id "scn_1"
                                         :draft (get-in @store contracts/draft-path)
                                         :last-successful-run
                                         (get-in @store contracts/last-successful-run-path)
                                         :saved-at-ms 9000})
                        :scenario-id "scn_2"
                        :duplicated-at-ms 9050})]
             (-> (trader/sends-all! me)
                 (.then (fn []
                          (trader/reloads! me)
                          (swap! store scenario-state/apply-scenario-load-success
                                 "scn_2" copy 9100 9200)
                          (trader/sends-all! me)))
                 (.then (fn []
                          (is (= in-the-end
                                 [(get-in @exchange [:positions trader/account] {})
                                  (sort (map (juxt :coin :sz)
                                             (vals (get-in @exchange [:book trader/account]))))])
                              (pr-str answers)))))))
         [[{} [{"BTC" 2 "ETH" 3} []]]
          [{"BTC" :rest "ETH" :rest} [{} [["BTC" "2"] ["ETH" "3"]]]]
          [{"BTC" :rest} [{"ETH" 3} [["BTC" "2"]]]]])
        (finally! done))))
