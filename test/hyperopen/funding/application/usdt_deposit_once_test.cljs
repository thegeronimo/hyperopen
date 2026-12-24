(ns hyperopen.funding.application.usdt-deposit-once-test
  "A USDT deposit is swapped to USDC first and the USDC deposited after that. Whatever
  happens on the way, neither is done twice. Actions, effects, senders and the wait for
  the receipts are the real ones.

  The wallet is asked for the approval, the swap and the deposit, in this order."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.test-support.arbitrum-wallet :as wallet]
            [hyperopen.funding.test-support.clicks :as clicks]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]))

(def ^:private all-done
  {:swapped "1000" :deposited "999"})

(def ^:private only-swapped
  {:swapped "1000"})

(def ^:private after-the-swap
  "Nothing was deposited. Check your wallet. If the swap went through, deposit the USDC.")

(def ^:private before-depositing-again
  "Check your wallet before you deposit again.")

(defn- transaction-text
  [n]
  (str " Transaction: " (wallet/tx-hash n)))

(defn- with-usdt-deposit
  [config f]
  (wallet/with-wallet (assoc config :state (dissoc clicks/funded-state :wallet))
    (fn [{:keys [store] :as world}]
      (f (merge world (clicks/open-filled! (clicks/user store) :deposit-usdt))))))

(defn- press!
  [user]
  (clicks/submit! user :deposit-usdt))

(defn- run-each
  [f xs done]
  (-> (exchange/in-order f xs)
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(defn- form
  [user]
  (select-keys (clicks/modal user)
               [:open? :submitting? :error :deposit-step :deposit-selected-asset-key :amount-input]))

(defn- form-of
  [asset-key amount error]
  {:open? true
   :submitting? false
   :error error
   :deposit-step :amount-entry
   :deposit-selected-asset-key asset-key
   :amount-input amount})

(deftest after-the-swap-only-the-deposit-is-done-again-test
  (async done
    (run-each
     (fn [[step reason]]
       (with-usdt-deposit {:script [:ok :ok step :ok]}
         (fn [{:keys [toasts] :as user}]
           (let [message (str "The swap to USDC is done, but the deposit is not: " reason
                              " 999 USDC is in your wallet. You can deposit it as USDC.")]
             (-> (press! user)
                 (.then (fn [_]
                          (testing step
                            (is (= only-swapped (wallet/moved user)))
                            (is (= (form-of :usdc "999" message) (form user)))
                            (is (= [[:error message]] @toasts)))
                          (press! user)))
                 (.then (fn [_]
                          (testing step
                            (is (= all-done (wallet/moved user)))
                            (is (false? (:open? (clicks/modal user))))))))))))
     [[:rejected "Deposit transaction rejected in wallet."]
      [:reverted "Deposit transaction reverted on-chain."]]
     done)))

(deftest usdc-that-the-bridge-does-not-credit-stays-in-the-wallet-test
  (async done
    (run-each
     (fn [[amount swap-keeps received deposited]]
       (with-usdt-deposit {:script [:ok] :swap-keeps swap-keeps}
         (fn [user]
           (clicks/click! user #(funding-actions/enter-funding-deposit-amount % amount))
           (.then (press! user)
                  (fn [_]
                    (testing [amount swap-keeps]
                      (is (= deposited (:deposited (wallet/moved user))))
                      (if deposited
                        (is (false? (:open? (clicks/modal user))))
                        (is (= (form-of :usdc received
                                        (str "The swap to USDC is done, but it brought only " received
                                             " USDC. Hyperliquid does not credit deposits under 5 USDC, "
                                             "so nothing was deposited. The USDC is in your wallet."))
                               (form user))))))))))
     [["5.1" 980 "4.998" nil]
      ["6.249999" 800 "4.999999" nil]
      ["6.25" 800 "5" "5"]
      ["5.1" 995 "5.0745" "5.0745"]]
     done)))

(deftest the-smallest-usdt-deposit-can-be-deposited-after-the-swap-test
  (async done
    (run-each
     (fn [[amount refusal]]
       (with-usdt-deposit {:script [:ok] :swap-keeps 995}
         (fn [user]
           (clicks/click! user #(funding-actions/enter-funding-deposit-amount % amount))
           (.then (press! user)
                  (fn [_]
                    (testing amount
                      (is (= refusal (:error (clicks/modal user))))
                      (is (= (nil? refusal) (some? (:deposited (wallet/moved user)))))))))))
     [["5" "Minimum deposit is 5.1 USDT."]
      ["5.099999" "Minimum deposit is 5.1 USDT."]
      ["5.1" nil]]
     done)))

(deftest the-form-offers-only-amounts-that-can-be-deposited-test
  (doseq [[id offered] {:deposit-usdt [5.1 1000 10000 100000]
                        :deposit-usdc [5 1000 10000 100000]}
          :let [user (clicks/open-filled! (clicks/user (atom clicks/funded-state)) id)
                amount #(get-in (funding-actions/funding-modal-view-model @(:store user))
                                [:deposit :amount])]]
    (testing id
      (is (= offered (:quick-amounts (amount))))
      (is (= (first offered) (:minimum-value (amount))))
      (clicks/click! user funding-actions/set-funding-deposit-amount-to-minimum)
      (is (= (str (first offered)) (str (js/parseFloat (:value (amount)))))))))

(deftest usdc-that-was-in-the-wallet-before-is-not-deposited-test
  (async done
    (run-each
     (fn [answer]
       (with-usdt-deposit {:script [:ok] :odd-answers [answer]}
         (fn [user]
           (-> (press! user)
               (.then (fn [_]
                        (testing (pr-str answer)
                          (is (= {} (wallet/moved user)) "nothing is swapped while the balance is unknown")
                          (is (= (form-of :usdt "1000"
                                          (str "Deposit failed: Your wallet did not tell your balance. "
                                               "Try again in a moment."))
                                 (form user))))
                        (press! user)))
               (.then (fn [_]
                        (testing (pr-str answer)
                          (is (= all-done (wallet/moved user))))))))))
     ["0x" nil "" "balance"]
     done)))

(deftest a-deposit-after-the-swap-may-have-been-sent-test
  (async done
    (run-each
     (fn [[step what-happened transaction]]
       (with-usdt-deposit {:script [:ok :ok step :ok]}
         (fn [{:keys [dispatched] :as user}]
           (-> (press! user)
               (.then (fn [_]
                        (testing step
                          (is (= (form-of :usdc "" (str "The swap to USDC is done. " what-happened " "
                                                        before-depositing-again transaction))
                                 (form user)))
                          (is (= [[:actions/load-user-data clicks/owner]] @dispatched)))
                        (press! user)))
               (.then (fn [_]
                        (testing step
                          (is (= 3 (wallet/asked user)))
                          (is (= all-done (wallet/moved user))))))))))
     [[:slow "Your deposit was sent, but it is not confirmed yet." (transaction-text 3)]
      [:sent-anyway (str "Your wallet reported a problem: Internal JSON-RPC error. "
                         "The deposit may still have been sent.")]
      [:no-hash "Your wallet did not say whether the deposit was sent."]]
     done)))

(deftest a-swap-without-a-clear-answer-is-not-ready-to-be-done-again-test
  (async done
    (run-each
     (fn [[step what-happened transaction]]
       (with-usdt-deposit {:script [:ok step :ok]}
         (fn [user]
           (-> (press! user)
               (.then (fn [_]
                        (testing step
                          (is (= (form-of :usdt "" (str what-happened " " after-the-swap transaction))
                                 (form user))))
                        (press! user)))
               (.then (fn [_]
                        (testing step
                          (is (= 2 (wallet/asked user)))
                          (is (= only-swapped (wallet/moved user))))))))))
     [[:slow "Your swap to USDC was sent, but it is not confirmed yet." (transaction-text 2)]
      [:sent-anyway (str "Your wallet reported a problem: Internal JSON-RPC error. "
                         "The swap to USDC may still have been sent.")]
      [:no-hash "Your wallet did not say whether the swap to USDC was sent."]]
     done)))

(deftest the-usdc-of-the-swap-may-show-late-test
  (async done
    (run-each
     (fn [reads]
       (with-usdt-deposit (assoc reads :script [:ok])
         (fn [{:keys [toasts] :as user}]
           (.then (press! user)
                  (fn [_]
                    (testing reads
                      (is (= all-done (wallet/moved user)))
                      (is (= [[:success "Deposit submitted on Arbitrum."]] @toasts))))))))
     [{:old-reads 3} {:failing-reads 3} {:failing-reads 1 :old-reads 2}]
     done)))

(deftest a-swap-is-not-done-again-when-its-usdc-does-not-show-test
  (async done
    (run-each
     (fn [reads]
       (with-usdt-deposit (assoc reads :script [:ok])
         (fn [user]
           (-> (press! user)
               (.then (fn [_]
                        (testing reads
                          (is (= (form-of :usdc "" (str "The swap to USDC is done, but your wallet does not "
                                                        "show the USDC yet. Check your wallet, then deposit "
                                                        "the USDC."))
                                 (form user))))
                        (press! user)))
               (.then (fn [_]
                        (testing reads
                          (is (= only-swapped (wallet/moved user))))))))))
     [{:old-reads 1000} {:failing-reads 1000}]
     done)))

(deftest an-approval-without-a-receipt-moves-nothing-test
  (async done
    (run-each
     (fn [step]
       (with-usdt-deposit {:script [step :ok]}
         (fn [user]
           (-> (press! user)
               (.then (fn [_]
                        (testing step
                          (is (= {} (wallet/moved user)))
                          (is (= (form-of :usdt "1000" (str "Deposit failed: The approval is not confirmed "
                                                            "yet. Try again in a moment."))
                                 (form user))))
                        (press! user)))
               (.then (fn [_]
                        (testing step
                          (is (= all-done (wallet/moved user))))))))))
     [:slow :no-hash]
     done)))

(deftest the-usdc-of-a-swap-is-told-of-when-the-dialog-is-gone-test
  (async done
    (run-each
     (fn [reopen?]
       (with-usdt-deposit {:script [:ok :ok :held]}
         (fn [{:keys [toasts] :as user}]
           (let [sending (press! user)
                 left (atom nil)]
             (-> (wallet/once-asked user 3)
                 (.then (fn [_]
                          (clicks/close! user)
                          (when reopen? (clicks/open-filled! user :deposit-usdt))
                          (reset! left (clicks/modal user))
                          (wallet/answer! user :rejected)
                          sending))
                 (.then (fn [_]
                          (testing {:reopen? reopen?}
                            (is (= @left (clicks/modal user)))
                            (is (= [(clicks/lasting-toast
                                     (str "The swap to USDC is done, but the deposit is not: Deposit "
                                          "transaction rejected in wallet. 999 USDC is in your wallet. "
                                          "You can deposit it as USDC."))]
                                   @toasts))))))))))
     [false true]
     done)))

(defn- at-most?
  [limits moved]
  (and (every? limits (keys moved))
       (every? (fn [[what amount]] (<= (js/parseFloat amount) (js/parseFloat (limits what))))
               moved)))

(deftest pressing-again-never-moves-more-than-was-typed-test
  (async done
    (let [steps [:ok :rejected :reverted :slow :sent-anyway :error :no-hash]]
      (run-each
       (fn [script]
         (with-usdt-deposit {:script script}
           (fn [user]
             (-> (exchange/in-order (fn [_] (press! user)) (range 4))
                 (.then (fn [_]
                          (testing script
                            (is (at-most? all-done (wallet/moved user))
                                (pr-str (wallet/moved user))))))))))
       (concat (for [swap steps
                     deposit steps
                     again [:ok :sent-anyway]]
                 [:ok swap deposit again :ok])
               (for [approval steps]
                 [approval :ok]))
       done))))
