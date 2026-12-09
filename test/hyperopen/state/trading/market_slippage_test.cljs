(ns hyperopen.state.trading.market-slippage-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.state.trading :as trading]
            [hyperopen.state.trading.test-support :as support]))

(defn- approx= [a b]
  (support/approx= a b))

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
