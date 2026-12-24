(ns hyperopen.funding.application.deposit-once-test
  "Deposits that the wallet sends on Arbitrum: each one that was decided moves money once.
  Actions, effects, senders and the wait for the receipt are the real ones."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.funding.test-support.arbitrum-wallet :as wallet]
            [hyperopen.funding.test-support.clicks :as clicks]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]))

(def ^:private deposits
  "What the wallet is asked for before the first transaction that moves money, and what
  has moved in the end."
  {:deposit-usdc {:before [] :moved {:deposited "1000"}}
   :deposit-usdt {:before [:ok] :moved {:swapped "1000" :deposited "999"}}
   :deposit-usdh {:before [:ok] :moved {:deposited-usdh "1000"}}})

(defn- not-confirmed
  "What is said of the wallet's `n`th transaction while it has no receipt."
  [n]
  (str "Your deposit was sent, but it is not confirmed yet. Check your wallet before you deposit "
       "again. Transaction: " (wallet/tx-hash n)))

(def ^:private unclear
  (str "Your wallet reported a problem: Internal JSON-RPC error. The deposit may still have been "
       "sent. Check your wallet before you deposit again."))

(def ^:private no-hash
  "Your wallet did not say whether the deposit was sent. Check your wallet before you deposit again.")

(def ^:private not-finished
  (str "Your last deposit is not finished. Answer it in your wallet, or wait until it is "
       "confirmed. If your wallet shows nothing, reload this page."))

(def ^:private wallet-silent
  "Your wallet did not answer. Reload this page and try again.")

(def ^:private submitted
  [:success "Deposit submitted on Arbitrum."])

(defn- with-deposit
  "Runs `f` in front of the filled in dialog `id`."
  [id config f]
  (wallet/with-wallet (assoc config :state (dissoc clicks/funded-state :wallet))
    (fn [{:keys [store] :as world}]
      (f (merge world (clicks/open-filled! (clicks/user store) id))))))

(defn- run-each
  [f xs done]
  (-> (exchange/in-order f xs)
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(defn- form
  [user]
  (select-keys (clicks/modal user) [:open? :submitting? :error :amount-input]))

(deftest a-confirmed-deposit-closes-its-dialog-test
  (async done
    (run-each
     (fn [[id {:keys [moved]}]]
       (with-deposit id {:script [:ok]}
         (fn [{:keys [toasts dispatched] :as user}]
           (.then (clicks/submit! user id)
                  (fn [_]
                    (testing (name id)
                      (is (= moved (wallet/moved user)))
                      (is (false? (:open? (clicks/modal user))))
                      (is (= [submitted] @toasts))
                      (is (= [[:actions/load-user-data clicks/owner]] @dispatched))))))))
     deposits
     done)))

(deftest a-failed-look-for-the-receipt-is-repeated-test
  (async done
    (run-each
     (fn [[id {:keys [moved]}]]
       (with-deposit id {:script [:ok] :failing-polls 5}
         (fn [{:keys [toasts] :as user}]
           (.then (clicks/submit! user id)
                  (fn [_]
                    (testing (name id)
                      (is (= moved (wallet/moved user)))
                      (is (= [submitted] @toasts))))))))
     deposits
     done)))

(deftest a-deposit-that-may-have-been-sent-is-not-ready-to-be-sent-anew-test
  (async done
    (run-each
     (fn [[id [step message]]]
       (let [{:keys [before moved]} (get deposits id)]
         (with-deposit id {:script (conj before step :ok)}
           (fn [{:keys [toasts dispatched] :as user}]
             (-> (clicks/submit! user id)
                 (.then (fn [_]
                          (testing [id step]
                            (is (= {:open? true :submitting? false :error message :amount-input ""}
                                   (form user)))
                            (is (= [[:error message]] @toasts))
                            (is (= [[:actions/load-user-data clicks/owner]] @dispatched)
                                "the account is read again"))
                          (clicks/submit! user id)))
                 (.then (fn [_]
                          (testing [id step]
                            (is (= (inc (count before)) (wallet/asked user)))
                            (is (= moved (wallet/moved user)))))))))))
     (for [id [:deposit-usdc :deposit-usdh]
           :let [n (inc (count (:before (get deposits id))))]
           ending [[:slow (not-confirmed n)] [:sent-anyway unclear] [:no-hash no-hash]]]
       [id ending])
     done)))

(deftest a-deposit-without-a-clear-end-is-told-of-when-its-dialog-is-gone-test
  (async done
    (run-each
     (fn [[step message]]
       (with-deposit :deposit-usdc {:script [:held]}
         (fn [{:keys [toasts dispatched] :as user}]
           (let [sending (clicks/submit! user :deposit-usdc)
                 left (atom nil)]
             (-> (wallet/once-asked user 1)
                 (.then (fn [_]
                          (clicks/close! user)
                          (reset! left (clicks/modal user))
                          (wallet/answer! user step)
                          sending))
                 (.then (fn [_]
                          (testing step
                            (is (= @left (clicks/modal user)))
                            (is (= [(clicks/lasting-toast message)] @toasts))
                            (is (= [[:actions/load-user-data clicks/owner]] @dispatched))))))))))
     [[:slow (not-confirmed 1)] [:sent-anyway unclear] [:no-hash no-hash]]
     done)))

(deftest a-deposit-that-was-not-sent-keeps-its-form-test
  (async done
    (run-each
     (fn [[id [step reason]]]
       (let [{:keys [before moved]} (get deposits id)]
         (with-deposit id {:script (conj before step :ok)}
           (fn [{:keys [toasts] :as user}]
             (-> (clicks/submit! user id)
                 (.then (fn [_]
                          (testing [id step]
                            (is (= {:open? true
                                    :submitting? false
                                    :error (str "Deposit failed: " reason)
                                    :amount-input "1000"}
                                   (form user)))
                            (is (= {} (wallet/moved user))))
                          (clicks/submit! user id)))
                 (.then (fn [_]
                          (testing [id step]
                            (is (= moved (wallet/moved user)))
                            (is (= submitted (last @toasts)))))))))))
     (for [id (keys deposits)
           ending [[:rejected "Deposit transaction rejected in wallet."]
                   [:turned-down "The requested account has not been authorized."]
                   [:reverted "Deposit transaction reverted on-chain."]]]
       [id ending])
     done)))

(deftest a-wallet-that-stops-answering-holds-no-later-deposit-test
  (async done
    (run-each
     (fn [[id silent error]]
       (with-deposit id {:script [:ok] :silent [silent]}
         (fn [{:keys [store] :as user}]
           (.then (clicks/submit! user id)
                  (fn [_]
                    (testing [id silent]
                      (is (= {:submitting? false :error error}
                             (select-keys (form user) [:submitting? :error])))
                      (is (empty? (:account-requests @store)))))))))
     [[:deposit-usdc "eth_getTransactionReceipt" (not-confirmed 1)]
      [:deposit-usdc "eth_chainId" (str "Deposit failed: " wallet-silent)]
      [:deposit-usdt "eth_call" (str "Deposit failed: " wallet-silent)]
      [:deposit-usdt :quotes "Deposit failed: LiFi did not answer the quote request"]
      [:deposit-usdh :quotes "Deposit failed: Across did not answer the approval request"]]
     done)))

(deftest a-second-deposit-waits-for-the-first-one-test
  (async done
    (run-each
     (fn [[id {:keys [before moved]}]]
       (with-deposit id {:script (conj before :held :ok)}
         (fn [{:keys [toasts] :as user}]
           (let [asked (inc (count before))
                 sending (clicks/submit! user id)
                 opened-since (atom nil)]
             (-> (wallet/once-asked user asked)
                 (.then (fn [_]
                          (clicks/close! user)
                          (clicks/open-filled! user id)
                          (clicks/submit! user id)))
                 (.then (fn [_]
                          (testing (name id)
                            (is (= {:open? true
                                    :submitting? false
                                    :error not-finished
                                    :amount-input ""}
                                   (form user)))
                            (is (= asked (wallet/asked user))))
                          (reset! opened-since (clicks/modal user))
                          (wallet/answer! user :ok)
                          sending))
                 (.then (fn [_]
                          (testing (name id)
                            (is (= moved (wallet/moved user)))
                            (is (= @opened-since (clicks/modal user))
                                "the first answer does not touch the new dialog")
                            (is (= submitted (last @toasts)) "the first answer is still told"))
                          (clicks/submit! user id)))
                 (.then (fn [_]
                          (testing (name id)
                            (is (= moved (wallet/moved user))
                                "the refused deposit is not ready to be sent")))))))))
     deposits
     done)))

(def ^:private subaccount "0x5555555555555555555555555555555555555555")

(defn- select-subaccount
  [state]
  (assoc-in state [:account-context :subaccounts]
            {:selected-address subaccount
             :rows [{:name "Sub" :sub-account-user subaccount :master clicks/owner}]}))

(deftest the-wallet-that-is-busy-waits-not-the-other-one-test
  (async done
    (run-each
     (fn [[switch waits?]]
       (with-deposit :deposit-usdc {:script [:held :ok]}
         (fn [{:keys [store] :as user}]
           (let [sending (clicks/submit! user :deposit-usdc)]
             (-> (wallet/once-asked user 1)
                 (.then (fn [_]
                          (swap! store switch)
                          (clicks/open-filled! user :deposit-usdc)
                          (clicks/submit! user :deposit-usdc)))
                 (.then (fn [_]
                          (is (= (if waits? not-finished nil) (:error (clicks/modal user))))
                          (is (= (if waits? 1 2) (wallet/asked user)))
                          (wallet/answer! user :rejected)
                          sending)))))))
     [[select-subaccount true]
      [#(assoc-in % [:wallet :address] clicks/other-owner) false]]
     done)))

(deftest a-deposit-of-another-asset-waits-as-well-test
  (async done
    (run-each
     (fn [[first-id second-id]]
       (with-deposit first-id {:script (conj (:before (get deposits first-id)) :held :ok)}
         (fn [user]
           (let [asked (inc (count (:before (get deposits first-id))))
                 sending (clicks/submit! user first-id)]
             (-> (wallet/once-asked user asked)
                 (.then (fn [_]
                          (clicks/open-filled! user second-id)
                          (clicks/submit! user second-id)))
                 (.then (fn [_]
                          (testing [first-id second-id]
                            (is (= not-finished (:error (clicks/modal user))))
                            (is (= asked (wallet/asked user))))
                          (wallet/answer! user :rejected)
                          sending)))))))
     [[:deposit-usdc :deposit-usdt] [:deposit-usdt :deposit-usdc] [:deposit-usdh :deposit-usdt]]
     done)))

(deftest a-new-deposit-is-possible-whatever-became-of-the-last-one-test
  (async done
    (run-each
     (fn [[id step]]
       (let [{:keys [before]} (get deposits id)]
         (with-deposit id {:script (conj before step :ok)}
           (fn [{:keys [toasts] :as user}]
             (-> (clicks/submit! user id)
                 (.then (fn [_]
                          (clicks/open-filled! user id)
                          (clicks/submit! user id)))
                 (.then (fn [_]
                          (testing [id step]
                            (is (= submitted (last @toasts)))
                            (is (false? (:open? (clicks/modal user))))))))))))
     (for [id (keys deposits)
           step [:ok :rejected :reverted :slow :sent-anyway :error :no-hash]]
       [id step])
     done)))

(defn- deferred
  []
  (let [resolve* (atom nil)
        promise (js/Promise. (fn [resolve _] (reset! resolve* resolve)))]
    {:promise promise :resolve! #(@resolve* %)}))

(deftest a-deposit-address-is-shown-only-in-the-dialog-that-asked-for-it-test
  (async done
    (run-each
     (fn [[leave shown?]]
       (let [{:keys [promise resolve!]} (deferred)
             polls (atom 0)
             deps {:submit-hyperunit-address-request! (fn [& _] promise)
                   :request-hyperunit-operations! (fn [_]
                                                    (swap! polls inc)
                                                    (js/Promise. (fn [_ _])))}]
         (wallet/with-wallet {:script [:ok] :state (dissoc clicks/funded-state :wallet)}
           (fn [{:keys [store]}]
             (let [user (clicks/open-filled! (clicks/user store deps) :deposit-btc)
                   asking (clicks/submit! user :deposit-btc)]
               (leave user)
               (let [left (clicks/modal user)]
                 (resolve! {:status "ok" :keep-modal-open? true :asset "btc" :deposit-address "bc1qexample"})
                 (.then asking
                        (fn [_]
                          (is (= (when shown? "bc1qexample")
                                 (:deposit-generated-address (clicks/modal user))))
                          (is (= (if shown? 1 0) @polls (count @(:toasts user))))
                          (when-not shown?
                            (is (= left (clicks/modal user))))))))))))
     [[identity true]
      [clicks/close! false]
      [#(clicks/open-filled! % :deposit-btc) false]
      [#(clicks/open-filled! % :deposit-usdc) false]]
     done)))

(deftest a-deposit-address-can-be-asked-for-while-a-deposit-is-open-test
  (async done
    (run-each
     (fn [_]
       (with-deposit :deposit-usdc {:script [:held :ok]}
         (fn [{:keys [store] :as user}]
           (let [asked-for (atom 0)
                 other (clicks/user store {:submit-hyperunit-address-request!
                                           (fn [& _]
                                             (swap! asked-for inc)
                                             (js/Promise.resolve {:status "err" :error "Not now."}))})
                 sending (clicks/submit! user :deposit-usdc)]
             (-> (wallet/once-asked user 1)
                 (.then (fn [_]
                          (clicks/open-filled! other :deposit-btc)
                          (clicks/submit! other :deposit-btc)))
                 (.then (fn [_]
                          (is (= 1 @asked-for))
                          (is (= "Deposit failed: Not now." (:error (clicks/modal user))))
                          (clicks/open-filled! user :deposit-usdc)
                          (clicks/submit! user :deposit-usdc)))
                 (.then (fn [_]
                          (is (= 1 (wallet/asked user)) "the deposit is still noted")
                          (wallet/answer! user :rejected)
                          sending)))))))
     [nil]
     done)))

(deftest pressing-again-never-deposits-more-than-was-typed-test
  (async done
    (let [steps [:ok :rejected :reverted :slow :sent-anyway :error :no-hash]]
      (run-each
       (fn [[id script]]
         (with-deposit id {:script script}
           (fn [user]
             (-> (exchange/in-order (fn [_] (clicks/submit! user id)) (range 4))
                 (.then (fn [_]
                          (testing [id script]
                            (is (contains? #{{} (:moved (get deposits id))} (wallet/moved user))))))))))
       (for [id [:deposit-usdc :deposit-usdh]
             before steps
             deposit steps]
         [id [before deposit :ok]])
       done))))
