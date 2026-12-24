(ns hyperopen.strategies.application.inbox-model-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.actions-test :as at]
            [hyperopen.strategies.application.inbox-model :as inbox]
            [hyperopen.strategies.fixtures :as fx]))

(def saturday-11 (:saturday-11-00 fx/january))

(defn- sleeve-id [state] (first (keys (get-in state [:strategies :sleeves]))))

(defn- with-sleeve []
  (let [state (at/base-state)
        state (at/apply-effects state (actions/add-sleeve state :weekend-reversal saturday-11))]
    (assoc-in state [:strategies :sleeves (sleeve-id state) :armed?] true)))

(def entry-order {:cloid "c" :coin "xyz:A" :side :buy :size 1 :kind :entry :status :unknown :filled-size 0})

(defn- run [state attrs]
  (merge {:id "r1" :sleeve-id (sleeve-id state) :strategy-id :weekend-reversal :strategy-version 1
          :provenance :paper :state :holding :cycle-start-ms 1}
         attrs))

(deftest empty-inbox-test
  (let [model (inbox/inbox-model (with-sleeve))]
    (is (= {:open? false :entries [] :unread-count 0 :needs-action? false :lit? false} model))))

(deftest stored-entries-light-the-mailbox-until-read-test
  (let [state (with-sleeve)
        state (assoc-in state [:strategies :runs "r1"]
                        (run state {:attention [{:id "r1/late-exit/5" :kind :late-exit :at-ms 5 :message "late"}
                                                {:id "r1/missed-entry/9" :kind :missed-entry :at-ms 9 :message "missed"}]}))
        model (inbox/inbox-model state)]
    (is (= ["r1/missed-entry/9" "r1/late-exit/5"] (mapv :id (:entries model))) "newest first")
    (is (= [2 true false] [(:unread-count model) (:lit? model) (:needs-action? model)]))
    (is (= [[:actions/strategies-dismiss-attention (sleeve-id state) "r1/late-exit/5"]] (:dismiss-action (second (:entries model)))))
    (is (= "/strategies/weekend-reversal" (:href (first (:entries model)))))
    (testing "read marks on the sleeve"
      (let [read (assoc-in state [:strategies :sleeves (sleeve-id state) :attention-read-ids] #{"r1/late-exit/5" "r1/missed-entry/9"})
            model (inbox/inbox-model read)]
        (is (= [0 false] [(:unread-count model) (:lit? model)]))
        (is (every? :read? (:entries model)))))))

(deftest held-run-needs-action-test
  (let [state (with-sleeve)
        state (assoc-in state [:strategies :runs "r1"]
                        (run state {:held-step {:step-id :exit}
                                    :attention [{:id "r1/held-exit/5" :kind :held-exit :at-ms 5 :message "held"}]}))
        read (assoc-in state [:strategies :sleeves (sleeve-id state) :attention-read-ids] #{"r1/held-exit/5"})
        model (inbox/inbox-model read)
        entry (first (:entries model))]
    (is (= [1 true true] [(:unread-count model) (:lit? model) (:needs-action? model)]) "a read mark never silences a pending action")
    (is (= ["Confirm and close now" [[:actions/strategies-confirm-resume (sleeve-id state)]] nil]
           [(:action-label entry) (:action entry) (:dismiss-action entry)]))
    (testing "once confirmed the entry is history and can be read"
      (let [model (inbox/inbox-model (update-in read [:strategies :runs "r1"] dissoc :held-step))]
        (is (= [0 false false] [(:unread-count model) (:lit? model) (:needs-action? model)]))))))

(deftest derived-items-test
  (let [state (with-sleeve)]
    (testing "refused closes"
      (let [state (assoc-in state [:strategies :runs "r1"]
                            (run state {:state :exit-submitted :runner-health :send-refused :runner-note "exit: refused (agent/locked)"
                                        :step-log [{:step-id :exit :at-ms 7 :outcome :closing}]}))
            entry (first (:entries (inbox/inbox-model state)))]
        (is (= [:closes-refused true "Retry now" [[:actions/strategies-tick]]]
               [(:kind entry) (:needs-action? entry) (:action-label entry) (:action entry)]))
        (is (re-find #"agent/locked" (:message entry)))))
    (testing "flatten exhausted"
      (let [state (assoc-in state [:strategies :runs "r1"]
                            (run state {:state :holding :flatten-requested-at-ms 1 :flatten-requested? false :flatten-passes 5
                                        :attention [{:id "r1/flatten-exhausted/9" :kind :flatten-exhausted :at-ms 9 :message "stopped"}]}))
            model (inbox/inbox-model state)]
        (is (= 1 (count (:entries model))) "the stored entry carries the action, no derived twin")
        (is (= [[:actions/strategies-flatten (sleeve-id state)]] (:action (first (:entries model)))))))
    (testing "a run already ended keeps no pending action, even with the hold still on it"
      (let [state (assoc-in state [:strategies :runs "r1"]
                            (run state {:state :aborted :held-step {:step-id :exit}
                                        :attention [{:id "r1/held-exit/5" :kind :held-exit :at-ms 5 :message "held"}]}))
            model (inbox/inbox-model state)]
        (is (false? (:needs-action? model)))
        (is (some? (:dismiss-action (first (:entries model)))))))
    (testing "a paused sleeve holding positions needs the user"
      (let [state (-> (assoc-in state [:strategies :runs "r1"] (run state {:state :holding}))
                      (assoc-in [:strategies :sleeves (sleeve-id state) :armed?] false))
            entry (first (:entries (inbox/inbox-model state)))]
        (is (= [:paused-open "Flatten" [[:actions/strategies-flatten (sleeve-id state)]]]
               [(:kind entry) (:action-label entry) (:action entry)]))
        (is (false? (:lit? (inbox/inbox-model (assoc-in state [:strategies :sleeves (sleeve-id state) :armed?] true)))))
        (is (not (re-find #"Flatten closes" (:message entry))) "a paper run closes nothing on the account")))
    (testing "a paused live run counts only while it may hold something"
      (let [shown (fn [attrs]
                    (-> (assoc-in state [:strategies :runs "r1"] (run state (merge {:provenance :live :orders {"c" entry-order}} attrs)))
                        (assoc-in [:strategies :sleeves (sleeve-id state) :armed?] false)
                        inbox/inbox-model :entries first))]
        (is (= :paused-open (:kind (shown {}))))
        (is (re-find #"Flatten closes every position in the strategy's markets and cancels every working order on the dex\." (:message (shown {}))))
        (is (= :paused-open (:kind (shown {:state :entering}))) "also while the entry is under way")
        (is (nil? (shown {:orders {}})) "nothing was sent")
        (is (nil? (shown {:orders {"c" (assoc entry-order :status :rejected)}})) "nothing was filled")
        (is (nil? (shown {:state :flat})))
        (is (nil? (shown {:state :aborted})))))
    (testing "replay runs never write here"
      (let [state (assoc-in state [:strategies :runs "r1"]
                            (run state {:provenance :replay :attention [{:id "x" :kind :late-exit :at-ms 1 :message "m"}]}))]
        (is (false? (:lit? (inbox/inbox-model state))))))))

(deftest entries-name-the-account-of-their-run-test
  (let [account {:address at/sub-address :kind :subaccount :vault-address at/sub-address}
        state (with-sleeve)
        state (-> state
                  (assoc-in [:strategies :runs "r1"]
                            (run state {:account account :provenance :live :orders {"c" entry-order}
                                        :attention [{:id "r1/late-exit/5" :kind :late-exit :at-ms 5 :message "late"}]}))
                  (assoc-in [:strategies :sleeves (sleeve-id state) :armed?] false))]
    (is (= #{"Weekend · paper"} (set (map :sleeve-label (:entries (inbox/inbox-model state)))))
        "the stored entry and the one derived for a paused sleeve")))
