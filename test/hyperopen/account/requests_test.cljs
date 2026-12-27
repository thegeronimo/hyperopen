(ns hyperopen.account.requests-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.account.requests :as requests]))

(def ^:private owner "0x1111111111111111111111111111111111111111")
(def ^:private other-owner "0x2222222222222222222222222222222222222222")
(def ^:private subaccount "0x5555555555555555555555555555555555555555")

(defn- state-of
  [address selected]
  {:wallet {:address address}
   :account-context {:subaccounts {:selected-address selected
                                   :rows [{:sub-account-user subaccount :master owner}]}}})

(def ^:private main (state-of owner nil))

(defn- with-notes-of
  [state other]
  (assoc state :account-requests (:account-requests other)))

(deftest a-note-counts-for-the-account-that-the-request-acts-for-test
  (let [subaccount-selected (state-of owner subaccount)]
    (doseq [[kind of-the-main-account?] {:order false
                                         :tpsl false
                                         :margin false
                                         :outcome-merge false
                                         :borrow-lend false
                                         :repay false
                                         :optimizer-run false
                                         :optimizer-vault-funding false
                                         :create-subaccount true
                                         :rename-subaccount true
                                         :set-referrer true
                                         :register-referrer true
                                         :claim-referral-rewards true
                                         :funding-deposit true
                                         :subaccount-transfer true
                                         :vault-transfer true}
            [from to] [[main subaccount-selected] [subaccount-selected main]]]
      (testing kind
        (let [noted (requests/begin from kind :subject {:token 1 :since-ms 7})]
          (is (requests/under-way? noted kind :subject))
          (is (= 7 (requests/under-way-since-ms noted kind :subject)))
          (is (= of-the-main-account?
                 (requests/under-way? (with-notes-of to noted) kind :subject)))
          (is (not (requests/under-way? (with-notes-of (state-of other-owner nil) noted)
                                        kind :subject)))
          (is (not (requests/under-way? noted kind :other-subject)))
          (is (not (requests/under-way? (requests/finish noted 1) kind :subject))))))))

(deftest an-answer-ends-only-the-request-it-belongs-to-test
  (let [two-requests (-> main
                         (requests/begin :order :btc {:token 1 :since-ms 7 :typed-in "one"})
                         (requests/begin :order :eth {:token 2 :since-ms 8 :typed-in "two"}))
        verdicts (fn [state]
                   [(requests/verdict state {:kind :order :subject :btc :typed-in "one"} 100)
                    (requests/verdict state {:kind :order :subject :eth :typed-in "two"} 100)])]
    (is (= [:under-way :under-way] (verdicts two-requests)))
    (doseq [[title end expected] [["answered" #(requests/note-answer % 1 90 true) :same-press]
                                  ["not confirmed" #(requests/leave-unconfirmed % 1) :unconfirmed]
                                  ["over" #(requests/finish % 1) nil]]]
      (testing title
        (is (= [expected :under-way] (verdicts (end two-requests))))))))

(deftest a-click-on-something-else-is-a-press-of-its-own-test
  (let [asked-for (fn [state typed-in now-ms]
                    (requests/verdict state {:kind :order :subject :btc :typed-in typed-in} now-ms))
        sent (requests/begin main :order :btc {:token 1 :since-ms 7 :typed-in "one"})
        answered (requests/note-answer sent 1 1000 true)
        unclear (requests/leave-unconfirmed sent 1)
        asked (assoc unclear :account-requests
                     (requests/notes-after-asking unclear :order :btc 1000))]
    (is (= [:under-way :under-way] (map #(asked-for sent % 1100) ["one" "two"])))
    (is (= [:same-press nil] (map #(asked-for answered % 1100) ["one" "two"])))
    (is (= [nil nil] (map #(asked-for answered % 1500) ["one" "two"])))
    (is (= [:unconfirmed :unconfirmed] (map #(asked-for unclear % 1100) ["one" "two"])))
    (is (= [:same-press :same-press] (map #(asked-for asked % 1100) ["one" "two"]))
        "Nobody has read the question that soon, whatever the form says.")))

(deftest a-dialog-keeps-the-first-account-it-was-used-with-test
  (let [no-wallet (state-of nil nil)
        opened (requests/opened-for-this-account no-wallet {:open? true})
        used (requests/opened-for-this-account main opened)]
    (is (= {:open? true} opened))
    (is (= {:owner owner :vault nil} (:charged-account used)))
    (is (= used (requests/opened-for-this-account (state-of other-owner nil) used)))
    (is (= {:owner owner :vault subaccount}
           (:charged-account (requests/opened-for-this-account (state-of owner subaccount) opened))))))

(deftest a-dialog-is-refused-under-every-other-account-test
  (let [dialog (requests/opened-for-this-account main {:open? true})
        of-the-wallet (requests/for-this-wallet dialog)
        others {"another wallet" (state-of other-owner nil)
                "no wallet" (state-of nil nil)
                "a subaccount" (state-of owner subaccount)}
        refused-under (fn [dialog]
                        (set (keep (fn [[label state]]
                                     (when (requests/dialog-refusal state dialog) label))
                                   others)))]
    (is (= {:owner owner} (:charged-account of-the-wallet)))
    (is (= #{"another wallet" "no wallet" "a subaccount"} (refused-under dialog)))
    (is (= #{"another wallet" "no wallet"} (refused-under of-the-wallet)))
    (is (= #{} (refused-under {:open? true})) "It belongs to nobody yet.")
    (is (nil? (requests/dialog-refusal main dialog)))
    (is (nil? (requests/dialog-refusal main of-the-wallet)))
    (is (= {:open? true} (requests/for-this-wallet {:open? true})))))
