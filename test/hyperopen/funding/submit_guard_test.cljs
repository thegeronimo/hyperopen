(ns hyperopen.funding.submit-guard-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.test-support.clicks :as clicks]))

(defn- filled-state
  [id]
  @(:store (clicks/open-filled! (clicks/user (atom clicks/funded-state)) id)))

(deftest a-second-press-sends-nothing-while-the-first-is-under-way-test
  (doseq [[id {:keys [submit]}] clicks/dialogs]
    (testing (name id)
      (let [state (filled-state id)
            first-press (submit state)
            second-press (submit (clicks/after state first-press))]
        (is (= 1 (count (clicks/sending first-press))))
        (is (= [] second-press))))))

(deftest a-press-on-a-changed-form-does-not-free-the-request-under-way-test
  (doseq [id [:send :withdraw :withdraw-btc :deposit-usdc :transfer]
          :let [submit (get-in clicks/dialogs [id :submit])]]
    (testing (name id)
      (let [state (filled-state id)
            sending (clicks/after state (submit state))
            emptied (clicks/after sending
                                  (funding-actions/set-funding-modal-field sending
                                                                           [:amount-input]
                                                                           ""))
            pressed (clicks/after emptied (submit emptied))]
        (is (true? (get-in pressed [:funding-ui :modal :submitting?])))))))
