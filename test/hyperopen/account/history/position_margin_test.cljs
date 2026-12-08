(ns hyperopen.account.history.position-margin-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.account.history.position-margin :as position-margin]
            [hyperopen.views.account-info.test-support.fixtures :as fixtures]))

(deftest from-position-row-falls-back-to-default-clearinghouse-when-dex-state-lacks-summary-test
  (let [row (fixtures/sample-position-row "xyz:GOLD" 20 "0.0185" "xyz")
        state {:webdata2 {:clearinghouseState {:marginSummary {:accountValue "200"
                                                                :totalMarginUsed "4.5"}}}
               :perp-dex-clearinghouse {"xyz" {:assetPositions []}}}
        modal (position-margin/from-position-row state row)]
    (is (= 195.5 (:available-to-add modal)))))

(deftest from-position-row-uses-unified-spot-usdc-availability-when-present-test
  (let [row (fixtures/sample-position-row "GOLD" 20 "0.0185")
        state {:account {:mode :unified}
               :spot {:clearinghouse-state {:balances [{:coin "USDC"
                                                        :available "200.00"}]}}
               :webdata2 {:clearinghouseState {:marginSummary {:accountValue "4.62"
                                                                :totalMarginUsed "4.62"}}}}
        modal (position-margin/from-position-row state row)]
    (is (= 200 (:available-to-add modal)))))

(deftest from-position-row-reads-available-to-withdraw-compat-field-test
  (let [row (fixtures/sample-position-row "GOLD" 20 "0.0185")
        state {:webdata2 {:clearinghouseState {:availableToWithdraw "123.45"}}}
        modal (position-margin/from-position-row state row)]
    (is (= 123.45 (:available-to-add modal)))))

(deftest from-position-row-applies-chart-drag-prefill-mode-and-amount-test
  (let [row (assoc (fixtures/sample-position-row "xyz:NVDA" 10 "0.500")
                   :prefill-source :chart-liquidation-drag
                   :prefill-margin-mode :remove
                   :prefill-margin-amount 9.5
                   :prefill-liquidation-current-price 4.2
                   :prefill-liquidation-target-price 6.7)
        modal (position-margin/from-position-row {} row)]
    (is (= :remove (:mode modal)))
    (is (= "2" (:amount-input modal)))
    (is (= "100" (:amount-percent-input modal)))
    (is (= :chart-liquidation-drag (:prefill-source modal)))
    (is (= 4.2 (:prefill-liquidation-current-price modal)))
    (is (= 6.7 (:prefill-liquidation-target-price modal)))))

(deftest position-margin-parses-localized-amount-input-using-modal-locale-test
  (let [row (fixtures/sample-position-row "xyz:NVDA" 10 "0.500")
        state {:ui {:locale "fr-FR"}
               :asset-selector {:market-by-key {"perp:xyz:NVDA"
                                                {:coin "xyz:NVDA"
                                                 :market-type :perp
                                                 :asset-id 123}}}}
        modal (-> (position-margin/from-position-row state row)
                  (assoc :available-to-add 10))
        updated (position-margin/set-modal-field modal [:amount-input] "2,5")
        submit (position-margin/prepare-submit state updated)]
    (is (= "fr-FR" (:locale updated)))
    (is (= "2.5" (:amount-input updated)))
    (is (true? (:ok? submit)))
    (is (= 2500000 (get-in submit [:request :action :ntli])))))

(deftest position-margin-never-targets-a-same-base-spot-pair-when-the-perp-is-missing-test
  (let [row (fixtures/sample-position-row "HYPE" 10 "0.500")
        state {:asset-selector {:market-by-key {"spot:HYPE/USDC" {:key "spot:HYPE/USDC"
                                                                  :coin "HYPE/USDC"
                                                                  :base "HYPE"
                                                                  :quote "USDC"
                                                                  :market-type :spot
                                                                  :asset-id 10107}}}}
        modal (-> (position-margin/from-position-row state row)
                  (assoc :available-to-add 10)
                  (position-margin/set-modal-field [:amount-input] "2"))
        submit (position-margin/prepare-submit state modal)]
    (is (false? (:ok? submit)))
    (is (nil? (:request submit)))))
