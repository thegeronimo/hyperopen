(ns hyperopen.api.trading.signed-post-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.api.trading :as trading]
            [hyperopen.api.trading.signed-post :as signed-post]
            [hyperopen.api.trading.user-actions :as user-actions]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]))

(def ^:private order {:type "order" :orders [{:a 0 :b true :p "1" :s "1"}] :grouping "na"})
(def ^:private transfer {:type "usdClassTransfer" :amount "10" :toPerp true})

(defn- delivery
  [{:keys [error]}]
  (:delivery (ex-data error)))

(defn- finish
  [promise done]
  (-> promise
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(defn- scripts-up-to
  [length]
  (mapcat (fn [n]
            (reduce (fn [scripts _]
                      (for [script scripts step exchange/every-step]
                        (conj script step)))
                    [[]]
                    (range n)))
          (range 1 (inc length))))

(defn- once-and-truthfully?
  [outcome carried-out]
  (let [times (count carried-out)]
    (cond
      (= "ok" (get-in outcome [:answer :status])) (= 1 times)
      (:answer outcome) (zero? times)
      (= :unknown (delivery outcome)) (<= times 1)
      :else (zero? times))))

(deftest an-order-is-carried-out-once-whatever-happens-to-its-answers-test
  (async done
    (finish
     (exchange/in-order
      (fn [script]
        (exchange/with-exchange
         {:script script}
         (fn [{:keys [store carried-out]}]
           (-> (exchange/outcome-of (trading/submit-order! store exchange/owner-address order))
               (.then (fn [outcome]
                        (is (once-and-truthfully? outcome @carried-out)
                            (pr-str script (or (:answer outcome) (ex-data (:error outcome)))
                                    (count @carried-out)))))))))
      (scripts-up-to 2))
     done)))

(deftest a-wallet-signed-request-is-carried-out-once-whatever-happens-to-its-answers-test
  (async done
    (finish
     (exchange/in-order
      (fn [script]
        (exchange/with-exchange
         {:script script}
         (fn [{:keys [store carried-out]}]
           (-> (exchange/outcome-of
                (trading/submit-usd-class-transfer! store exchange/owner-address transfer))
               (.then (fn [outcome]
                        (is (once-and-truthfully? outcome @carried-out)
                            (pr-str script (or (:answer outcome) (ex-data (:error outcome)))
                                    (count @carried-out)))))))))
      (scripts-up-to 2))
     done)))

(deftest a-lost-answer-is-asked-for-with-the-same-signature-test
  (async done
    (finish
     (exchange/in-order
      (fn [[script answer posts]]
        (exchange/with-exchange
         {:script script}
         (fn [{:keys [store carried-out signatures] sent :posts}]
           (-> (exchange/outcome-of (trading/submit-order! store exchange/owner-address order))
               (.then (fn [outcome]
                        (testing (pr-str script)
                          (is (= answer (or (get-in outcome [:answer :status]) (delivery outcome))))
                          (is (= posts (count @sent)))
                          (is (= 1 (count @signatures)))
                          (is (= 1 (count (distinct @sent))))
                          (is (>= 1 (count @carried-out))))))))))
      [[[:unsent :ok] "ok" 2]
       [[:unsent :unsent :bad-gateway :busy :ok] "ok" 5]
       [[:lost :ok] :unknown 2]
       [[:gateway-lost :ok] :unknown 2]
       [[:cut :ok] :unknown 2]
       [[:late :ok] "ok" 2]
       [[:busy :ok] "ok" 2]
       [[:busy :refused] "err" 2]
       [[:lost :refused] :unknown 2]
       [[:refused] "err" 1]
       [[:forbidden] "err" 1]
       [[:unsent :forbidden :ok] "ok" 3]
       [[:lost :forbidden :ok] :unknown 3]
       [[:delivered-twice] :unknown 1]
       [[:silent] :unknown 1]])
     done)))

(deftest only-a-first-nonce-refusal-is-signed-again-test
  (async done
    (finish
     (exchange/in-order
      (fn [[script signature-count carried-out-count]]
        (exchange/with-exchange
         {:script script}
         (fn [{:keys [store carried-out signatures]}]
           (-> (exchange/outcome-of (trading/submit-order! store exchange/owner-address order))
               (.then (fn [_]
                        (testing (pr-str script)
                          (is (= signature-count (count @signatures)))
                          (is (= carried-out-count (count @carried-out))))))))))
      [[[:nonce-too-low :ok] 2 1]
       [[:nonce-too-low :nonce-too-low :ok] 2 0]
       [[:lost :nonce-too-low :ok] 1 1]
       [[:busy :nonce-too-low :ok] 1 0]
       [[:delivered-twice :ok] 1 1]])
     done)))

(deftest an-order-without-an-answer-is-reported-once-it-can-no-longer-arrive-test
  (async done
    (finish
     (exchange/in-order
      (fn [script]
        (exchange/with-exchange
         {:script script}
         (fn [{:keys [store posts now]}]
           (-> (exchange/outcome-of (trading/submit-order! store exchange/owner-address order))
               (.then (fn [{:keys [error] :as outcome}]
                        (is (= :unknown (delivery outcome)))
                        (is (= signed-post/no-answer-message (.-message error)))
                        (is (<= (:expiresAfter (first @posts)) @now))
                        (is (< @now (+ exchange/start-ms 25000)))))))))
      [[:lost :lost :lost :lost :lost :lost]
       [:unsent]
       [:silent]])
     done)))

(deftest a-cancel-may-be-signed-again-test
  (async done
    (finish
     (exchange/with-exchange
      {:script [:delivered-twice :ok]}
      (fn [{:keys [store signatures]}]
        (-> (trading/cancel-order! store exchange/owner-address {:type "cancel" :cancels [{:a 0 :o 1}]})
            (.then (fn [answer]
                     (is (= "ok" (:status answer)))
                     (is (= 2 (count @signatures))))))))
     done)))

(def ^:private desk "0x2222222222222222222222222222222222222222")
(def ^:private other-desk "0x3333333333333333333333333333333333333333")

(deftest an-older-setting-is-not-repeated-over-a-newer-one-test
  (async done
    (finish
     (exchange/in-order
      (fn [[script older newer expected]]
        (exchange/with-exchange
         {:script script}
         (fn [{:keys [store carried-out posts]}]
           (let [older-press (exchange/outcome-of (older store))]
             (-> (js/Promise. (fn [resolve _]
                                ((fn poll []
                                   (if (seq @posts) (resolve nil) (js/setImmediate poll))))))
                 (.then (fn [_] (newer store)))
                 (.then (fn [_] older-press))
                 (.then (fn [_]
                          (is (= expected (mapv :action @carried-out))))))))))
      [[[:unsent :ok]
        #(trading/schedule-cancel! % exchange/owner-address 1700000060000)
        #(trading/schedule-cancel! % exchange/owner-address nil)
        [{:type "scheduleCancel"}]]
       [[:silent :ok]
        #(trading/schedule-cancel! % exchange/owner-address 1700000060000)
        #(trading/schedule-cancel! % exchange/owner-address nil)
        [{:type "scheduleCancel" :time 1700000060000} {:type "scheduleCancel"}]]
       [[:unsent :ok]
        #(trading/submit-order! % exchange/owner-address {:type "updateLeverage" :asset 1 :leverage 3})
        #(trading/submit-order! % exchange/owner-address {:type "updateLeverage" :asset 1 :leverage 5})
        [{:type "updateLeverage" :asset 1 :leverage 5}]]
       [[:unsent :ok]
        #(trading/submit-order! % exchange/owner-address {:type "updateLeverage" :asset 1 :leverage 3})
        #(trading/submit-order! % exchange/owner-address {:type "updateLeverage" :asset 2 :leverage 5})
        [{:type "updateLeverage" :asset 2 :leverage 5}
         {:type "updateLeverage" :asset 1 :leverage 3}]]
       [[:unsent :ok]
        #(trading/modify-sub-account! % exchange/owner-address desk "Alpha")
        #(trading/modify-sub-account! % exchange/owner-address desk "Beta")
        [{:type "subAccountModify" :subAccountUser desk :name "Beta"}]]
       [[:unsent :ok]
        #(trading/modify-sub-account! % exchange/owner-address desk "Alpha")
        #(trading/modify-sub-account! % exchange/owner-address other-desk "Beta")
        [{:type "subAccountModify" :subAccountUser other-desk :name "Beta"}
         {:type "subAccountModify" :subAccountUser desk :name "Alpha"}]]])
     done)))

(deftest offline-nothing-is-sent-test
  (async done
    (let [original (js/Object.getOwnPropertyDescriptor js/globalThis "navigator")]
      (js/Object.defineProperty js/globalThis "navigator"
                                #js {:value #js {:onLine false} :configurable true :writable true})
      (finish
       (-> (exchange/with-exchange
            {:script [:unsent]}
            (fn [{:keys [store posts]}]
              (-> (exchange/outcome-of (trading/submit-order! store exchange/owner-address order))
                  (.then (fn [{:keys [error] :as outcome}]
                           (is (= :not-sent (delivery outcome)))
                           (is (= signed-post/offline-message (.-message error)))
                           (is (= 1 (count @posts))))))))
           (.finally (fn []
                       (if original
                         (js/Object.defineProperty js/globalThis "navigator" original)
                         (js-delete js/globalThis "navigator")))))
       done))))

(defn- send-twice!
  [store]
  (let [send! #(exchange/outcome-of
                (trading/submit-usd-class-transfer! store exchange/owner-address transfer))]
    (-> (send!)
        (.then (fn [first-outcome]
                 (.then (send!) (fn [second-outcome] [first-outcome second-outcome])))))))

(deftest a-wallet-request-without-an-answer-is-sent-again-not-signed-again-test
  (async done
    (finish
     (exchange/in-order
      (fn [[script second-answer signature-count]]
        (exchange/with-exchange
         {:script script}
         (fn [{:keys [store carried-out signatures]}]
           (-> (send-twice! store)
               (.then (fn [[first-outcome second-outcome]]
                        (testing (pr-str script)
                          (is (= :unknown (delivery first-outcome)))
                          (is (= second-answer (or (get-in second-outcome [:answer :status])
                                                   (delivery second-outcome))))
                          (is (= signature-count (count @signatures)))
                          (is (= 1 (count @carried-out))))))))))
      [[(conj (vec (repeat 6 :unsent)) :ok) "ok" 1]
       [[:unsent :refused :ok] "ok" 1]
       [[:lost :refused :ok] :unknown 1]
       [(into [:lost] (conj (vec (repeat 5 :unsent)) :ok)) :unknown 1]
       [[:silent :ok] :unknown 1]])
     done)))

(deftest a-new-decision-after-a-clear-answer-is-signed-anew-test
  (async done
    (finish
     (exchange/with-exchange
      {:script [:ok]}
      (fn [{:keys [store carried-out signatures]}]
        (-> (send-twice! store)
            (.then (fn [outcomes]
                     (is (= ["ok" "ok"] (mapv #(get-in % [:answer :status]) outcomes)))
                     (is (= 2 (count @signatures)))
                     (is (= 2 (count @carried-out))))))))
     done)))

(deftest two-open-wallet-prompts-send-the-first-approval-only-test
  (async done
    (finish
     (exchange/in-order
      (fn [approval-order]
        (exchange/with-exchange
         {:script [:ok]}
         (fn [{:keys [store carried-out]}]
           (let [approvals (atom [])
                 original user-actions/resolve-user-signing-context
                 crypto {:sign-usd-class-transfer-action!
                         (fn [_ _]
                           (js/Promise. (fn [resolve _] (swap! approvals conj resolve))))}
                 load hyperopen.trading-crypto-modules/load-trading-crypto-module!]
             (set! hyperopen.trading-crypto-modules/load-trading-crypto-module!
                   (fn [] (js/Promise.resolve crypto)))
             (let [outcomes (mapv (fn [_]
                                    (exchange/outcome-of
                                     (trading/submit-usd-class-transfer!
                                      store exchange/owner-address transfer)))
                                  (range 2))]
               (-> (js/Promise. (fn [resolve _] (js/setImmediate #(js/setImmediate resolve))))
                   (.then (fn [_]
                            (is (= 2 (count @approvals)))
                            (exchange/in-order
                             (fn [index]
                               ((nth @approvals index) #js {:r "0x1" :s "0x2" :v 27})
                               (js/Promise. (fn [resolve _] (js/setTimeout resolve 5))))
                             approval-order)))
                   (.then (fn [_] (js/Promise.all (into-array outcomes))))
                   (.then (fn [settled]
                            (let [settled (vec settled)]
                              (is (= 1 (count @carried-out)))
                              (is (= "ok" (get-in settled [(first approval-order) :answer :status])))
                              (is (= user-actions/sent-already-message
                                     (.-message (:error (nth settled (second approval-order)))))))))
                   (.finally (fn []
                               (set! user-actions/resolve-user-signing-context original)
                               (set! hyperopen.trading-crypto-modules/load-trading-crypto-module! load)))))))))
      [[0 1] [1 0]])
     done)))

(deftest a-wallet-request-is-not-started-again-while-it-is-being-sent-test
  (async done
    (finish
     (exchange/with-exchange
      {:script [:unsent :unsent :ok]}
      (fn [{:keys [store carried-out signatures posts]}]
        (let [send! #(exchange/outcome-of
                      (trading/submit-usd-class-transfer! store exchange/owner-address transfer))
              first-press (send!)]
          (-> (js/Promise. (fn [resolve _]
                             ((fn poll []
                                (if (seq @posts) (resolve nil) (js/setImmediate poll))))))
              (.then (fn [_] (js/Promise.all #js [first-press (send!)])))
              (.then (fn [outcomes]
                       (is (= "ok" (get-in (aget outcomes 0) [:answer :status])))
                       (is (= user-actions/still-being-sent-message
                              (.-message (:error (aget outcomes 1)))))
                       (is (= 1 (count @signatures)))
                       (is (= 1 (count @carried-out)))))))))
     done)))
