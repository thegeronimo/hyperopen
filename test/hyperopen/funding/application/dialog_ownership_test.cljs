(ns hyperopen.funding.application.dialog-ownership-test
  "A funding dialog that was closed and opened again while its request was on the way.
  Actions, effects and sender are the real ones."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.test-support.arbitrum-wallet :as wallet]
            [hyperopen.funding.test-support.clicks :as clicks]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]))

(def ^:private still-being-sent
  "This is still being sent. Wait for the answer.")

(def ^:private sent-already
  "The same request was sent already. This one was not sent.")

(def ^:private no-answer
  "No clear answer from the exchange. This may have gone through. Check your account before sending it again.")

(def ^:private protocol-address
  "0x4444444444444444444444444444444444444444")

(def ^:private deps
  {:submit-hyperunit-send-asset-withdraw-request-fn
   (fn [store address {:keys [amount token]} submit-send-asset!]
     (-> (submit-send-asset! store address {:type "sendAsset"
                                            :destination protocol-address
                                            :sourceDex "spot"
                                            :destinationDex "spot"
                                            :token token
                                            :amount amount
                                            :fromSubAccount ""})
         (.then #(assoc % :keep-modal-open? true :asset "btc" :protocol-address protocol-address))))
   :request-hyperunit-operations! (fn [_] (js/Promise. (fn [_ _])))
   :request-hyperunit-withdrawal-queue! (fn [_] (js/Promise. (fn [_ _])))})

(def ^:private wallet-signed
  [:send :transfer :withdraw :withdraw-btc])

(defn- with-dialog
  [id script f]
  (exchange/with-exchange
    {:script script
     :state (dissoc clicks/funded-state :wallet)}
    (fn [{:keys [store] :as world}]
      (f (merge world (clicks/open-filled! (clicks/user store deps) id))))))

(defn- run-each
  [f xs done]
  (-> (exchange/in-order f xs)
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(defn- on-its-way
  "Resolves as soon as something was posted."
  [posts]
  (js/Promise.
   (fn [resolve _reject]
     (letfn [(look []
               (if (seq @posts)
                 (resolve nil)
                 (js/setImmediate look)))]
       (look)))))

(deftest a-reopened-dialog-does-not-send-what-is-on-its-way-test
  (async done
    (run-each
     (fn [id]
       (with-dialog id [:silent]
         (fn [{:keys [posts carried-out signatures] :as user}]
           (let [sending (clicks/submit! user id)]
             (-> (on-its-way posts)
                 (.then (fn [_]
                          (clicks/close! user)
                          (clicks/open-filled! user id)
                          (clicks/submit! user id)))
                 (.then (fn [_]
                          (testing (name id)
                            (is (= still-being-sent (:error (clicks/modal user))))
                            (is (= "" (:amount-input (clicks/modal user))))
                            (is (false? (:submitting? (clicks/modal user)))))
                          sending))
                 (.then (fn [_]
                          (testing (name id)
                            (is (= 1 (count @signatures)))
                            (is (= 1 (count @carried-out)))
                            (is (= still-being-sent (:error (clicks/modal user)))
                                "the first answer does not touch the new dialog")))))))))
     wallet-signed
     done)))

(deftest a-reopened-dialog-sends-once-while-the-wallet-is-asked-test
  (async done
    (run-each
     (fn [id]
       (with-dialog id [:ok]
         (fn [{:keys [carried-out] :as user}]
           (let [sending (clicks/submit! user id)]
             (clicks/close! user)
             (clicks/open-filled! user id)
             (-> (js/Promise.all #js [sending (clicks/submit! user id)])
                 (.then (fn [_]
                          (testing (name id)
                            (is (= 1 (count @carried-out)))
                            (is (true? (:open? (clicks/modal user))))
                            (is (= sent-already (:error (clicks/modal user))))
                            (is (= "" (:amount-input (clicks/modal user))))
                            (is (false? (:submitting? (clicks/modal user))))))))))))
     wallet-signed
     done)))

(deftest an-answer-leaves-a-dialog-opened-since-alone-test
  (async done
    (run-each
     (fn [[id script]]
       (with-dialog id script
         (fn [{:keys [toasts] :as user}]
           (let [sending (clicks/submit! user id)]
             (clicks/close! user)
             (clicks/open-filled! user id)
             (let [opened-since (clicks/modal user)]
               (-> sending
                   (.then (fn [_]
                            (testing [id script]
                              (is (= opened-since (clicks/modal user)))
                              (is (= 1 (count @toasts)) "the answer is still told")
                              (when (= [:lost] script)
                                (is (= [(clicks/lasting-toast no-answer)] @toasts))))))))))))
     (for [id wallet-signed
           script [[:ok] [:refused] [:lost]]]
       [id script])
     done)))

(deftest a-closed-dialog-stays-closed-when-its-answer-arrives-test
  (async done
    (run-each
     (fn [[id script]]
       (with-dialog id script
         (fn [user]
           (let [sending (clicks/submit! user id)]
             (clicks/close! user)
             (let [closed (clicks/modal user)]
               (-> sending
                   (.then (fn [_]
                            (testing [id script]
                              (is (= closed (clicks/modal user))))))))))))
     (for [id wallet-signed
           script [[:ok] [:refused] [:lost]]]
       [id script])
     done)))

(def ^:private with-ether
  (-> (dissoc clicks/funded-state :wallet)
      (update-in [:spot :meta :tokens] conj
                 {:name "UETH" :index 221 :tokenId "0xe1edd30daaf5caac3fe63569e24748da"})
      (update-in [:spot :clearinghouse-state :balances] conj
                 {:coin "UETH" :token 221 :available "10" :total "10" :hold "0"})))

(deftest an-answer-leaves-the-form-of-another-asset-alone-test
  (async done
    (run-each
     (fn [step]
       (exchange/with-exchange
         {:script [step] :state with-ether}
         (fn [{:keys [store]}]
           (let [user (clicks/open-filled! (clicks/user store deps) :withdraw-btc)
                 sending (clicks/submit! user :withdraw-btc)]
             (doseq [change [funding-actions/return-to-funding-withdraw-asset-select
                             #(funding-actions/select-funding-withdraw-asset % :eth)
                             #(funding-actions/enter-funding-withdraw-amount % "3")]]
               (clicks/click! user change))
             (let [filled-in (clicks/modal user)]
               (is (false? (:submitting? filled-in)))
               (.then sending
                      (fn [_]
                        (testing (name step)
                          (is (= filled-in (clicks/modal user)))
                          (is (= 1 (count @(:toasts user))) "the answer is still told")))))))))
     [:ok :refused :lost]
     done)))

(deftest a-deposit-ends-without-touching-the-form-of-another-asset-test
  (async done
    (run-each
     (fn [step]
       (wallet/with-wallet {:script [:held] :state (dissoc clicks/funded-state :wallet)}
         (fn [{:keys [store] :as world}]
           (let [user (merge world (clicks/open-filled! (clicks/user store deps) :deposit-usdc))
                 depositing (clicks/submit! user :deposit-usdc)]
             (-> (wallet/once-asked user 1)
                 (.then (fn [_]
                          (clicks/click! user funding-actions/return-to-funding-deposit-asset-select)
                          (clicks/click! user #(funding-actions/select-funding-deposit-asset % :btc))
                          (let [shown (clicks/modal user)]
                            (wallet/answer! user step)
                            (.then depositing
                                   (fn [_]
                                     (testing (name step)
                                       (is (= shown (clicks/modal user)))
                                       (is (= 1 (count @(:toasts user)))))))))))))))
     [:ok :rejected :error]
     done)))
