(ns hyperopen.portfolio.optimizer.execution-open-orders-stories-test
  "Before its first order is sent, a plan is held against what the exchange says is open.
  After a reload the app may not have read that yet."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.portfolio.optimizer.actions.execution :as execution-actions]
            [hyperopen.portfolio.optimizer.application.execution-open-orders :as open-orders]
            [hyperopen.portfolio.optimizer.application.scenario-state :as scenario-state]
            [hyperopen.portfolio.optimizer.application.scenario-workflow :as scenario-workflow]
            [hyperopen.portfolio.optimizer.application.view-model.execution :as view-model]
            [hyperopen.portfolio.optimizer.stand-in-trader :as trader]
            [hyperopen.test-support.async :as async-support]))

(def ^:private both
  {"perp:BTC" 0.2 "perp:ETH" 0.3})

(def ^:private both-orders
  [["BTC" true "2"] ["ETH" true "3"]])

(def ^:private own-order
  {:coin "BTC" :side "B" :sz "5" :origSz "5" :limitPx "90"})

(defn- trader-with-recommendation
  [answers]
  (doto (trader/new-trader (trader/new-exchange answers))
    (trader/optimizer-finishes! 5000 both)))

(defn- resumes!
  [me]
  (trader/does! me execution-actions/resume-portfolio-optimizer-execution))

(defn- picks!
  [me order-key]
  (trader/does! me
                execution-actions/set-portfolio-optimizer-execution-overlap-cancel
                order-key
                true))

(defn- on-the-book
  [{:keys [exchange]}]
  (sort (map (juxt :coin :side :sz) (vals (get-in @exchange [:book trader/account])))))

(defn- to-choose-from
  [{:keys [store]}]
  (let [{:keys [sends-next? overlap-orders]} (view-model/execution-tab-model @store)]
    (when sends-next?
      (map (juxt :key :name :side :sz) overlap-orders))))

(defn- error
  [me]
  (:error (trader/modal me)))

(defn- saved-scenario
  [{:keys [store]}]
  (:scenario-record
   (scenario-workflow/continue-save-after-index
    {:state @store
     :address trader/account
     :scenario-id "scn_1"
     :scenario-name "Mine"
     :started-at-ms 9000
     :loaded-index nil})))

(defn- finally!
  [promise done]
  (-> promise
      (.catch (async-support/unexpected-error (fn [])))
      (.then done)))

(deftest orders-that-the-app-does-not-know-are-replaced-and-not-added-to-test
  (async done
    (-> (reduce
         (fn [chain [story bring-back!]]
           (.then chain
                  (fn []
                    (let [me (trader-with-recommendation {"BTC" :rest "ETH" :rest})
                          record (saved-scenario me)]
                      (-> (trader/sends-all! me)
                          (.then (fn []
                                   (trader/reloads! me)
                                   (trader/open-orders-unknown! me)
                                   (bring-back! me record)
                                   (trader/sends-all! me)))
                          (.then (fn []
                                   (testing story
                                     (is (= [["BTC" "B" "2"] ["ETH" "B" "3"]] (on-the-book me)))
                                     (is (= [[101 102]] (trader/requests (:exchange me) "cancel")))
                                     (is (= :resting (trader/run-status me)))))))))))
         (js/Promise.resolve nil)
         [["a scenario that was saved before its run was"
           (fn [{:keys [store]} record]
             (swap! store scenario-state/apply-scenario-load-success
                    "scn_1" record 9100 9200))]
          ["a new calculation"
           (fn [me _record]
             (trader/optimizer-finishes! me 6000 both))]])
        (finally! done))))

(deftest the-trader-decides-about-orders-that-were-not-shown-before-test
  (async done
    (-> (reduce
         (fn [chain picked?]
           (.then chain
                  (fn []
                    (let [me (trader-with-recommendation {})
                          exchange (:exchange me)
                          id (trader/rests! exchange trader/account own-order)]
                      (-> (trader/sends-all! me)
                          (.then (fn []
                                   (is (= [] (trader/requests exchange "cancel")
                                          (trader/orders exchange)))
                                   (is (= :halted (:phase (view-model/execution-tab-model
                                                           @(:store me)))))
                                   (is (= "You have open orders on BTC that were not shown here before. They would add to this rebalance, so no orders were sent. Choose which to cancel, then resume."
                                          (error me)))
                                   (is (= [[(str id) "BTC" "B" "5"]] (to-choose-from me)))
                                   (when picked?
                                     (picks! me (str id)))
                                   (resumes! me)))
                          (.then (fn []
                                   (is (= both-orders (trader/orders exchange)))
                                   (is (= (if picked? [] [["BTC" "B" "5"]]) (on-the-book me))
                                       "it is cancelled only when it was picked")
                                   (is (= :executed (trader/run-status me))))))))))
         (js/Promise.resolve nil)
         [false true])
        (finally! done))))

(deftest a-twap-that-the-live-list-leaves-out-is-asked-about-test
  (async done
    (let [me (trader-with-recommendation {})
          exchange (:exchange me)
          twap {:coin "ETH" :side "B" :sz "7"}
          ended (trader/runs-twap! exchange trader/account twap)
          other (trader/runs-twap! exchange trader/account (assoc twap :coin "SOL"))
          id (trader/runs-twap! exchange trader/account twap)]
      (trader/ends-twap! exchange trader/account ended "finished")
      (-> (trader/sends-all! me)
          (.then (fn []
                   (is (= [] (trader/orders exchange)))
                   (is (= [[(str "twap:" id) "ETH" "B" "7"]] (to-choose-from me))
                       "not the one that has ended, nor one on an asset the plan leaves alone")
                   (is (nil? (:executed-sz (first (:overlap-orders (view-model/execution-tab-model
                                                                    @(:store me)))))))
                   (picks! me (str "twap:" id))
                   (resumes! me)))
          (.then (fn []
                   (is (= [id] (trader/requests exchange "twapCancel")))
                   (is (= both-orders (trader/orders exchange)))
                   (is (= [other] (keys (get-in @exchange [:twaps trader/account]))))))
          (finally! done)))))

(deftest nothing-is-sent-until-the-open-orders-could-be-checked-test
  (async done
    (let [me (trader-with-recommendation {})
          exchange (:exchange me)
          answers! #(swap! exchange assoc :book-answer %)
          held-back! (fn []
                       (is (= [] (trader/orders exchange)))
                       (is (= open-orders/unknown-message (error me))))]
      (answers! #(js/Promise.reject (js/Error. "Too many requests")))
      (-> (trader/sends-all! me)
          (.then (fn []
                   (held-back!)
                   (answers! #(js/Promise.resolve {:orders-by-venue {} :twap-history []}))
                   (resumes! me)))
          (.then (fn []
                   (held-back!)
                   (answers! #(js/Promise.resolve {:orders-by-venue {"" []}}))
                   (resumes! me)))
          (.then (fn []
                   (held-back!)
                   (answers! nil)
                   (resumes! me)))
          (.then (fn []
                   (is (= both-orders (trader/orders exchange)))
                   (is (= (repeat 4 [trader/account #{""}])
                          @(:asked-about-orders me)))))
          (finally! done)))))

(deftest undoing-fills-does-not-depend-on-what-is-open-test
  (async done
    (let [me (trader-with-recommendation {"ETH" :reject})
          exchange (:exchange me)]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (trader/account-data-arrives! me)
                   (trader/rests! exchange trader/account own-order)
                   (trader/does! me execution-actions/revert-portfolio-optimizer-execution-filled)))
          (.then (fn []
                   (is (= (conj both-orders ["BTC" false "2"]) (trader/orders exchange)))
                   (is (= [["BTC" "B" "5"]] (on-the-book me)))
                   (is (= 1 (count @(:asked-about-orders me))))))
          (finally! done)))))

(deftest the-orders-of-another-account-are-not-mixed-in-test
  (async done
    (let [me (trader-with-recommendation {})
          exchange (:exchange me)]
      (trader/rests! exchange trader/other-account (assoc own-order :sz "9"))
      (swap! exchange assoc :book-answer
             (fn []
               (trader/shows-account! me trader/other-account)
               (js/Promise.resolve
                {:orders-by-venue {"" [(assoc own-order :oid 7 :coin "SOL")]}
                 :twap-history [{:twapId 8
                                 :state {:coin "SOL"}
                                 :status {:status "activated"}}]})))
      (-> (trader/sends-all! me)
          (.then (fn []
                   (is (= both-orders (trader/orders exchange)))
                   (is (= #{trader/account} (set (map :address (:requests @exchange))))
                       "the plan goes to the account it was confirmed for")
                   (let [{:keys [orders portfolio]} @(:store me)]
                     (is (= ["9"] (map :sz (:open-orders-snapshot orders)))
                         "the lists on screen stay those of the account shown")
                     (is (nil? (get-in portfolio [:optimizer :execution-working-twaps]))))))
          (finally! done)))))

(def ^:private token-and-btc
  {(str "spot:" trader/token) 0.4 "perp:BTC" 0.2})

(defn- buyer-of-the-token
  "A trader who is to buy the token and BTC. `held` of the token is there already."
  [answers held]
  (let [me (trader/new-trader (trader/new-exchange answers))]
    (when (pos? held)
      (trader/trade! (:exchange me) trader/account trader/token held))
    (trader/account-data-arrives! me)
    (trader/optimizer-finishes! me 5000 token-and-btc)
    me))

(defn- one-by-one
  "Tells each of `stories` with `tell!`, which answers a promise."
  [stories tell!]
  (reduce (fn [chain story]
            (.then chain #(testing (pr-str story) (tell! story))))
          (js/Promise.resolve nil)
          stories))

(deftest what-is-open-on-a-token-is-seen-whether-or-not-it-is-held-test
  (async done
    (-> (one-by-one
         (for [held [0 1]
               open [:order :twap]]
           [held open])
         (fn [[held open :as story]]
           (let [me (buyer-of-the-token {} held)
                 exchange (:exchange me)
                 id (if (= :order open)
                      (trader/rests! exchange trader/account
                                     {:coin trader/token :side "B" :sz "1" :origSz "1" :limitPx "90"})
                      (str "twap:" (trader/runs-twap! exchange trader/account
                                                      {:coin trader/token :side "B" :sz "1"})))]
             (.then (trader/sends-all! me)
                    (fn []
                      (is (= [] (trader/orders exchange)) (pr-str story))
                      (is (= [[(str id) "HYPE" "B" "1"]] (to-choose-from me)) (pr-str story))
                      (is (re-find #"open orders on HYPE that" (error me)) (pr-str story)))))))
        (finally! done))))

(deftest the-perp-of-the-same-name-is-another-asset-test
  (async done
    (-> (one-by-one
         [0 1]
         (fn [held]
           (let [me (buyer-of-the-token {} held)
                 exchange (:exchange me)
                 perp {:coin "HYPE" :side "A" :sz "9" :origSz "9" :limitPx "120"}]
             (trader/rests! exchange trader/account perp)
             (trader/runs-twap! exchange trader/account perp)
             (.then (trader/sends-all! me)
                    (fn []
                      (is (empty? (to-choose-from me)))
                      (is (= #{[trader/token true] ["BTC" true]}
                             (set (map (partial take 2) (trader/orders exchange))))
                          (str held " held")))))))
        (finally! done))))

(deftest resuming-after-a-reload-keeps-the-order-of-a-token-test
  (async done
    (-> (one-by-one
         [0 1]
         (fn [held]
           (let [me (buyer-of-the-token {trader/token :rest "BTC" :reject} held)
                 exchange (:exchange me)]
             (-> (trader/sends-all! me)
                 (.then (fn []
                          (let [record (saved-scenario me)]
                            (trader/reloads! me)
                            (swap! (:store me) scenario-state/apply-scenario-load-success
                                   "scn_1" record 9100 9200))
                          (trader/answers! exchange {})
                          (trader/opens-tab! me)
                          (resumes! me)))
                 (.then (fn []
                          (is (= [] (trader/requests exchange "cancel")) (str held " held"))
                          (is (= [trader/token] (map first (on-the-book me))) (str held " held"))
                          (is (= ["BTC" "BTC"] (rest (sort (map first (trader/orders exchange)))))
                              (str held " held"))))))))
        (finally! done))))

(deftest a-twap-of-an-earlier-run-is-asked-about-on-every-asset-of-the-plan-test
  (async done
    (-> (one-by-one
         [["ETH gets an order" {"perp:BTC" 0.4 "perp:ETH" 0.3}]
          ["ETH stays as it is" {"perp:BTC" 0.4 "perp:ETH" 0.15}]]
         (fn [[story targets]]
           (let [me (trader-with-recommendation {})
                 exchange (:exchange me)
                 id (trader/runs-twap! exchange trader/account {:coin "ETH" :side "B" :sz "3"})]
             (trader/trade! exchange trader/account "ETH" 1.5)
             (trader/account-data-arrives! me)
             (swap! (:store me) update :orders dissoc :twap-states)
             (trader/optimizer-finishes! me 6000 targets)
             (.then (trader/sends-all! me)
                    (fn []
                      (is (= [] (trader/orders exchange)) story)
                      (is (= [[(str "twap:" id) "ETH" "B" "3"]] (to-choose-from me)) story))))))
        (finally! done))))
