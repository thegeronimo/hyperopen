(ns hyperopen.portfolio.optimizer.application.execution-venue-minimums-test
  "Every leg the optimizer stages must clear the venue's minimums at the size that
   actually goes on the wire: $10 per order and $100 per TWAP, measured on the
   lot-floored quantity, including after a restage shrinks the plan."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.domain.rebalance :as rebalance]))

(defn- near?
  [expected actual]
  (< (js/Math.abs (- expected actual)) 1e-9))

(defn- zeta-plan
  [quantity price order-type]
  (execution/build-execution-plan
   {:scenario-id "scn_min"
    :rebalance-preview {:rows [{:instrument-id "perp:ZETA"
                                :instrument-type :perp
                                :coin "ZETA"
                                :status :ready
                                :side :buy
                                :price price
                                :quantity quantity
                                :delta-notional-usd (* quantity price)}]}
    :execution-assumptions {:default-order-type order-type}}))

(defn- attempt-row
  [quantity price order-type]
  (first (:rows (execution/build-execution-attempt
                 {:plan (zeta-plan quantity price order-type)
                  :market-by-key {"perp:ZETA" {:coin "ZETA"
                                               :market-type :perp
                                               :asset-id 3
                                               :szDecimals 0}}}))))

(deftest attempt-blocks-orders-under-the-minimum-at-the-floored-wire-size-test
  (testing "1.8333 @ $6 floors to 1 lot = $6 on the wire"
    (is (= [:blocked :below-min-notional]
           ((juxt :status :reason) (attempt-row 1.8333 6 :limit)))))
  (testing "2.5 @ $6 floors to 2 lots = $12"
    (is (= :ready (:status (attempt-row 2.5 6 :limit)))))
  (testing "a TWAP needs $100 on the wire"
    (is (= [:blocked :below-twap-minimum]
           ((juxt :status :reason) (attempt-row 40 1 :twap))))
    (is (= :ready (:status (attempt-row 120 1 :twap))))))

(deftest attempt-blocks-a-leg-switched-to-twap-below-the-twap-minimum-test
  (let [plan (execution/apply-order-type-selections (zeta-plan 40 1 :market)
                                                    {:overrides {"perp:ZETA" :twap}})
        row (first (:rows (execution/build-execution-attempt
                           {:plan plan
                            :market-by-key {"perp:ZETA" {:coin "ZETA"
                                                         :market-type :perp
                                                         :asset-id 3
                                                         :szDecimals 0}}})))]
    (is (= [:blocked :below-twap-minimum] ((juxt :status :reason) row)))))

(defn- btc-preview
  [capital target]
  (rebalance/build-rebalance-preview
   {:capital-usd capital
    :rebalance-tolerance 0
    :instrument-ids ["perp:BTC"]
    :current-weights [0]
    :target-weights [target]
    :instruments-by-id {"perp:BTC" {:instrument-type :perp :coin "BTC" :szDecimals 4}}
    :prices-by-id {"perp:BTC" 100}
    :fee-bps-by-id {"perp:BTC" 4.5}}))

(defn- rejected-run
  [plan]
  {:rows (mapv #(assoc % :status :failed) (:rows plan))})

(deftest restage-blocks-rows-that-fall-under-the-minimum-and-scales-costs-test
  (let [plan (execution/build-execution-plan {:scenario-id "scn_restage"
                                              :rebalance-preview (btc-preview 1000 0.015)
                                              :execution-assumptions {:default-order-type :market}})
        restaged (execution/build-restaged-plan plan (rejected-run plan) 0.5)
        row (first (:rows restaged))]
    (is (= :ready (get-in plan [:rows 0 :status])))
    (is (= [:blocked :below-min-notional] ((juxt :status :reason) row)))
    (is (zero? (get-in restaged [:summary :estimated-fees-usd]))))
  (let [plan (execution/build-execution-plan {:scenario-id "scn_restage"
                                              :rebalance-preview (btc-preview 1000 0.04)
                                              :execution-assumptions {:default-order-type :market}})
        restaged (execution/build-restaged-plan plan (rejected-run plan) 0.5)
        row (first (:rows restaged))]
    (is (= :ready (:status row)))
    (is (near? 20 (get-in row [:cost :notional-usd])))
    (is (near? 0.009 (get-in row [:cost :estimated-fee-usd])))
    (is (near? 0.009 (get-in restaged [:summary :estimated-fees-usd])))))

(deftest rebalance-rows-floor-lots-exactly-and-gate-on-the-floored-notional-test
  (let [row (fn [capital price sz-decimals]
              (first (:rows (rebalance/build-rebalance-preview
                             {:capital-usd capital
                              :rebalance-tolerance 0
                              :instrument-ids ["perp:ZETA"]
                              :current-weights [0]
                              :target-weights [1]
                              :instruments-by-id {"perp:ZETA" {:instrument-type :perp
                                                               :coin "ZETA"
                                                               :szDecimals sz-decimals}}
                              :prices-by-id {"perp:ZETA" price}}))))]
    (testing "0.29 lots stays 0.29, not 0.28"
      (is (= 0.29 (:quantity (row 29 100 2)))))
    (testing "$11 at $6 with whole lots is one lot = $6, below the minimum"
      (is (= [:blocked :below-min-notional] ((juxt :status :reason) (row 11 6 0)))))))

(deftest revert-of-a-fill-under-the-minimum-is-blocked-locally-test
  (let [filled {:row-id "perp:BTC" :instrument-id "perp:BTC" :instrument-type :perp :coin "BTC"
                :status :submitted :side :buy :quantity 0.05 :price 100 :delta-notional-usd 5
                :position-effect :increase
                :response {:status "ok"
                           :response {:data {:statuses [{:filled {:totalSz "0.05" :avgPx "100"}}]}}}}
        revert (execution/build-revert-plan {:rows []} {:rows [filled]})
        row (first (:rows (execution/build-execution-attempt
                           {:plan revert
                            :market-by-key {"perp:BTC" {:coin "BTC"
                                                        :market-type :perp
                                                        :asset-id 0
                                                        :szDecimals 4}}})))]
    (is (true? (get-in revert [:rows 0 :intent :reduce-only?])))
    (is (= [:blocked :below-min-notional] ((juxt :status :reason) row)))))
