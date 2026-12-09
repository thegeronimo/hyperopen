(ns hyperopen.state.trading.market-summary-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.domain.trading :as trading-domain]
            [hyperopen.domain.trading.fees :as trading-fees]
            [hyperopen.state.trading.fee-context :as fee-context-selector]
            [hyperopen.state.trading :as trading]
            [hyperopen.state.trading.test-support :as support]
            [hyperopen.views.trade.order-form-summary-display :as summary-display]))

(def base-state support/base-state)

(defn- approx= [a b]
  (support/approx= a b))

(def ^:private default-fee-quote
  {:effective trading/default-fees
   :baseline nil})

(deftest select-fee-context-normalizes-fee-inputs-test
  (testing "selector normalizes market metadata and state payloads"
    (let [state {:active-market {:market-type "perp"
                                 :dex " dex-a "
                                 :growthMode "enabled"
                                 :quote "usdh"}
                 :portfolio {:user-fees {:userCrossRate 0.00045}}
                 :perp-dex-fee-config-by-name {"dex-a" {:deployer-fee-scale "0.5"}}}
          fee-context (fee-context-selector/select-fee-context state)]
      (is (= :perp (:market-type fee-context)))
      (is (= "dex-a" (:dex fee-context)))
      (is (true? (:growth-mode? fee-context)))
      (is (true? (:special-quote-fee-adjustment? fee-context)))
      (is (= 0.5 (:deployer-fee-scale fee-context)))
      (is (= {:userCrossRate 0.00045} (:user-fees fee-context)))))

  (testing "explicit market flags override inferred defaults"
    (let [state {:active-market {:market-type :perp
                                 :dex "dex-a"
                                 :growthMode "enabled"
                                 :growth-mode? false
                                 :quote "USDH"
                                 :special-quote-fee-adjustment? false}
                 :portfolio {:user-fees {:userCrossRate 0.00045}}
                 :perp-dex-fee-config-by-name {"dex-a" {:deployer-fee-scale 0.4}}}
          fee-context (fee-context-selector/select-fee-context state)]
      (is (false? (:growth-mode? fee-context)))
      (is (false? (:special-quote-fee-adjustment? fee-context))))))

(deftest domain-order-summary-consumes-explicit-fee-context-test
  (let [context {:active-asset "BTC"
                 :market {:coin "BTC"
                          :mark 100
                          :market-type :perp
                          :growth-mode? false}
                 :orderbook {:bids [{:px "99" :sz "1"}]
                             :asks [{:px "101" :sz "1"}]}
                 :clearinghouse {:marginSummary {:accountValue "1000"
                                                 :totalMarginUsed "0"}
                                 :assetPositions []}}
        fee-context {:market-type :spot
                     :stable-pair? true
                     :growth-mode? false
                     :dex nil
                     :deployer-fee-scale nil
                     :special-quote-fee-adjustment? false
                     :user-fees {:userSpotCrossRate 0.0003
                                 :userSpotAddRate 0.00012
                                 :activeReferralDiscount 0.1
                                 :activeStakingDiscount {:discount 0.25}}}
        fee-params {:market-type (:market-type fee-context)
                    :stable-pair? (:stable-pair? fee-context)
                    :deployer-fee-scale (:deployer-fee-scale fee-context)
                    :growth-mode? (:growth-mode? fee-context)
                    :extra-adjustment? (:special-quote-fee-adjustment? fee-context)}
        expected-fees (or (trading-fees/quote-fees (:user-fees fee-context) fee-params)
                          (trading-fees/default-fee-quote))
        form (assoc (trading/default-order-form)
                    :type :limit
                    :side :buy
                    :size "2"
                    :price "100")
        summary (trading-domain/order-summary context form fee-context)]
    (is (= expected-fees (:fees summary)))
    (is (not= default-fee-quote (:fees summary)))))

(deftest order-summary-and-fallbacks-test
  (testing "summary uses available account data"
    (let [form (assoc (trading/default-order-form)
                      :type :limit
                      :size "2"
                      :price "100"
                      :ui-leverage 20)
          summary (trading/order-summary base-state form)]
      (is (= 750 (:available-to-trade summary)))
      (is (= 200 (:order-value summary)))
      (is (= 10 (:margin-required summary)))
      (is (nil? (:liquidation-price summary)))
      (is (= default-fee-quote (:fees summary)))))

  (testing "summary falls back deterministically when data is missing"
    (let [state {:active-asset "BTC"
                 :active-market {}
                 :orderbooks {}
                 :webdata2 {}}
          summary (trading/order-summary state (trading/default-order-form))]
      (is (= 0 (:available-to-trade summary)))
      (is (nil? (:order-value summary)))
      (is (nil? (:margin-required summary)))
      (is (nil? (:liquidation-price summary)))
      (is (= default-fee-quote (:fees summary)))
      (is (= trading/default-market-slippage-pct (:slippage-max summary))))))

(deftest order-summary-uses-selected-subaccount-inline-spot-state-for-unified-availability-test
  (let [owner-address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        subaccount-address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        subaccount-row {:name "Desk"
                        :master owner-address
                        :sub-account-user subaccount-address
                        :spot-state {:balances [{:coin "USDC"
                                                 :total "15"
                                                 :hold "0"}]}
                        :clearinghouse-state {:marginSummary {:accountValue "15"
                                                              :totalMarginUsed "0"}
                                             :assetPositions []}}
        state (-> base-state
                  (assoc :account {:mode :unified})
                  (assoc-in [:spot :clearinghouse-state :balances]
                            [{:coin "USDC" :total "0" :hold "0"}])
                  (assoc-in [:webdata2 :clearinghouseState :withdrawable] "0.03")
                  (assoc :wallet {:address owner-address})
                  (assoc :account-context
                         {:subaccounts
                          {:selected-address subaccount-address
                           :rows [subaccount-row]}}))
        summary (trading/order-summary state (trading/default-order-form))]
    (is (= 15 (:available-to-trade summary)))))

(deftest order-summary-uses-selected-subaccount-inline-clearinghouse-fallback-test
  (let [owner-address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        subaccount-address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        subaccount-row {:name "Desk"
                        :master owner-address
                        :sub-account-user subaccount-address
                        :clearinghouse-state {:marginSummary {:accountValue "20"
                                                              :totalMarginUsed "5"}
                                             :assetPositions []}}
        state (-> base-state
                  (assoc :webdata2 {:clearinghouseState {:marginSummary {:accountValue "1000"
                                                                         :totalMarginUsed "950"}
                                                        :assetPositions []}})
                  (assoc :wallet {:address owner-address})
                  (assoc :account-context
                         {:subaccounts
                          {:selected-address subaccount-address
                           :rows [subaccount-row]}}))
        summary (trading/order-summary state (trading/default-order-form))]
    (is (= 15 (:available-to-trade summary)))))

(deftest order-summary-computes-perp-fees-from-user-fees-test
  (let [state (-> base-state
                  (assoc :portfolio {:user-fees {:userCrossRate 0.00045
                                                 :userAddRate 0.00015
                                                 :activeReferralDiscount 0.1
                                                 :activeStakingDiscount {:discount 0.25}}})
                  (assoc :perp-dex-fee-config-by-name {"dex-a" {:deployer-fee-scale 0.5}})
                  (assoc :active-market {:coin "BTC"
                                         :mark 100
                                         :quote "USDC"
                                         :market-type :perp
                                         :dex "dex-a"
                                         :growth-mode? false
                                         :maxLeverage 40
                                         :szDecimals 4}))
        form (assoc (trading/default-order-form)
                    :type :limit
                    :size "2"
                    :price "100")
        summary (trading/order-summary state form)
        fees (:fees summary)]
    (is (approx= 0.06075 (get-in fees [:effective :taker])))
    (is (approx= 0.02025 (get-in fees [:effective :maker])))
    (is (nil? (:baseline fees)))))

(deftest order-summary-computes-spot-stable-pair-baseline-fees-test
  (let [state (-> base-state
                  (assoc :portfolio {:user-fees {:userSpotCrossRate 0.0003
                                                 :userSpotAddRate 0.00012
                                                 :activeReferralDiscount 0.1
                                                 :activeStakingDiscount {:discount 0.25}}})
                  (assoc :active-market {:coin "USDT/USDC"
                                         :mark 1
                                         :quote "USDC"
                                         :market-type :spot
                                         :stable-pair? true
                                         :maxLeverage nil
                                         :szDecimals 4}))
        form (assoc (trading/default-order-form)
                    :type :limit
                    :size "2"
                    :price "1")
        summary (trading/order-summary state form)
        fees (:fees summary)]
    (is (approx= 0.0054 (get-in fees [:effective :taker])))
    (is (approx= 0.00216 (get-in fees [:effective :maker])))
    (is (approx= 0.04 (get-in fees [:baseline :taker])))
    (is (approx= 0.016 (get-in fees [:baseline :maker])))))

(deftest order-summary-projects-liquidation-price-for-flat-position-test
  (let [state {:active-asset "SOL"
               :active-market {:coin "SOL"
                               :mark 100
                               :maxLeverage 50
                               :szDecimals 4}
               :orderbooks {}
               :webdata2 {:clearinghouseState {:marginSummary {:accountValue "100"
                                                               :totalMarginUsed "0"}
                                               :assetPositions []}}}
        long-form (assoc (trading/default-order-form)
                         :type :limit
                         :side :buy
                         :size "2"
                         :price "100")
        short-form (assoc long-form :side :sell)
        long-summary (trading/order-summary state long-form)
        short-summary (trading/order-summary state short-form)]
    (is (approx= (- 100 (/ 98 2 0.99)) (:liquidation-price long-summary)))
    (is (approx= (+ 100 (/ 98 2 1.01)) (:liquidation-price short-summary)))))

(deftest order-summary-projects-the-position-after-the-fill-test
  (let [flip (assoc (trading/default-order-form) :type :limit :side :sell :size "1" :price "100")
        no-size (assoc flip :size "")]
    (is (approx= (+ 100 (/ (- 1000 (/ 50 80)) 0.5 1.0125))
                 (:liquidation-price (trading/order-summary base-state flip)))
        "selling 1 against a 0.5 long leaves a 0.5 short, not the long's 80")
    (is (= 80 (:liquidation-price (trading/order-summary base-state no-size)))
        "without an order the ticket shows the position's own price")))

(deftest market-slippage-estimate-uses-orderbook-depth-for-buy-side-test
  (let [state {:active-asset "BTC"
               :active-market {:coin "BTC"}
               :orderbooks {"BTC" {:bids [{:px "99" :sz "2"}
                                          {:px "100" :sz "2"}]
                                   :asks [{:px "102" :sz "1"}
                                          {:price "101" :size "2"}
                                          {:p "103" :s "5"}]}}
               :webdata2 {}}
        form (assoc (trading/default-order-form)
                    :type :market
                    :side :buy
                    :size "2.5")
        summary (trading/order-summary state form)]
    (is (approx= (* 100 (/ (- (/ (+ (* 2 101) (* 0.5 102)) 2.5) 101) 101)) (:slippage-est summary)))))

(deftest market-slippage-estimate-uses-orderbook-depth-for-sell-side-test
  (let [state {:active-asset "BTC"
               :active-market {:coin "BTC"}
               :orderbooks {"BTC" {:bids [{:px "99" :sz "1"}
                                          {:price "100" :size "1.5"}
                                          {:p "98.5" :s "4"}]
                                   :asks [{:px "101" :sz "3"}]}}
               :webdata2 {}}
        form (assoc (trading/default-order-form)
                    :type :market
                    :side :sell
                    :size "1.8")
        summary (trading/order-summary state form)]
    (is (approx= (* 100 (/ (- 100 (/ (+ (* 1.5 100) (* 0.3 99)) 1.8)) 100)) (:slippage-est summary)))))

(deftest market-slippage-estimate-increases-with-larger-size-test
  (let [state {:active-asset "BTC"
               :active-market {:coin "BTC"}
               :orderbooks {"BTC" {:bids [{:px "99" :sz "10"}]
                                   :asks [{:px "101" :sz "1"}
                                          {:px "103" :sz "10"}]}}
               :webdata2 {}}
        small-form (assoc (trading/default-order-form)
                          :type :market
                          :side :buy
                          :size "0.5")
        large-form (assoc (trading/default-order-form)
                          :type :market
                          :side :buy
                          :size "2")
        small-est (:slippage-est (trading/order-summary state small-form))
        large-est (:slippage-est (trading/order-summary state large-form))]
    (is (number? small-est))
    (is (number? large-est))
    (is (< small-est large-est))))

(deftest market-slippage-estimate-is-nil-when-visible-depth-is-insufficient-test
  (let [state {:active-asset "BTC"
               :active-market {:coin "BTC"}
               :orderbooks {"BTC" {:bids [{:px "99" :sz "3"}]
                                   :asks [{:px "101" :sz "1"}
                                          {:px "102" :sz "1"}]}}
               :webdata2 {}}
        form (assoc (trading/default-order-form)
                    :type :market
                    :side :buy
                    :size "5")
        summary (trading/order-summary state form)]
    (is (nil? (:slippage-est summary)))))

(deftest market-slippage-estimate-needs-only-its-own-side-of-the-book-test
  (let [state {:active-asset "BTC"
               :active-market {:coin "BTC"}
               :orderbooks {"BTC" {:bids []
                                   :asks [{:px "101" :sz "5"}]}}
               :webdata2 {}}
        form (assoc (trading/default-order-form)
                    :type :market
                    :side :buy
                    :size "1")
        summary (trading/order-summary state form)]
    (is (approx= 0 (:slippage-est summary)))))

(deftest market-slippage-estimate-is-deterministic-test
  (let [state {:active-asset "BTC"
               :active-market {:coin "BTC"}
               :orderbooks {"BTC" {:bids [{:px "99" :sz "5"}]
                                   :asks [{:px "101" :sz "5"}
                                          {:px "102" :sz "5"}]}}
               :webdata2 {}}
        form (assoc (trading/default-order-form)
                    :type :market
                    :side :buy
                    :size "3")
        first-summary (trading/order-summary state form)
        second-summary (trading/order-summary state form)]
    (is (= first-summary second-summary))))

(deftest order-summary-uses-canonical-size-for-order-value-test
  (let [form (assoc (trading/default-order-form)
                    :type :limit
                    :size "2"
                    :size-display "1"
                    :price "100"
                    :ui-leverage 20)
        summary (trading/order-summary base-state form)]
    (is (= 200 (:order-value summary)))
    (is (= 10 (:margin-required summary)))))

(deftest base-size-string-truncates-to-market-step-test
  (let [state {:active-market {:szDecimals 5}}]
    (is (= "0.00002" (trading/base-size-string state 0.0000285)))
    (is (nil? (trading/base-size-string state 0.0000099)))))

(deftest base-size-string-keeps-whole-number-zeros-test
  (let [state {:active-market {:szDecimals 0}}]
    (is (= "50" (trading/base-size-string state 50)))
    (is (= "100" (trading/base-size-string state 100.9)))
    (is (= "120" (trading/base-size-string state 120))))
  (let [state {:active-market {:szDecimals 2}}]
    (is (= "50" (trading/base-size-string state 50)))
    (is (= "0.5" (trading/base-size-string state 0.5)))))

(deftest canonical-order-price-string-respects-zero-decimal-price-markets-test
  (let [context {:active-asset "BTC"
                 :market {:market-type :perp
                          :szDecimals 6}}]
    (is (= "123"
           (trading-domain/canonical-order-price-string context 123.9876)))))

(deftest canonical-order-price-string-truncates-large-prices-by-significant-figures-test
  (let [context {:active-asset "BTC"
                 :market {:market-type :perp
                          :szDecimals 0}}]
    (is (= "123450"
           (trading-domain/canonical-order-price-string context 123456.789)))))

(deftest available-to-trade-withdrawable-precedence-and-dex-isolation-test
  (testing "classic mode uses withdrawable as the canonical available balance when present"
    (let [state (assoc-in base-state [:webdata2 :clearinghouseState :withdrawable] "170.58")]
      (is (approx= 170.58 (trading/available-to-trade state)))
      (is (= (trading/available-to-trade state)
             (trading/available-to-trade state)))))

  (testing "falls back to account value minus margin used when withdrawable is missing"
    (is (approx= 750 (trading/available-to-trade base-state))))

  (testing "unified mode uses spot USDC available balance when present"
    (let [state (-> base-state
                    (assoc :account {:mode :unified})
                    (assoc-in [:spot :clearinghouse-state :balances]
                              [{:coin "USDC"
                                :total "204.41936500"
                                :hold "3.03000000"}])
                    (assoc-in [:webdata2 :clearinghouseState :withdrawable] "0.03"))]
      (is (approx= 201.389365 (trading/available-to-trade state)))))

  (testing "unified mode falls back when spot USDC balance is unavailable"
    (let [state (-> base-state
                    (assoc :account {:mode :unified})
                    (assoc-in [:webdata2 :clearinghouseState :withdrawable] "170.58"))]
      (is (approx= 170.58 (trading/available-to-trade state)))))

  (testing "dex-scoped market reads only dex-scoped clearinghouse data"
    (let [state {:active-market {:coin "BTC" :dex "dex-a"}
                 :perp-dex-clearinghouse {"dex-a" {:withdrawable "170.58"}}
                 :webdata2 {:clearinghouseState {:withdrawable "975.90"}}}]
      (is (approx= 170.58 (trading/available-to-trade state)))))

  (testing "missing dex-scoped clearinghouse does not fall back to default webdata2"
    (let [state {:active-market {:coin "BTC" :dex "dex-missing"}
                 :perp-dex-clearinghouse {}
                 :webdata2 {:clearinghouseState {:withdrawable "975.90"}}}]
      (is (= 0 (trading/available-to-trade state))))))

(deftest available-to-trade-derives-and-clamps-unified-spot-usdc-balance-test
  (testing "unified mode derives available balance from total minus hold when direct availability is missing"
    (let [state (-> base-state
                    (assoc :account {:mode :unified})
                    (assoc-in [:spot :clearinghouse-state :balances]
                              [{:coin "USDC"
                                :total "12.5"
                                :hold "2.25"}])
                    (assoc-in [:webdata2 :clearinghouseState :withdrawable] "0.03"))]
      (is (approx= 10.25 (trading/available-to-trade state)))))

  (testing "unified mode clamps negative derived spot availability to zero"
    (let [state (-> base-state
                    (assoc :account {:mode :unified})
                    (assoc-in [:spot :clearinghouse-state :balances]
                              [{:coin "USDC"
                                :total "1.5"
                                :hold "3.0"}])
                    (assoc-in [:webdata2 :clearinghouseState :withdrawable] "170.58"))]
      (is (= 0 (trading/available-to-trade state))))))

(deftest mid-price-summary-determinism-and-fallback-test
  (testing "mid source is used when bid/ask are present"
    (let [form (assoc (trading/default-order-form) :type :limit :price "100")
          summary (trading/mid-price-summary base-state form)]
      (is (= :mid (:source summary)))
      (is (approx= 100 (:mid-price summary)))
      (is (= summary (trading/mid-price-summary base-state form)))))

  (testing "reference source is used when mid cannot be computed"
    (let [state (assoc base-state :orderbooks {})
          form (assoc (trading/default-order-form) :type :limit :price "")
          summary (trading/mid-price-summary state form)]
      (is (= :reference (:source summary)))
      (is (approx= 100 (:mid-price summary)))))

  (testing "none source is used when no price data exists"
    (let [state {:active-asset "BTC"
                 :active-market {}
                 :orderbooks {}
                 :webdata2 {}}
          summary (trading/mid-price-summary state (trading/default-order-form))]
      (is (= :none (:source summary)))
      (is (nil? (:mid-price summary))))))

(deftest effective-limit-price-and-string-fallback-test
  (testing "effective limit price prefers mid when bid/ask are present"
    (let [form (assoc (trading/default-order-form) :type :limit :price "")]
      (is (approx= 100 (trading/effective-limit-price base-state form)))))

  (testing "effective limit price falls back to reference when mid is unavailable"
    (let [state (assoc base-state :orderbooks {})
          form (assoc (trading/default-order-form) :type :limit :price "")]
      (is (approx= 100 (trading/effective-limit-price state form)))))

  (testing "effective limit price returns nil when no usable sources exist"
    (let [state {:active-asset "BTC"
                 :active-market {}
                 :orderbooks {}
                 :webdata2 {}}
          form (assoc (trading/default-order-form) :type :limit :price "")]
      (is (nil? (trading/effective-limit-price state form)))
      (is (nil? (trading/effective-limit-price-string state form)))))

  (testing "effective limit price string formatting is deterministic"
    (let [state (assoc-in base-state [:orderbooks "BTC" :asks 0 :px] "101.25")
          form (assoc (trading/default-order-form) :type :limit :price "")]
      (is (= "100.12" (trading/effective-limit-price-string state form)))
      (is (= (trading/effective-limit-price-string state form)
             (trading/effective-limit-price-string state form))))))

(deftest mid-price-string-requires-true-midpoint-test
  (testing "returns midpoint string when bid and ask are present"
    (let [form (assoc (trading/default-order-form) :type :limit :price "")]
      (is (= "100" (trading/mid-price-string base-state form)))))

  (testing "returns nil when midpoint is unavailable"
    (let [state (assoc base-state :orderbooks {})
          form (assoc (trading/default-order-form) :type :limit :price "")]
      (is (nil? (trading/mid-price-string state form)))))

  (testing "midpoint uses max bid and min ask regardless of level ordering"
    (let [state {:active-asset "BTC"
                 :active-market {:coin "BTC" :mark 70000}
                 :orderbooks {"BTC" {:bids [{:px "70120"} {:px "70150"} {:px "70090"}]
                                     :asks [{:px "70240"} {:px "70160"} {:px "70210"}]}}
                 :webdata2 {}}
          form (assoc (trading/default-order-form) :type :limit :price "")]
      (is (= "70155" (trading/mid-price-string state form)))
      (is (= 70160 (trading/reference-price state (assoc form :side :buy))))
      (is (= 70150 (trading/reference-price state (assoc form :side :sell)))))))

(defn- market-buy-summary [asks size]
  (trading/order-summary {:active-asset "BTC"
                          :active-market {:coin "BTC" :szDecimals 3}
                          :orderbooks {"BTC" {:bids [{:px "99" :sz "10"}]
                                              :asks asks}}
                          :webdata2 {}}
                         (assoc (trading/default-order-form)
                                :type :market
                                :side :buy
                                :size size)))

(deftest market-slippage-estimate-and-max-share-the-best-price-test
  (let [summary (market-buy-summary [{:px "101" :sz "1"} {:px "102" :sz "1"} {:px "107" :sz "5"}] "3")]
    (testing "the estimate is the average fill's distance from the best ask, the bound's reference"
      (is (approx= (* 100 (/ (- (/ (+ 101 102 107) 3) 101) 101)) (:slippage-est summary)))
      (is (= 5 (:slippage-max summary))))
    (testing "an estimate under the max can still leave size outside the bound, which the summary reports"
      (is (< (:slippage-est summary) (:slippage-max summary)))
      (is (approx= 2 (:slippage-max-fillable-size summary)))
      (is (approx= 3 (:requested-size summary))))))

(deftest market-fill-inside-the-bound-reports-no-shortfall-test
  (testing "every level the size needs is inside the bound"
    (is (nil? (:slippage-max-fillable-size
               (market-buy-summary [{:px "101" :sz "1"} {:px "104" :sz "5"}] "3")))))
  (testing "the visible book runs out inside the bound, which the book-impact card reports instead"
    (is (nil? (:slippage-max-fillable-size
               (market-buy-summary [{:px "101" :sz "1"} {:px "102" :sz "1"}] "3"))))))
