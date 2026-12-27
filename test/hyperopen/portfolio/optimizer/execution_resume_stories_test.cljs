(ns hyperopen.portfolio.optimizer.execution-resume-stories-test
  "What is left of a run after a Resume is still followed, and a tab that was opened in
  Spectate Mode works again when that has ended."
  (:require [clojure.string :as str]
            [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.account.context :as account-context]
            [hyperopen.platform.time-limit :as time-limit]
            [hyperopen.portfolio.optimizer.actions.execution :as execution-actions]
            [hyperopen.portfolio.optimizer.application.view-model.execution :as view-model]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.stand-in-trader :as trader]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.execution-tab :as execution-tab]))

(def ^:private both
  {"perp:BTC" 0.2 "perp:ETH" 0.3})

(defn- trader-with-recommendation
  [answers target-weights]
  (doto (trader/new-trader (trader/new-exchange answers))
    (trader/optimizer-finishes! 5000 target-weights)))

(defn- resumes! [me]
  (trader/does! me execution-actions/resume-portfolio-optimizer-execution))

(defn- reverts! [me]
  (trader/does! me execution-actions/revert-portfolio-optimizer-execution-filled))

(defn- updates! [me row-id]
  (trader/does! me execution-actions/amend-portfolio-optimizer-execution-order row-id))

(defn- shown [{:keys [store]}]
  (view-model/execution-tab-model @store))

(defn- text-of
  [{:keys [store]} data-role]
  (some-> (execution-tab/execution-tab @store)
          (hiccup/find-by-data-role data-role)
          hiccup/node-text))

(defn- finally!
  [promise done]
  (-> promise
      (.catch (async-support/unexpected-error (fn [])))
      (.then done)))

(defn- in-order
  "Carries out `steps`, one after the other."
  [& steps]
  (reduce (fn [chain step] (.then chain (fn [_] (step))))
          (js/Promise.resolve nil)
          steps))

(deftest a-plan-staged-in-spectate-mode-goes-out-once-that-has-ended-test
  (async done
    (let [me (trader-with-recommendation {} both)
          exchange (:exchange me)
          sends-all! (fn []
                       (trader/arms! me)
                       (trader/confirms! me))]
      (-> (in-order
           (fn []
             (trader/spectates! me trader/other-account)
             (trader/opens-tab! me)
             (sends-all!))
           (fn []
             (is (= [] (:requests @exchange)))
             (is (= account-context/spectate-mode-read-only-message (:error (trader/modal me))))
             (is (true? (:commit-blocked? (shown me))))
             (trader/spectates! me nil)
             (is (= [false nil] ((juxt :commit-blocked? :arm-disabled-message) (shown me))))
             (sends-all!))
           (fn []
             (is (= [["BTC" true "2"] ["ETH" true "3"]] (trader/orders exchange)))
             (sends-all!))
           (fn []
             (is (= 2 (count (trader/orders exchange))))))
          (finally! done)))))

(deftest a-run-goes-on-after-spectate-mode-test
  (async done
    (-> (reduce
         (fn [chain [label goes-on! expected]]
           (.then chain
                  (fn []
                    (let [me (trader-with-recommendation {"ETH" :reject} both)
                          exchange (:exchange me)
                          every-press! (fn []
                                         (in-order #(resumes! me)
                                                   #(reverts! me)
                                                   #(trader/does! me execution-actions/restage-portfolio-optimizer-execution-smaller)))]
                      (in-order
                       #(trader/sends-all! me)
                       (fn []
                         (trader/answers! exchange {})
                         (trader/spectates! me trader/other-account)
                         (trader/opens-tab! me)
                         (every-press!))
                       (fn []
                         (testing label
                           (is (= 2 (count (:requests @exchange))) "nothing leaves in Spectate Mode")
                           (is (= {"BTC" [:submitted nil] "ETH" [:failed nil]} (trader/row-statuses me))))
                         (trader/spectates! me nil)
                         (goes-on! me))
                       (fn []
                         (testing label
                           (is (= expected (get-in @exchange [:positions trader/account]))))))))))
         (js/Promise.resolve nil)
         [["Resume" resumes! {"BTC" 2 "ETH" 3}]
          ["Revert" reverts! {"BTC" 0}]])
        (finally! done))))

(deftest a-twap-of-the-first-attempt-is-followed-after-a-resume-test
  (async done
    (let [me (trader-with-recommendation {"ETH" :reject} both)
          exchange (:exchange me)]
      (-> (in-order
           (fn []
             (trader/opens-tab! me)
             (trader/does! me execution-actions/set-portfolio-optimizer-execution-row-order-type "perp:BTC" :twap)
             (trader/arms! me)
             (trader/confirms! me))
           (fn []
             (is (= [["BTC" true "2"]] (trader/requests exchange "twapOrder")))
             (trader/answers! exchange {})
             (trader/account-data-arrives! me)
             (resumes! me))
           (fn []
             (trader/account-data-arrives! me)
             (is (= {"BTC" [:skipped :already-resting] "ETH" [:submitted nil]} (trader/row-statuses me)))
             (is (= [:resting "1 / 2"] [(:phase (shown me)) (re-find #"\d / \d" (text-of me "portfolio-optimizer-execution-kpi-orders"))]))
             (is (= "TWAP running" (re-find #"TWAP running|skipped.*" (text-of me "portfolio-optimizer-execution-order-row-perp-BTC"))))
             (resumes! me))
           (fn []
             (testing "it runs on, once"
               (is (= [["BTC" true "2"]] (trader/requests exchange "twapOrder")))
               (is (= [] (trader/requests exchange "twapCancel")))
               (is (= 1 (count (get-in @exchange [:twaps trader/account])))))
             (reverts! me))
           (fn []
             (is (= {"ETH" 0} (get-in @exchange [:positions trader/account])))
             (is (= [] (trader/requests exchange "twapCancel")) "undoing what filled leaves it alone")))
          (finally! done)))))

(deftest an-order-that-only-reduces-stays-one-when-it-is-updated-after-a-resume-test
  (async done
    (let [exchange (trader/new-exchange {"BTC" :rest "ETH" :reject})
          me (trader/new-trader exchange)
          reduce-only (fn []
                        (into []
                              (comp (filter #(= "order" (:type %)))
                                    (map (comp first :orders))
                                    (map (juxt :a :b :s :r)))
                              (:requests @exchange)))]
      (trader/trade! exchange trader/account "BTC" 5)
      (trader/account-data-arrives! me)
      (trader/optimizer-finishes! me 5000 both)
      (-> (in-order
           #(trader/sends-all! me)
           (fn []
             (is (= #{[0 false "3" true] [1 true "3" false]} (set (reduce-only))))
             (trader/answers! exchange {})
             (resumes! me))
           (fn []
             (trader/account-data-arrives! me)
             (updates! me "perp:BTC"))
           (fn []
             (is (= 1 (count (trader/requests exchange "cancel"))))
             (is (= [0 false "3" true] (last (reduce-only))))
             (is (= {"BTC" 2 "ETH" 3} (get-in @exchange [:positions trader/account])))))
          (finally! done)))))

(deftest the-counters-go-by-the-whole-run-after-a-resume-test
  (async done
    (let [me (trader-with-recommendation {"BTC" :rest "ETH" :reject "SOL" :lose-answer}
                                         (assoc both "perp:SOL" 0.4))
          exchange (:exchange me)
          percent-filled (fn []
                           (-> (execution-tab/execution-tab @(:store me))
                               (hiccup/find-by-data-role "portfolio-optimizer-execution-health")
                               (hiccup/find-first-node #(= "progressbar" (get-in % [1 :role])))
                               (get-in [1 :aria-valuenow])))
          counters (fn []
                     [(re-find #"\d / \d" (text-of me "portfolio-optimizer-execution-kpi-orders"))
                      (percent-filled)
                      (re-find #"\d resting on book" (text-of me "portfolio-optimizer-execution-kpi-orders"))])]
      (-> (in-order
           #(trader/sends-all! me)
           (fn []
             (is (= ["0 / 3" "0" "1 resting on book"] (counters)))
             (trader/answers! exchange {})
             (resumes! me))
           (fn []
             (trader/account-data-arrives! me)
             (is (= ["1 / 3" "33" "1 resting on book"] (counters)))
             (trader/fills! exchange trader/account 101 2)
             (trader/account-data-arrives! me)
             (swap! (:store me) assoc-in [:orders :fills]
                    [{:oid 101 :coin "BTC" :px "100" :sz "2" :side "B"}])
             (is (= ["2 / 3" "67" nil] (counters)))))
          (finally! done)))))

(defn- sleeps-during-the-first-order!
  "The computer sleeps for a day once the first order has left. `bought` ETH are bought on
  another device meanwhile."
  [bought]
  (let [me (trader-with-recommendation {} {"perp:BTC" 0.3 "perp:ETH" 0.3})
        {:keys [exchange clock]} me
        slept? (atom false)]
    (add-watch exchange ::sleep
               (fn [_ _ _ now]
                 (when (and (= 1 (count (:requests now)))
                            (compare-and-set! slept? false true))
                   (swap! clock + (* 24 60 60000))
                   (trader/trade! exchange trader/account "ETH" bought))))
    (.then (trader/sends-all! me) (constantly me))))

(defn- once-cancelled!
  "Calls `f` as soon as the exchange has cancelled an order."
  [{:keys [exchange]} f]
  (let [called? (atom false)]
    (add-watch exchange ::once-cancelled
               (fn [_ _ _ now]
                 (when (and (= "cancel" (:type (last (:requests now))))
                            (compare-and-set! called? false true))
                   (f))))))

(defn- sleeps-after-the-cancel!
  [me]
  (once-cancelled! me #(swap! (:clock me) + (* 24 60 60000))))

(defn- pauses-after-the-cancel!
  [me]
  (once-cancelled! me #(trader/does! me execution-actions/pause-portfolio-optimizer-execution)))

(deftest an-update-that-sent-no-new-order-says-that-the-old-one-is-gone-test
  (async done
    (let [updates-with!
          (fn [answers prepare!]
            (let [me (trader-with-recommendation {"BTC" :rest} {"perp:BTC" 0.2})]
              (.then (in-order
                      #(trader/sends-all! me)
                      (fn []
                        (trader/account-data-arrives! me)
                        (trader/answers! (:exchange me) answers)
                        (prepare! me)
                        (updates! me "perp:BTC")))
                     (constantly me))))
          gone "The earlier order was cancelled and no new one was placed. "
          held (fn [{:keys [exchange]}] (get-in @exchange [:positions trader/account]))]
      (-> (updates-with! {} sleeps-after-the-cancel!)
          (.then (fn [me]
                   (is (nil? (held me)))
                   (is (= (str gone time-limit/interrupted-message) (:error (trader/modal me))))
                   (is (= {:headline "Order not updated" :detail (:error (trader/modal me))}
                          (select-keys (trader/toast me) [:headline :detail])))
                   (trader/account-data-arrives! me)
                   (.then (resumes! me)
                          (fn [_] (is (= {"BTC" 2} (held me)) "Resume finishes the update.")))))
          (.then #(updates-with! {} pauses-after-the-cancel!))
          (.then (fn [me]
                   (is (= [nil (str/trim gone)] [(held me) (:error (trader/modal me))]))
                   (trader/account-data-arrives! me)
                   (.then (resumes! me)
                          (fn [_] (is (= {"BTC" 2} (held me)) "Resume finishes it here too.")))))
          (.then #(updates-with! {"BTC" :reject} identity))
          (.then (fn [me]
                   (is (str/starts-with? (:error (trader/modal me)) gone))))
          (.then #(updates-with! {"BTC" :lose-answer} identity))
          (.then (fn [me]
                   (is (not (str/includes? (str (:error (trader/modal me))) gone))
                       "It may have been placed.")))
          (.then #(updates-with! {} identity))
          (.then (fn [me]
                   (is (nil? (:error (trader/modal me))))
                   (is (= {"BTC" 2} (held me)))))
          (.then (fn [_]
                   (let [me (trader-with-recommendation {"BTC" :reject} {"perp:BTC" 0.2})]
                     (.then (trader/sends-all! me)
                            (fn [_]
                              (is (nil? (:error (trader/modal me))) "There was no earlier order."))))))
          (finally! done)))))

(deftest a-run-does-not-go-on-by-itself-after-a-night-asleep-test
  (async done
    (let [held (fn [{:keys [exchange]}] (get-in @exchange [:positions trader/account]))
          resumes-with-news! (fn [me]
                               (trader/account-data-arrives! me)
                               (resumes! me))]
      (-> (sleeps-during-the-first-order! 3)
          (.then (fn [me]
                   (is (= {"BTC" 3 "ETH" 3} (held me)) "The 3 ETH are the ones of the other device.")
                   (is (= {"BTC" [:submitted nil] "ETH" [:failed nil]} (trader/row-statuses me)))
                   (is (= time-limit/interrupted-message
                          (->> (get-in @(:store me) contracts/execution-history-path)
                               last :rows (keep (comp :message :error)) first)))
                   (.then (resumes-with-news! me)
                          (fn [_] (is (= {"BTC" 3 "ETH" 3} (held me)) "Resume looks at the account first.")))))
          (.then #(sleeps-during-the-first-order! 0))
          (.then (fn [me]
                   (.then (resumes-with-news! me)
                          (fn [_] (is (= {"BTC" 3 "ETH" 3} (held me)) "Nothing was bought meanwhile, so the rest goes out.")))))
          (finally! done)))))
