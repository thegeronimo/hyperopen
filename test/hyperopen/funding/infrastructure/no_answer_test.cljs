(ns hyperopen.funding.infrastructure.no-answer-test
  "Wallets and quote services that never answer."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.funding.infrastructure.route-clients :as route-clients]
            [hyperopen.funding.infrastructure.wallet-rpc :as wallet-rpc]
            [hyperopen.platform :as platform]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]))

(def ^:private silent-wallet-message
  "Your wallet did not answer. Reload this page and try again.")

(defn- never
  [& _]
  (js/Promise. (fn [_ _])))

(defn- wallet
  "A wallet that answers each request with the next promise of `answers`; the last one
  goes on for ever."
  [& answers]
  (let [remaining (atom answers)]
    #js {:request (fn [_]
                    (let [answer (first @remaining)]
                      (swap! remaining #(or (next %) %))
                      (answer)))}))

(defn- finish
  [done promise]
  (-> promise
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(defn- ended-after
  "Resolves to how `start!`, a function that returns a promise, ended, and after how many
  whole seconds."
  [now start!]
  (let [started-at @now]
    (.then (exchange/outcome-of (start!))
           (fn [{:keys [answer error]}]
             {:answer (some-> answer (js->clj :keywordize-keys true))
              :message (some-> error .-message)
              :kind (:kind (ex-data error))
              :seconds (js/Math.floor (/ (- @now started-at) 1000))}))))

(deftest a-wallet-that-does-not-answer-is-not-waited-for-for-ever-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok]}
      (fn [{:keys [now]}]
        (exchange/in-order
         (fn [[label ask!]]
           (.then (ended-after now #(ask! (wallet never)))
                  (fn [outcome]
                    (testing label
                      (is (= {:answer nil :message silent-wallet-message :kind nil :seconds 15}
                             outcome))))))
         [["which chain" wallet-rpc/request-chain-id!]
          ["the right chain" #(wallet-rpc/ensure-wallet-chain! % {:chain-id "0xa4b1"
                                                                  :chain-name "Arbitrum One"})]]))))))

(deftest a-question-to-the-user-may-take-as-long-as-it-likes-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok]}
      (fn [_]
        (.then (js/Promise.race
                #js [(exchange/outcome-of
                      (wallet-rpc/provider-request! (wallet never) "eth_sendTransaction" [{:to "0x1"}]))
                     (js/Promise. (fn [resolve _]
                                    (platform/set-timeout! #(resolve :still-open) 3600000)))])
               (fn [first-one]
                 (is (= :still-open first-one)))))))))

(deftest a-receipt-is-asked-for-again-when-the-wallet-does-not-answer-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok]}
      (fn [{:keys [now]}]
        (-> (ended-after now #(wallet-rpc/wait-for-transaction-receipt!
                               (wallet never (fn [] (js/Promise.resolve #js {:status "0x1"})))
                               "0xtx"))
            (.then (fn [outcome]
                     (is (= {:answer {:status "0x1"} :message nil :kind nil :seconds 16} outcome))
                     (ended-after now #(wallet-rpc/wait-for-transaction-receipt! (wallet never) "0xtx"))))
            (.then (fn [{:keys [seconds] :as outcome}]
                     (is (= {:answer nil
                             :message "Timed out waiting for deposit confirmation."
                             :kind :receipt-timeout}
                            (dissoc outcome :seconds)))
                     (is (< 119 seconds 140))))))))))

(deftest a-quote-that-does-not-come-is-not-waited-for-for-ever-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok]}
      (fn [{:keys [now]}]
        (let [request {:from-address exchange/owner-address
                       :amount-units (js/BigInt 1000000)
                       :to-token-address "0x1"
                       :from-token-address "0x2"
                       :input-token-address "0x2"
                       :output-token-address "0x1"
                       :from-chain-id 1
                       :to-chain-id 42161
                       :origin-chain-id 1
                       :destination-chain-id 42161
                       :base-url "https://across.example"}]
          (exchange/in-order
           (fn [[label ask! message fetch]]
             (set! (.-fetch js/globalThis) fetch)
             (.then (ended-after now #(ask! request))
                    (fn [outcome]
                      (testing label
                        (is (= {:answer nil :message message :kind nil :seconds 20} outcome))))))
           (for [[label ask! message] [["LiFi" route-clients/fetch-lifi-quote!
                                        "LiFi did not answer the quote request"]
                                       ["Across" route-clients/fetch-across-approval!
                                        "Across did not answer the approval request"]]
                 [part fetch] [["no answer" never]
                               ["an answer without its text"
                                (fn [& _] (js/Promise.resolve #js {:ok true :json never}))]]]
             [(str label ", " part) ask! message fetch]))))))))
