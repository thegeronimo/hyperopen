(ns hyperopen.api.trading.late-answer-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.api.trading :as trading]
            [hyperopen.api.trading.http :as http]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.wallet.agent-session :as agent-session]))

(def ^:private order {:type "order" :orders [] :grouping "na"})
(def ^:private other-address "0x2222222222222222222222222222222222222222")

(defn- send-and-change!
  "Sends an order, applies `change` to the store as soon as it is on its way, and
  resolves to the store's state after the answer."
  [{:keys [store posts]} change]
  (add-watch posts ::change (fn [_ _ _ _]
                              (remove-watch posts ::change)
                              (swap! store change)))
  (-> (exchange/outcome-of (trading/submit-order! store exchange/owner-address order))
      (.then (fn [_] @store))))

(deftest a-late-answer-does-not-undo-what-happened-to-trading-meanwhile-test
  (async done
    (-> (exchange/in-order
         (fn [[label change kept-path expected]]
           (exchange/with-exchange
            {:script [:ok]}
            (fn [{:keys [store] :as world}]
              (let [persisted (atom 0)]
                (set! agent-session/persist-agent-session-by-mode!
                      (fn [& _] (swap! persisted inc) true))
                (-> (send-and-change! world change)
                    (.then (fn [state]
                             (testing label
                               (is (= expected (get-in state kept-path)))
                               (is (= (if (= :ready expected) 1 0) @persisted))))))))))
         [["still in use" identity [:wallet :agent :status] :ready]
          ["locked" #(assoc-in % [:wallet :agent :status] :locked) [:wallet :agent :status] :locked]
          ["being unlocked" #(assoc-in % [:wallet :agent :status] :unlocking)
           [:wallet :agent :status] :unlocking]
          ["key removed" #(assoc-in % [:wallet :agent] {:status :not-ready :agent-address nil})
           [:wallet :agent :status] :not-ready]
          ["other key" #(assoc-in % [:wallet :agent :agent-address] "0xother")
           [:wallet :agent :agent-address] "0xother"]
          ["other wallet" #(-> %
                               (assoc-in [:wallet :address] other-address)
                               (assoc-in [:wallet :agent] {:status :ready :agent-address nil
                                                           :nonce-cursor 7}))
           [:wallet :agent :nonce-cursor] 7]
          ["disconnected" #(-> %
                               (assoc-in [:wallet :address] nil)
                               (assoc-in [:wallet :connected?] false)
                               (assoc-in [:wallet :agent] {:status :not-ready}))
           [:wallet :agent] {:status :not-ready}]])
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest a-key-the-exchange-no-longer-knows-is-only-reported-to-its-own-wallet-test
  (async done
    (let [fetch-user-role! http/fetch-user-role!
          clear-session! agent-session/clear-persisted-agent-session!]
      (set! http/fetch-user-role! (fn [_] (js/Promise.resolve {:role "missing"})))
      (set! agent-session/clear-persisted-agent-session! (fn [& _] true))
      (-> (exchange/in-order
           (fn [[label change expected]]
             (exchange/with-exchange
              {:script [:unknown-api-wallet]}
              (fn [world]
                (-> (send-and-change! world change)
                    (.then (fn [state]
                             (testing label
                               (is (= expected (get-in state [:wallet :agent :status]))))))))))
           [["still in use" identity :error]
            ["locked" #(assoc-in % [:wallet :agent :status] :locked) :error]
            ["other wallet" #(-> %
                                 (assoc-in [:wallet :address] other-address)
                                 (assoc-in [:wallet :agent] {:status :ready
                                                             :agent-address "0xother"}))
             :ready]])
          (.finally (fn []
                      (set! http/fetch-user-role! fetch-user-role!)
                      (set! agent-session/clear-persisted-agent-session! clear-session!)))
          (.then (fn [_] (done)))
          (.catch (async-support/unexpected-error done))))))
