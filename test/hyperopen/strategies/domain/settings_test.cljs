(ns hyperopen.strategies.domain.settings-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.domain.settings :as settings]))

(def main {:address "0xa" :kind :main :vault-address nil})
(def sub {:address "0xb" :kind :subaccount :vault-address "0xb"})

(def sleeve
  {:id "s" :armed? true :allocated-usd 5000 :account main
   :parameters {:leverage 1 :excluded-coins []} :review-rule {:min-runs 3}})

(deftest changes-name-only-what-differs-test
  (let [other (assoc sleeve :id "t")
        before {"s" sleeve "t" other}
        paused (assoc sleeve :armed? false)]
    (is (= {:sleeves {"s" paused} :before {"s" sleeve}} (settings/changes before (assoc before "s" paused))))
    (is (= {:sleeves {"u" (assoc sleeve :id "u")}} (settings/changes before (assoc before "u" (assoc sleeve :id "u")))))
    (is (= {:sleeves {} :removed ["t"]} (settings/changes before (dissoc before "t"))))
    (is (= {:sleeves {}} (settings/changes before before)))))

(deftest a-change-joins-what-is-stored-test
  (let [join (fn [stored after] (settings/with-changes stored sleeve after))
        stored (assoc sleeve :armed? false :account sub :parameters {:leverage 2 :excluded-coins ["xyz:A"]})]
    (is (= stored (join stored sleeve)) "without a change nothing moves")
    (is (= (assoc stored :allocated-usd 7000) (join stored (assoc sleeve :allocated-usd 7000))))
    (is (= (assoc stored :attention-read-ids #{"x"}) (join stored (assoc sleeve :attention-read-ids #{"x"}))))
    (is (= {:leverage 3 :excluded-coins ["xyz:A"]} (:parameters (join stored (assoc-in sleeve [:parameters :leverage] 3))))
        "one parameter does not carry the others along")
    (is (= {:min-runs 3 :max-shortfall-bps 9} (:review-rule (join stored (assoc-in sleeve [:review-rule :max-shortfall-bps] 9)))))
    (is (= {} (:review-rule (join stored (update sleeve :review-rule dissoc :min-runs)))) "a field that was cleared is cleared")
    (is (= {:min-runs 4} (:review-rule (join (dissoc stored :review-rule) (assoc sleeve :review-rule {:min-runs 4})))))
    (testing "an account is never put together from two"
      (let [third {:address "0xc" :kind :subaccount :vault-address "0xc"}]
        (is (= third (:account (settings/with-changes sleeve (assoc sleeve :account sub) (assoc sleeve :account third)))))))))

(deftest stored-settings-decide-about-an-entry-test
  (let [live (assoc sleeve :mode :live)]
    (is (nil? (settings/entry-refusal live)))
    (is (= :sleeve/paused (settings/entry-refusal (assoc live :armed? false))))
    (is (= :sleeve/paused (settings/entry-refusal (assoc live :allocated-usd 0))) "without capital it does not run either")
    (is (= :sleeve/paper (settings/entry-refusal (assoc live :mode :paper))))
    (is (= :sleeve/missing (settings/entry-refusal nil))))
  (let [run {:account main}]
    (is (nil? (settings/approval-refusal sleeve run)))
    (is (nil? (settings/approval-refusal (assoc-in sleeve [:account :address] "0xA") run)) "the case of an address does not matter")
    (is (= :sleeve/account-changed (settings/approval-refusal (assoc sleeve :account sub) run)))
    (is (= :sleeve/missing (settings/approval-refusal nil run)))))
