(ns hyperopen.margin-rec.batch-plan-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.margin-rec.actions :as actions]
            [hyperopen.margin-rec.batch-plan :as batch-plan]
            [hyperopen.margin-rec.state :as state]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.margin-rec-batch-panel :as batch-panel]))

(def xyz-position
  {:coin "xyz:TSM"
   :szi "2"
   :entryPx "200"
   :positionValue "400"
   :liquidationPx "184"
   :marginUsed "40"
   :maxLeverage 10
   :leverage {:type "isolated" :value 10}})

(def xyz-market
  {:market-type :perp :coin "xyz:TSM" :dex "xyz" :asset-id 110001 :maxLeverage 10})

(defn- batch-state
  [market-by-key withdrawable]
  (let [s {:webdata2 {:clearinghouseState {:assetPositions [] :withdrawable "0"}}
           :perp-dex-clearinghouse {"xyz" {:assetPositions [{:position xyz-position}]
                                           :withdrawable withdrawable}}
           :asset-selector {:market-by-key market-by-key}
           :trading-settings {}
           :margin-rec (assoc (state/default-state)
                              :batch {:open? true :anchor nil :deselected #{}})}
        entry (first (state/isolated-positions s))]
    (assoc-in s (conj state/recs-path "xyz:TSM|xyz")
              {:status :ok
               :structural-sig (state/structural-sig entry)
               :result {:status :ok
                        :risk-level :high
                        :p-now 0.3
                        :p-after 0.02
                        :recommended {:additional 80 :equity 120}}})))

(defn- plan-totals
  [s]
  (let [{:keys [submits]} (actions/margin-rec-batch-plan s)]
    {:covered (reduce + 0 (map :amount submits))
     :fundable-count (count submits)}))

(defn- apply-label
  [slice]
  (hiccup/node-text (hiccup/find-by-data-role (batch-panel/batch-panel slice)
                                              "margin-rec-batch-apply")))

(deftest preview-matches-plan-when-request-is-rejected
  (let [s (batch-state {} "500")
        slice (batch-plan/ui-slice s)]
    (testing "an unresolvable market is planned as a skip"
      (is (= [:request-invalid] (mapv :skip-reason (:skipped (actions/margin-rec-batch-plan s))))))
    (testing "the panel's coverage equals what apply submits"
      (is (= (plan-totals s)
             (select-keys (:batch-coverage slice) [:covered :fundable-count])))
      (is (= {:total 80 :skipped-count 1 :unsubmittable-count 1}
             (select-keys (:batch-coverage slice)
                          [:total :skipped-count :unsubmittable-count]))))
    (testing "the panel neither promises the top-up nor blames collateral"
      (is (= "Add margin to 0 positions · $0.00" (apply-label slice)))
      (is (some? (hiccup/find-by-data-role (batch-panel/batch-panel slice)
                                           "margin-rec-batch-unsubmittable")))
      (is (nil? (hiccup/find-by-data-role (batch-panel/batch-panel slice)
                                          "margin-rec-batch-shortfall"))))))

(deftest preview-matches-plan-when-requests-succeed
  (testing "pool covers the top-up"
    (let [s (batch-state {"perp:xyz:TSM" xyz-market} "500")
          slice (batch-plan/ui-slice s)]
      (is (= {:covered 80 :fundable-count 1} (plan-totals s)))
      (is (= (plan-totals s)
             (select-keys (:batch-coverage slice) [:covered :fundable-count])))
      (is (= "Add margin to 1 position · $80.00" (apply-label slice)))))
  (testing "short pool funds what it has and names the collateral shortfall"
    (let [s (batch-state {"perp:xyz:TSM" xyz-market} "0.5")
          slice (batch-plan/ui-slice s)]
      (is (= {:covered 0 :fundable-count 0} (plan-totals s)))
      (is (= {:covered 0 :fundable-count 0 :skipped-count 1 :unsubmittable-count 0}
             (select-keys (:batch-coverage slice)
                          [:covered :fundable-count :skipped-count :unsubmittable-count])))
      (is (some? (hiccup/find-by-data-role (batch-panel/batch-panel slice)
                                           "margin-rec-batch-shortfall"))))))

(deftest closed-panel-skips-the-plan
  (let [s (assoc-in (batch-state {} "500") (conj state/batch-path :open?) false)]
    (is (nil? (:batch-coverage (batch-plan/ui-slice s))))))
