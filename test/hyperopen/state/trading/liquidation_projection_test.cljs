(ns hyperopen.state.trading.liquidation-projection-test
  "The ticket's liquidation price is the post-fill position's: it follows the
  order's side, size, margin mode and leverage."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.domain.trading.liquidation :as liquidation]
            [hyperopen.state.trading :as trading]))

(defn- near? [a b tol] (and (number? a) (<= (js/Math.abs (- a b)) tol)))

(defn- btc-state [positions]
  {:active-asset "BTC"
   :active-market {:coin "BTC" :mark 100000 :maxLeverage 40 :szDecimals 5}
   :orderbooks {}
   :webdata2 {:clearinghouseState {:withdrawable "10000"
                                   :crossMaintenanceMarginUsed "0"
                                   :marginSummary {:accountValue "10000" :totalMarginUsed "0"}
                                   :crossMarginSummary {:accountValue "10000" :totalMarginUsed "0"}
                                   :assetPositions positions}}})

(defn- form [side size mode leverage]
  (assoc (trading/default-order-form)
         :type :limit :side side :size size :price "100000"
         :margin-mode mode :ui-leverage leverage))

(defn- liq [state f] (:liquidation-price (trading/order-summary state f)))

(deftest an-isolated-order-liquidates-within-one-over-its-leverage-test
  (let [state (btc-state [])]
    (testing "a 20x isolated sell liquidates just above the price"
      (let [p (liq state (form :sell "0.01" :isolated 20))]
        (is (near? (+ 100000 (/ 3750 1.0125)) p 1e-6))
        (is (<= (- p 100000) 5000))))
    (testing "a 20x isolated buy liquidates just below it"
      (let [p (liq state (form :buy "0.01" :isolated 20))]
        (is (near? (- 100000 (/ 3750 0.9875)) p 1e-6))
        (is (<= (- 100000 p) 5000))))
    (testing "leverage moves it"
      (is (> (liq state (form :buy "0.01" :isolated 20))
             (liq state (form :buy "0.01" :isolated 5)))))))

(deftest a-cross-order-is-backed-by-the-account-test
  (let [state (btc-state [])]
    (testing "0.01 BTC against a 10,000 account cannot be liquidated by a long's price fall"
      (is (nil? (liq state (form :buy "0.01" :cross 20)))))
    (testing "a short is liquidated where the account runs out"
      (is (near? (+ 100000 (/ (- 10000 12.5) 0.01 1.0125))
                 (liq state (form :sell "0.01" :cross 20)) 1e-6)))
    (testing "cross and isolated differ"
      (is (not= (liq state (form :sell "0.01" :cross 20))
                (liq state (form :sell "0.01" :isolated 20)))))))

(deftest an-order-that-flips-a-position-reads-the-new-side-test
  (let [state (btc-state [{:position {:coin "BTC" :szi "1" :entryPx "100000"
                                      :liquidationPx "80000" :marginUsed "5000"
                                      :leverage {:type "cross" :value 20}}}])
        state (assoc-in state [:webdata2 :clearinghouseState :crossMaintenanceMarginUsed] "1250")]
    (testing "selling 2 BTC leaves a 1 BTC short, liquidated above the price"
      (is (> (liq state (form :sell "2" :cross 20)) 100000)))
    (testing "with no order size the ticket shows the position's own price"
      (is (= 80000 (liq state (form :sell "" :cross 20)))))))

(deftest closing-the-position-has-no-liquidation-price-test
  (is (nil? (liquidation/liquidation-price {:size 1 :order-size -1 :price 100 :max-leverage 40
                                            :leverage 20 :margin-mode :cross :account-value 1000}))))

(deftest reducing-an-isolated-position-keeps-its-margin-share-test
  (let [full (liquidation/liquidation-price {:size 2 :order-size 0.000001 :price 100 :max-leverage 40
                                             :leverage 10 :margin-mode :isolated :position-margin 20})
        half (liquidation/liquidation-price {:size 2 :order-size -1 :price 100 :max-leverage 40
                                             :leverage 10 :margin-mode :isolated :position-margin 20})]
    (is (near? full half 1e-3) "halving the size and its margin leaves the price where it was")))

(deftest a-unified-account-flags-the-order-it-cannot-project-test
  (let [state (assoc (btc-state []) :account {:mode :unified})
        summary (trading/order-summary state (form :sell "0.01" :cross 20))]
    (is (nil? (:liquidation-price summary)))
    (is (true? (:liquidation-unprojected? summary)))
    (is (false? (:liquidation-unprojected? (trading/order-summary state (form :sell "" :cross 20)))))
    (is (false? (:liquidation-unprojected? (trading/order-summary (btc-state []) (form :sell "0.01" :cross 20)))))))
