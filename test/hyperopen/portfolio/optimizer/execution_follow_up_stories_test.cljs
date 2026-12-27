(ns hyperopen.portfolio.optimizer.execution-follow-up-stories-test
  "What can be done with a run that is over sends only what the run left undone."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.portfolio.optimizer.actions.execution :as execution-actions]
            [hyperopen.portfolio.optimizer.actions.execution-staging :as staging]
            [hyperopen.portfolio.optimizer.application.execution-recovery :as recovery]
            [hyperopen.portfolio.optimizer.application.view-model.execution :as view-model]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.infrastructure.working-order-refresh :as working-order-refresh]
            [hyperopen.portfolio.optimizer.stand-in-trader :as trader]
            [hyperopen.test-support.async :as async-support]))

(def ^:private all-three
  {"perp:BTC" 0.2 "perp:ETH" 0.3 "perp:SOL" 0.4})

(def ^:private all-orders
  [["BTC" true "2"] ["ETH" true "3"] ["SOL" true "4"]])

(defn- trader-with-recommendation
  [answers]
  (doto (trader/new-trader (trader/new-exchange answers))
    (trader/optimizer-finishes! 5000 all-three)))

(defn- resumes!
  [me]
  (trader/does! me execution-actions/resume-portfolio-optimizer-execution))

(defn- reverts!
  [me]
  (trader/does! me execution-actions/revert-portfolio-optimizer-execution-filled))

(defn- halves!
  [me]
  (trader/does! me execution-actions/restage-portfolio-optimizer-execution-smaller))

(defn- updates!
  [me row-id]
  (trader/does! me execution-actions/amend-portfolio-optimizer-execution-order row-id))

(defn- arrived
  "Everything the exchange received from now on, by `requests`."
  [{:keys [exchange]}]
  (let [before (count (:requests @exchange))]
    #(trader/requests (atom (update @exchange :requests subvec before)) %)))

(defn- finally!
  [promise done]
  (-> promise
      (.catch (async-support/unexpected-error (fn [])))
      (.then done)))

(deftest re-staging-takes-only-what-every-attempt-left-unsent-test
  (async done
    (let [me (trader-with-recommendation {"ETH" :reject "SOL" :reject})]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (is (= all-orders (trader/orders (:exchange me))))
                   (trader/answers! (:exchange me) {"SOL" :reject})
                   (resumes! me)))
          (.then (fn []
                   (is (= {"BTC" [:skipped :already-filled]
                           "ETH" [:submitted nil]
                           "SOL" [:failed nil]}
                          (trader/row-statuses me)))
                   (trader/answers! (:exchange me) {})
                   (let [since (arrived me)]
                     (halves! me)
                     (testing "pressing twice does not halve twice"
                       (halves! me))
                     (testing "fresh prices do not bring the whole plan back"
                       (trader/does! me execution-actions/restage-portfolio-optimizer-execution-plan))
                     (trader/arms! me)
                     (.then (trader/confirms! me)
                            (fn []
                              (is (= [["SOL" true "2"]] (since "order"))))))))
          (.then (fn []
                   (is (= {"BTC" 2 "ETH" 3 "SOL" 2}
                          (get-in @(:exchange me) [:positions trader/account])))))
          (finally! done)))))

(deftest an-order-that-may-have-been-placed-is-not-sent-by-any-follow-up-test
  (async done
    (let [me (trader-with-recommendation {"BTC" :lose-answer "SOL" :reject})]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (is (= {"BTC" [:failed nil] "ETH" [:submitted nil] "SOL" [:failed nil]}
                          (trader/row-statuses me)))
                   (let [since (arrived me)]
                     (halves! me)
                     (trader/arms! me)
                     (.then (trader/confirms! me)
                            (fn []
                              (is (= [["SOL" true "2"]] (since "order"))))))))
          (finally! done)))))

(deftest a-follow-up-leaves-the-orders-of-its-run-on-the-book-test
  (async done
    (-> (reduce
         (fn [chain [follow-up expected]]
           (.then chain
                  (fn []
                    (let [me (trader-with-recommendation {"BTC" :rest "ETH" :reject})
                          since (atom nil)]
                      (-> (trader/sends-all! me)
                          (.then (fn []
                                   (trader/account-data-arrives! me)
                                   (trader/answers! (:exchange me) {})
                                   (reset! since (arrived me))
                                   (follow-up me)))
                          (.then (fn []
                                   (is (= expected (@since "order")))
                                   (is (= [] (@since "cancel")))
                                   (trader/account-data-arrives! me)
                                   (trader/optimizer-finishes! me 6000 all-three)
                                   (trader/sends-all! me)))
                          (.then (fn []
                                   (is (= [[101]] (@since "cancel"))
                                       "a new recommendation replaces it"))))))))
         (js/Promise.resolve nil)
         [[resumes! [["ETH" true "3"]]]
          [(fn [me]
             (halves! me)
             (trader/arms! me)
             (trader/confirms! me))
           [["ETH" true "1.5"]]]
          [(fn [me]
             (trader/answers! (:exchange me) {"ETH" :reject})
             (-> (resumes! me)
                 (.then (fn []
                          (trader/answers! (:exchange me) {})
                          (resumes! me)))))
           [["ETH" true "3"] ["ETH" true "3"]]]
          [(fn [me]
             (trader/answers! (:exchange me) {"ETH" :reject})
             (halves! me)
             (trader/arms! me)
             (-> (trader/confirms! me)
                 (.then (fn []
                          (trader/answers! (:exchange me) {})
                          (resumes! me)))))
           [["ETH" true "1.5"] ["ETH" true "1.5"]]]])
        (finally! done))))

(deftest a-run-goes-on-after-the-inputs-were-edited-test
  (async done
    (let [me (trader-with-recommendation {"ETH" :reject})
          since (atom nil)]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (trader/account-data-arrives! me)
                   (trader/answers! (:exchange me) {})
                   (reset! since (arrived me))
                   (swap! (:store me) assoc-in
                          (conj contracts/draft-path :metadata :dirty?) true)
                   (is (true? (staging/stale-recommendation? @(:store me))))
                   (trader/opens-tab! me)
                   (resumes! me)))
          (.then (fn []
                   (is (= [["ETH" true "3"]] (@since "order")))))
          (finally! done)))))

(deftest resuming-cancels-the-orders-that-could-not-be-cancelled-before-test
  (async done
    (-> (reduce
         (fn [chain [answer message]]
           (.then chain
                  (fn []
                    (let [me (trader-with-recommendation {"BTC" :rest "ETH" :rest "SOL" :rest})
                          exchange (:exchange me)
                          since (atom nil)]
                      (-> (trader/sends-all! me)
                          (.then (fn []
                                   (trader/account-data-arrives! me)
                                   (trader/optimizer-finishes! me 6000 {"perp:BTC" 0.1})
                                   (trader/answers! exchange {:cancel answer})
                                   (reset! since (arrived me))
                                   (trader/sends-all! me)))
                          (.then (fn []
                                   (is (= [[101 102 103]] (@since "cancel")))
                                   (is (= [] (@since "order"))
                                       "nothing new while the old orders may fill")
                                   (is (= message (:error (trader/modal me))))
                                   (trader/answers! exchange {})
                                   (resumes! me)))
                          (.then (fn []
                                   (is (= [[101 102 103] [101 102 103]] (@since "cancel")))
                                   (is (= [["BTC" true "1"]] (@since "order")))
                                   (is (= {} (get-in @exchange [:book trader/account]))))))))))
         (js/Promise.resolve nil)
         [[:refuse "Couldn't cancel 3 resting orders — no new orders were sent (Too many requests.). Cancel them from the trade ticket, then resume."]
          [:reject "Couldn't cancel 3 resting orders — no new orders were sent (Cannot cancel now.). Cancel them from the trade ticket, then resume."]])
        (finally! done))))

(deftest an-order-that-left-the-book-meanwhile-holds-nothing-back-test
  (async done
    (let [me (trader-with-recommendation {"BTC" :rest "ETH" :rest "SOL" :rest})
          exchange (:exchange me)
          since (atom nil)]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (trader/account-data-arrives! me)
                   (trader/optimizer-finishes! me 6000 {"perp:BTC" 0.1})
                   (trader/answers! exchange {})
                   (reset! since (arrived me))
                   (swap! exchange update-in [:book trader/account] dissoc 101)
                   (trader/sends-all! me)))
          (.then (fn []
                   (is (= [[101 102 103]] (@since "cancel")))
                   (is (= [["BTC" true "1"]] (@since "order")))
                   (is (= {} (get-in @exchange [:book trader/account])))))
          (finally! done)))))

(deftest a-run-is-reverted-once-test
  (async done
    (let [me (trader-with-recommendation {"SOL" :reject})
          since (atom nil)
          position #(get-in @(:exchange me) [:positions trader/account])]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (trader/account-data-arrives! me)
                   (trader/answers! (:exchange me) {"ETH" :reject})
                   (reset! since (arrived me))
                   (let [reverting (reverts! me)]
                     (reverts! me)
                     reverting)))
          (.then (fn []
                   (is (= [["BTC" false "2"] ["ETH" false "3"]] (@since "order")))
                   (is (= {"BTC" 0 "ETH" 3} (position)))
                   (reverts! me)))
          (.then (fn []
                   (is (= 2 (count (@since "order"))) "undoing the revert is not a revert")
                   (is (= "These orders were already reverted." (:error (trader/modal me))))
                   (trader/answers! (:exchange me) {})
                   (trader/account-data-arrives! me)
                   (trader/opens-tab! me)
                   (resumes! me)))
          (.then (fn []
                   (is (= [["BTC" false "2"] ["ETH" false "3"] ["ETH" false "3"]]
                          (@since "order"))
                       "Resume goes on with the revert, not with the run before it")
                   (is (= {"BTC" 0 "ETH" 0} (position)))
                   (is (= :revert (:kind (last (get-in @(:store me)
                                                       contracts/execution-history-path)))))
                   (reverts! me)
                   (halves! me)
                   (trader/arms! me)
                   (trader/confirms! me)))
          (.then (fn []
                   (is (= 3 (count (@since "order"))))))
          (finally! done)))))

(deftest a-revert-leaves-the-orders-on-the-book-alone-test
  (async done
    (let [me (trader-with-recommendation {"SOL" :rest})
          since (atom nil)]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (trader/account-data-arrives! me)
                   (trader/answers! (:exchange me) {"ETH" :reject})
                   (reset! since (arrived me))
                   (reverts! me)))
          (.then (fn []
                   (trader/answers! (:exchange me) {})
                   (trader/account-data-arrives! me)
                   (resumes! me)))
          (.then (fn []
                   (is (= [["BTC" false "2"] ["ETH" false "3"] ["ETH" false "3"]]
                          (@since "order")))
                   (is (= [] (@since "cancel")))
                   (is (= ["SOL"]
                          (map :coin (vals (get-in @(:exchange me) [:book trader/account])))))))
          (finally! done)))))

(deftest a-run-is-not-reverted-after-its-position-was-closed-test
  (async done
    (let [me (trader-with-recommendation {})
          since (atom nil)]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (trader/account-data-arrives! me)
                   (reset! since (arrived me))
                   (trader/trade! (:exchange me) trader/account "BTC" -2)
                   (reverts! me)))
          (.then (fn []
                   (is (= [] (@since "order")))
                   (is (= "Your positions changed since these orders were worked out. No orders were sent. Run the optimizer again."
                          (:error (trader/modal me))))))
          (finally! done)))))

(deftest an-order-is-replaced-only-while-it-is-on-the-book-test
  (async done
    (let [me (trader-with-recommendation {"BTC" :rest "ETH" :rest "SOL" :rest})
          exchange (:exchange me)
          since (atom nil)
          position #(get-in @exchange [:positions trader/account])]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (trader/account-data-arrives! me)
                   (trader/answers! exchange {})
                   (reset! since (arrived me))
                   (trader/fills! exchange trader/account 101 2)
                   (updates! me "perp:BTC")))
          (.then (fn []
                   (testing "filled before the app knew"
                     (is (= [[101]] (@since "cancel")))
                     (is (= [] (@since "order")))
                     (is (= "This order is no longer on the book. It filled or was cancelled, so no new one was sent."
                            (:error (trader/modal me))))
                     (is (= [:resting nil] (get (trader/row-statuses me) "BTC"))
                         "what became of it shows once the account is read again"))
                   (trader/fills! exchange trader/account 102 1)
                   (updates! me "perp:ETH")))
          (.then (fn []
                   (testing "a part filled before the app knew"
                     (is (= [[101] [102]] (@since "cancel")))
                     (is (= [] (@since "order")))
                     (is (= "Your positions changed since these orders were worked out. The earlier orders were cancelled and no new ones were sent. Run the optimizer again."
                            (:error (trader/modal me)))))
                   (trader/fills! exchange trader/account 103 1)
                   (trader/account-data-arrives! me)
                   (updates! me "perp:SOL")))
          (.then (fn []
                   (testing "a part filled and the app knows"
                     (is (= [["SOL" true "3"]] (@since "order"))))
                   (is (= {"BTC" 2 "ETH" 1 "SOL" 4} (position)))))
          (finally! done)))))

(deftest a-running-twap-is-asked-about-after-a-reload-test
  (async done
    (let [me (trader-with-recommendation {})
          twap-default [:effects/save
                        (conj contracts/execution-modal-path :default-order-type)
                        :twap]
          since (atom nil)
          model #(view-model/execution-tab-model @(:store me))]
      (trader/opens-tab! me)
      (trader/does! me (constantly [twap-default]))
      (trader/arms! me)
      (-> (trader/confirms! me)
          (.then (fn []
                   (is (= all-orders (trader/requests (:exchange me) "twapOrder")))
                   (testing "in the same session it is cancelled without a question"
                     (trader/account-data-arrives! me)
                     (trader/optimizer-finishes! me 6000 {"perp:BTC" 0.1})
                     (trader/opens-tab! me)
                     (is (= [3 []] ((juxt :carryover-count :overlap-orders) (model)))))
                   (trader/reloads! me)
                   (trader/opens-tab! me)
                   (is (= 0 (:carryover-count (model))))
                   (is (= [["twap:101" "BTC" "B" "2" false]]
                          (map (juxt :key :coin :side :sz :cancel?) (:overlap-orders (model))))
                       "only the one on an asset that is traded now")
                   (trader/does! me
                                 execution-actions/set-portfolio-optimizer-execution-overlap-cancel
                                 "twap:101" true)
                   (is (= [true] (map :cancel? (:overlap-orders (model)))))
                   (reset! since (arrived me))
                   (trader/arms! me)
                   (trader/confirms! me)))
          (.then (fn []
                   (is (= [101] (@since "twapCancel")))
                   (is (= [["BTC" true "1"]] (@since "order")))))
          (finally! done)))))

(deftest a-request-that-never-left-can-be-sent-again-test
  (async done
    (let [me (trader-with-recommendation {"ETH" :not-sent})]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (is (= [["BTC" true "2"] ["SOL" true "4"]] (trader/orders (:exchange me))))
                   (trader/answers! (:exchange me) {})
                   (resumes! me)))
          (.then (fn []
                   (is (= {"BTC" 2 "ETH" 3 "SOL" 4}
                          (get-in @(:exchange me) [:positions trader/account])))))
          (finally! done)))))

(defn- shown
  [{:keys [store]}]
  (view-model/execution-tab-model @store))

(defn- one-by-one
  "Tells each of `stories` with `tell!`, which answers a promise."
  [stories tell!]
  (reduce (fn [chain story] (.then chain #(tell! story)))
          (js/Promise.resolve nil)
          stories))

(deftest what-filled-can-be-reverted-after-a-resume-that-got-nothing-through-test
  (async done
    (-> (one-by-one
         [["the open orders cannot be read"
           #(swap! (:exchange %) assoc :book-answer
                   (fn [] (js/Promise.reject (js/Error. "Too many requests."))))]
          ["an order that was not shown holds it back"
           #(trader/rests! (:exchange %) trader/account
                           {:coin "ETH" :side "B" :sz "5" :origSz "5" :limitPx "90"})]
          ["the exchange refuses again" (fn [_])]]
         (fn [[story nothing-goes-through!]]
           (let [me (trader-with-recommendation {"ETH" :reject "SOL" :reject})
                 since (atom nil)]
             (-> (trader/sends-all! me)
                 (.then (fn []
                          (trader/account-data-arrives! me)
                          (nothing-goes-through! me)
                          (resumes! me)))
                 (.then (fn []
                          (is (= [:halted {:filled 1 :failed 2 :total 3}]
                                 [(:phase (shown me))
                                  (select-keys (recovery/fill-counts (:rows (shown me)))
                                               [:filled :failed :total])])
                              story)
                          (is (= :partially-executed (trader/run-status me)) story)
                          (reset! since (arrived me))
                          (reverts! me)))
                 (.then (fn []
                          (is (= [["BTC" false "2"]] (@since "order")) story)
                          (is (= 0 (get-in @(:exchange me) [:positions trader/account "BTC"])) story)
                          (reverts! me)))
                 (.then (fn []
                          (is (= [["BTC" false "2"]] (@since "order")) "and only once")))))))
        (finally! done))))

(deftest an-order-that-rests-stays-an-open-order-after-a-resume-test
  (async done
    (let [me (trader-with-recommendation {"BTC" :rest "ETH" :reject "SOL" :reject})
          exchange (:exchange me)
          row-of (fn [coin] (some #(when (= coin (:coin %)) %) (:rows (shown me))))
          since (atom nil)]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (trader/answers! exchange {})
                   (resumes! me)))
          (.then (fn []
                   (trader/account-data-arrives! me)
                   (is (= :resting (trader/run-status me) (:phase (shown me))))
                   (is (= {:filled 2 :resting 1 :total 3}
                          (select-keys (recovery/fill-counts (:rows (shown me)))
                                       [:filled :resting :total])))
                   (is (= "1 resting · 2 filled — they fill as the market reaches your price."
                          (:subline (trader/toast me))))
                   (is (= [:resting nil "101"]
                          ((juxt :status :reason (comp :oid :amend)) (row-of "BTC")))
                       "its price can still be changed")
                   (is (true? (working-order-refresh/watch-candidate?
                               (assoc-in @(:store me) [:router :path] "/portfolio/optimize/draft"))))
                   (reset! since (arrived me))
                   (updates! me "perp:BTC")))
          (.then (fn []
                   (is (= [[101]] (@since "cancel")))
                   (is (= [["BTC" true "2"]] (@since "order")))
                   (trader/account-data-arrives! me)
                   (is (= :executed (trader/run-status me)))
                   (is (= [:done 3] [(:phase (shown me))
                                     (:filled (recovery/fill-counts (:rows (shown me))))]))))
          (finally! done)))))

(deftest a-resting-order-that-fills-after-a-resume-shows-as-filled-test
  (async done
    (let [me (trader-with-recommendation {"BTC" :rest "ETH" :reject})
          exchange (:exchange me)]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (trader/answers! exchange {})
                   (resumes! me)))
          (.then (fn []
                   (trader/fills! exchange trader/account 101 2)
                   (trader/account-data-arrives! me)
                   (swap! (:store me) assoc-in [:orders :fills]
                          [{:oid 101 :coin "BTC" :px "100" :sz "2" :side "B"}])
                   (is (= [:done 3] [(:phase (shown me))
                                     (:filled (recovery/fill-counts (:rows (shown me))))]))))
          (finally! done)))))

(deftest a-run-with-an-order-that-was-never-confirmed-is-not-called-complete-test
  (async done
    (let [me (trader-with-recommendation {"BTC" :lose-answer "ETH" :reject "SOL" :reject})]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (trader/answers! (:exchange me) {})
                   (resumes! me)))
          (.then (fn []
                   (is (= [["BTC" true "2"] ["ETH" true "3"] ["ETH" true "3"]
                           ["SOL" true "4"] ["SOL" true "4"]]
                          (sort-by first (trader/orders (:exchange me)))))
                   (is (= [:halted {:filled 2 :failed 1 :unconfirmed 1 :total 3}]
                          [(:phase (shown me))
                           (select-keys (recovery/fill-counts (:rows (shown me)))
                                        [:filled :failed :unconfirmed :total])]))
                   (is (= "2 filled · 1 not confirmed — check your positions and open orders, then review from the Execution tab."
                          (:detail (trader/toast me))))))
          (finally! done)))))
