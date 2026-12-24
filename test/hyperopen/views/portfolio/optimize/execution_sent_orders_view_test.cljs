(ns hyperopen.views.portfolio.optimize.execution-sent-orders-view-test
  "What the Execution tab says about orders that were sent, and about those that are on
  the book already."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [clojure.string :as str]
            [hyperopen.portfolio.optimizer.actions.execution :as execution-actions]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.stand-in-trader :as trader]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.hiccup :as h]
            [hyperopen.views.portfolio.optimize.execution-tab :as execution-tab]))

(defn- trader-with-recommendation
  [answers]
  (doto (trader/new-trader (trader/new-exchange answers))
    (trader/optimizer-finishes! 5000 {"perp:BTC" 0.2 "perp:ETH" 0.3})))

(defn- tab
  [me]
  (execution-tab/execution-tab @(:store me)))

(defn- text-of
  [node role]
  (some-> (h/find-by-data-role node (str "portfolio-optimizer-execution-" role)) h/node-text))

(defn- says?
  [node role text]
  (str/includes? (or (text-of node role) "") text))

(defn- buttons
  [node]
  (into #{}
        (filter #(h/find-by-data-role node (str "portfolio-optimizer-execution-" %)))
        ["arm" "confirm" "resume" "restage" "revert"]))

(defn- finally!
  [promise done]
  (-> promise
      (.catch (async-support/unexpected-error (fn [])))
      (.then done)))

(deftest the-band-tells-refused-orders-from-unconfirmed-ones-test
  (async done
    (-> (reduce
         (fn [chain [answers headline detail]]
           (.then chain
                  (fn []
                    (let [me (trader-with-recommendation answers)]
                      (.then (trader/sends-all! me)
                             (fn []
                               (let [node (tab me)]
                                 (is (says? node "control-band" headline) (pr-str answers))
                                 (is (says? node "control-band" detail) (pr-str answers)))))))))
         (js/Promise.resolve nil)
         [[{"ETH" :reject}
           "Execution halted — 1 filled · 1 failed"
           "One or more orders were rejected."]
          [{"ETH" :lose-answer}
           "Execution halted — 1 filled · 1 not confirmed"
           "The exchange did not confirm every order."]
          [{"BTC" :reject "ETH" :lose-answer}
           "Execution halted — 0 filled · 1 failed · 1 not confirmed"
           "The exchange did not confirm these orders. Some may have been placed"]
          [{"BTC" :rest "ETH" :lose-answer}
           "Execution partial — 0 filled · 1 resting · 1 not confirmed"
           "so Resume leaves them out"]
          [{"BTC" :reject "ETH" :not-sent}
           "Execution halted — 0 filled · 1 failed · 1 not sent"
           "One or more orders were rejected."]
          [{"BTC" :not-sent "ETH" :not-sent}
           "Execution halted — 0 filled · 2 not sent"
           "Execution failed before any rows submitted."]])
        (finally! done))))

(deftest each-row-says-what-became-of-its-order-test
  (async done
    (let [me (trader-with-recommendation {"BTC" :lose-answer "ETH" :reject})]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (let [texts (set (h/collect-strings (tab me)))]
                     (is (contains? texts "not confirmed"))
                     (is (contains? texts "rejected"))
                     (is (contains? texts "No answer."))
                     (is (contains? texts "Insufficient margin to place order.")))))
          (finally! done)))))

(deftest a-run-that-sent-nothing-says-so-test
  (async done
    (let [me (trader-with-recommendation {})]
      (trader/trade! (:exchange me) trader/account "BTC" 1)
      (-> (trader/sends-all! me)
          (.then (fn []
                   (let [node (tab me)
                         texts (set (h/collect-strings node))]
                     (is (= [] (trader/orders (:exchange me))))
                     (is (says? node "header" "halted — no orders filled"))
                     (is (says? node "control-band" "Execution halted — 0 filled · 2 not sent"))
                     (is (says? node "control-band" "Your positions changed since these orders were worked out. No orders were sent."))
                     (is (contains? texts "not sent"))
                     (is (not (contains? texts "rejected"))))))
          (finally! done)))))

(deftest a-sent-recommendation-offers-no-new-orders-test
  (async done
    (-> (reduce
         (fn [chain [answers phase offered]]
           (.then chain
                  (fn []
                    (let [me (trader-with-recommendation answers)]
                      (trader/opens-tab! me)
                      (is (= #{"arm"} (buttons (tab me))))
                      (trader/arms! me)
                      (is (= #{"confirm"} (buttons (tab me))))
                      (-> (trader/confirms! me)
                          (.then (fn []
                                   (trader/account-data-arrives! me)
                                   (testing (str phase ", when it ends and when the tab is opened again")
                                     (is (= offered (buttons (tab me))))
                                     (trader/opens-tab! me)
                                     (is (= offered (buttons (tab me))))
                                     (when (contains? #{"done" "resting"} phase)
                                       (is (says? (tab me) "control-band"
                                                  "Run the optimizer again to plan new orders.")))))))))))
         (js/Promise.resolve nil)
         [[{} "done" #{}]
          [{"BTC" :rest} "resting" #{}]
          [{"ETH" :reject} "halted" #{"resume" "restage" "revert"}]])
        (finally! done))))

(deftest a-running-twap-can-be-chosen-for-cancelling-test
  (let [me (trader-with-recommendation {})
        toggles #(h/find-all-nodes (tab me)
                                   (fn [node]
                                     (= "portfolio-optimizer-execution-overlap-toggle"
                                        (get-in node [1 :data-role]))))
        running (fn [& ids]
                  (vec (for [id ids]
                         {:coin "ETH" :side "B" :sz "3" :executedSz "1.5" :twapId id})))]
    (swap! (:store me) assoc-in [:orders :twap-states] (running 55 56))
    (trader/opens-tab! me)
    (let [texts (set (h/collect-strings (tab me)))]
      (is (contains? texts "B · running TWAP · 1.5 of 3 filled"))
      (is (contains? texts "2 open orders that this rebalance didn't place trade the same assets and would add to it. Choose which to cancel before executing.")))
    (is (= [["twap:55" "false"] ["twap:56" "false"]]
           (map #(vec (map (second %) [:data-oid :data-cancel])) (toggles))))
    (is (= [[:actions/set-portfolio-optimizer-execution-overlap-cancel "twap:56" true]]
           (get-in (second (toggles)) [1 :on :click])))
    (swap! (:store me) assoc-in (conj contracts/execution-modal-path :overlap-cancels)
           {"twap:56" true})
    (is (= ["false" "true"] (map #(get-in % [1 :data-cancel]) (toggles))))))

(deftest a-run-that-was-stopped-by-open-orders-lets-the-trader-choose-test
  (async done
    (let [me (trader-with-recommendation {"BTC" :rest})
          exchange (:exchange me)
          shows? (fn [role] (some? (text-of (tab me) role)))
          texts #(set (h/collect-strings (tab me)))
          twap (trader/runs-twap! exchange trader/account {:coin "ETH" :side "B" :sz "7"})]
      (-> (trader/sends-all! me)
          (.then (fn []
                   (is (= [] (trader/orders exchange)))
                   (is (contains? (buttons (tab me)) "resume"))
                   (is (says? (tab me) "control-band"
                              "You have open orders on ETH that were not shown here before."))
                   (is (contains? (texts) "B · running TWAP · 7 in total"))
                   (is (not (shows? "carryover-note")))
                   (trader/ends-twap! exchange trader/account twap "finished")
                   (trader/does! me execution-actions/resume-portfolio-optimizer-execution)))
          (.then (fn []
                   (testing "a finished run asks nothing, also when one of its orders rests"
                     (is (= 2 (count (trader/orders exchange))))
                     (is (not (shows? "overlap")))
                     (is (not (shows? "carryover-note"))))
                   (trader/account-data-arrives! me)
                   (trader/optimizer-finishes! me 6000 {"perp:BTC" 0.1})
                   (trader/opens-tab! me)
                   (is (says? (tab me) "carryover-note"
                              "1 resting order from a previous optimizer run is still on the book — it will be cancelled before new orders are sent."))
                   (trader/answers! exchange {:cancel :reject})
                   (trader/sends-all! me)))
          (.then (fn []
                   (testing "Resume will cancel it as well"
                     (is (contains? (buttons (tab me)) "resume"))
                     (is (shows? "carryover-note")))))
          (finally! done)))))
