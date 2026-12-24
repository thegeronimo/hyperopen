(ns hyperopen.account.history.position-margin-pools-and-max-test
  "The margin modal's Max, 100% and prefilled amounts always pass its own
   validation, and the collateral it offers to add comes from the position's
   own pool: the dex's collateral token in unified mode, the dex's own
   clearinghouse otherwise."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.account.history.position-margin :as position-margin]
            [hyperopen.margin-rec.actions :as margin-rec-actions]
            [hyperopen.margin-rec.state :as margin-rec-state]))

(def ^:private markets
  {"perp:BTC" {:coin "BTC" :market-type :perp :asset-id 0 :quote "USDC"}
   "perp:xyz:TSM" {:coin "xyz:TSM" :dex "xyz" :market-type :perp :asset-id 100001 :quote "USDC"}
   "perp:flx:GOLD" {:coin "flx:GOLD" :dex "flx" :market-type :perp :asset-id 120000 :quote "USDH"}})

(defn- row
  ([coin] (row coin nil {}))
  ([coin dex position]
   {:position (merge {:coin coin :szi "1" :marginUsed "1" :positionValue "10"
                      :leverage {:type "isolated" :value 10}}
                     position)
    :dex dex}))

(defn- unified-state
  [balances]
  {:account {:mode :unified}
   :asset-selector {:market-by-key markets}
   :spot {:clearinghouse-state {:balances balances}}})

(defn- submit
  [state modal]
  (position-margin/prepare-submit state modal))

(deftest max-and-full-percent-never-exceed-the-bound-test
  (testing "remove mode: 0.3 used, 0.1 required leaves 0.2 removable despite float error"
    (let [state {:asset-selector {:market-by-key markets}}
          modal (-> (position-margin/from-position-row
                     state (row "BTC" nil {:marginUsed "0.3" :positionValue "1"}))
                    (position-margin/set-modal-field [:mode] :remove))]
      (doseq [filled [(position-margin/set-amount-to-max modal)
                      (position-margin/set-amount-percent modal 100)]]
        (is (= "0.2" (:amount-input filled)))
        (is (= -200000 (get-in (submit state filled) [:request :action :ntli]))))))
  (testing "unified add: spot total less hold is 0.19999999999999998"
    (let [state (unified-state [{:coin "USDC" :total "0.3" :hold "0.1"}])
          filled (position-margin/set-amount-to-max
                  (position-margin/from-position-row state (row "BTC")))]
      (is (= "0.2" (:amount-input filled)))
      (is (= 200000 (get-in (submit state filled) [:request :action :ntli])))))
  (testing "an 8-decimal spot balance rounds down to the micro-dollar, never up"
    (let [state (unified-state [{:coin "USDC" :total "1.23456789" :hold "0"}])
          modal (position-margin/from-position-row state (row "BTC"))
          filled (position-margin/set-amount-to-max modal)]
      (is (= "1.234567" (:amount-input filled)))
      (is (= 1234567 (get-in (submit state filled) [:request :action :ntli])))
      (is (false? (:ok? (submit state (position-margin/set-modal-field
                                       modal [:amount-input] "1.2345678")))))))
  (testing "a prefill equal to the available balance submits"
    (let [state (unified-state [{:coin "USDC" :total "1000.3" :hold "0.1"}])
          modal (position-margin/from-position-row
                 state (assoc (row "BTC")
                              :prefill-margin-mode :add
                              :prefill-margin-amount 1000.1999999999999))]
      (is (= "1000.2" (:amount-input modal)))
      (is (true? (:ok? (submit state modal)))))))

(deftest auto-topup-capped-at-the-available-balance-submits-test
  (let [position {:coin "xyz:TSM" :szi "0.36" :entryPx "446.441" :positionValue "157.5"
                  :liquidationPx "424.20" :marginUsed "12.42" :maxLeverage 10
                  :leverage {:type "isolated" :value 10}}
        intent (margin-rec-state/make-intent {:position-key "xyz:TSM|xyz" :coin "xyz:TSM"
                                              :dex "xyz" :size-before 0 :expected-size 0.36
                                              :target-equity 2000 :source :trade
                                              :charged-account {:owner nil :vault nil}}
                                             1780000000000)
        state (-> (unified-state [{:coin "USDC" :total "1000.3" :hold "0.1"}])
                  (assoc :perp-dex-clearinghouse {"xyz" {:assetPositions [{:position position}]}}
                         :trading-settings {}
                         :margin-rec (margin-rec-state/default-state)
                         :candles {})
                  (assoc-in (conj margin-rec-state/intents-path "xyz:TSM|xyz") intent))
        [save submit-effect] (margin-rec-actions/margin-rec-process-intents state 1780000005000)]
    (is (= :submitted (:status (get (nth save 2) "xyz:TSM|xyz"))))
    (is (= 1000200000 (get-in (second submit-effect) [:action :ntli])))))

(deftest unified-add-draws-on-the-dex-collateral-token-test
  (let [available #(:available-to-add (position-margin/from-position-row %1 %2))]
    (testing "a USDH-collateral dex never offers the USDC balance"
      (is (= 0 (available (unified-state [{:coin "USDC" :total "1000" :hold "0"}
                                          {:coin "USDH" :total "0" :hold "0"}])
                          (row "flx:GOLD" "flx" {}))))
      (is (= 0 (available (unified-state [{:coin "USDC" :total "1000" :hold "0"}])
                          (row "flx:GOLD" "flx" {}))))
      (is (= 50 (available (unified-state [{:coin "USDC" :total "1000" :hold "0"}
                                           {:coin "USDH" :total "50" :hold "0"}])
                           (row "flx:GOLD" "flx" {})))))
    (testing "a USDC-collateral named dex draws on spot USDC"
      (is (= 1000 (available (unified-state [{:coin "USDC" :total "1000" :hold "0"}])
                             (row "xyz:TSM" "xyz" {})))))
    (testing "a named dex missing from the catalog has no known pool"
      (is (= 0 (available (assoc-in (unified-state [{:coin "USDC" :total "1000" :hold "0"}])
                                    [:asset-selector :market-by-key] {})
                          (row "abc:FOO" "abc" {})))))))

(deftest classic-add-never-falls-back-to-the-base-dex-pool-test
  (let [base {:webdata2 {:clearinghouseState {:withdrawable "1000"}}}
        available #(:available-to-add (position-margin/from-position-row %1 (row "xyz:TSM" "xyz" {})))]
    (is (= 0 (available (assoc base :perp-dex-clearinghouse {}))))
    (is (= 0 (available (assoc base :perp-dex-clearinghouse {"xyz" {:assetPositions []}}))))
    (is (= 40 (available (assoc base :perp-dex-clearinghouse {"xyz" {:withdrawable "40"}}))))))
