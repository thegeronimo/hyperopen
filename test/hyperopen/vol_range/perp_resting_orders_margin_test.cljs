(ns hyperopen.vol-range.perp-resting-orders-margin-test
  "On a perp, resting orders close the position before new ones do, so a
   ladder or a repair is admitted only when the quantity it would add past the
   position, priced at its own rungs, fits the margin: in the planner, the
   repair review and the final guard alike."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.vol-range.application.planner :as planner]
            [hyperopen.vol-range.application.repair-plan :as repair-plan]
            [hyperopen.vol-range.application.snapshots :as snapshots]
            [hyperopen.vol-range.domain.fees :as vr-fees]
            [hyperopen.vol-range.fixtures :as fx]))

(def ^:private coin "xyz:NVDA")

(def ^:private perp-fees
  (vr-fees/fee-capability {:quote {:effective {:maker 0.04}} :loaded-at-ms 1000
                           :settlement (vr-fees/perp-settlement) :settlement-verified? true
                           :source :user-fees}))

(defn- perp-account [facts open-orders]
  (assoc (fx/account-snapshot (snapshots/perp-balances (merge {:withdrawable "0" :leverage 5 :mid "80"
                                                               :sz-decimals 2}
                                                              facts)))
         :open-orders open-orders))

(defn- one-side-plan [side quantity facts open-orders]
  (planner/prepare-plan
   (fx/plan-input {:market (fx/market-snapshot {:market-type :perp :coin coin})
                   :account (perp-account facts open-orders)
                   :fees perp-fees
                   :draft (-> fx/draft-13-2
                              (assoc :inventory {:tilt-enabled? false})
                              (assoc-in [(if (= :buy side) :sell :buy) :enabled?] false)
                              (assoc-in [side :quantity] quantity)
                              (assoc-in [:buy :max-usdc-debit] "100000"))})))

(defn- margin-sides [r]
  (set (keep #(when (= :plan/insufficient-margin (:code %)) (get-in % [:data :side])) (:errors r))))

(deftest resting-sells-close-the-long-before-new-sells-test
  (testing "with no resting sells, selling the whole long needs no margin"
    (is (= :ready (:status (one-side-plan :sell "8" {:position "8"} [])))))
  (testing "3 resting sells leave 5 of the long, so 3 of the 8 new sells open a short"
    (let [r (one-side-plan :sell "8" {:position "8"} [{:oid "1" :side :sell :price "101" :remaining "3"}])]
      (is (not= :ready (:status r)))
      (is (= #{:sell} (margin-sides r)))
      (is (= {:closing "5" :opening "3"}
             (get-in (first (filter #(= :plan/insufficient-margin (:code %)) (:errors r))) [:data :flip])))))
  (testing "resting sells that already open a short hold their own margin"
    (is (= :ready (:status (one-side-plan :sell "5" {:position "8" :withdrawable "1000"}
                                          [{:oid "1" :side :sell :price "101" :remaining "10"}]))))))

(deftest resting-buys-close-the-short-before-new-buys-test
  (is (= :ready (:status (one-side-plan :buy "8" {:position "-8"} []))))
  (let [r (one-side-plan :buy "8" {:position "-8"} [{:oid "1" :side :buy :price "70" :remaining "3"}])]
    (is (not= :ready (:status r)))
    (is (= #{:buy} (margin-sides r)))))

(defn- repair-account [facts open-orders]
  (repair-plan/account-summary (assoc (perp-account facts open-orders) :status :ready)))

(deftest repair-sells-are-judged-on-margin-after-the-survivors-test
  (testing "survivors' sells use the whole long, so the repaired sell opens a short with no margin"
    (is (some #{:repair/insufficient-base}
              (repair-plan/bound-errors
               {:account (repair-account {:position "5" :mid "100"}
                                         [{:side :sell :price "102" :remaining "2"}
                                          {:side :sell :price "103" :remaining "3"}])
                :limits nil :fees perp-fees
                :legs [{:logical-id "s4" :side :sell :price "101" :size "4"}]}))))
  (testing "flat, a sell above the mid is priced at its own rung, not the mid"
    (let [account (repair-account {:position "0" :withdrawable "66"} [])]
      (is (= "4.12" (:available-base account)) "the mid-priced room would admit 4")
      (is (some #{:repair/insufficient-base}
                (repair-plan/bound-errors {:account account :limits nil :fees perp-fees
                                           :legs [{:logical-id "s1" :side :sell :price "90" :size "4"}]})))
      (is (= [] (repair-plan/bound-errors {:account account :limits nil :fees perp-fees
                                           :legs [{:logical-id "s1" :side :sell :price "90" :size "3"}]}))))))
