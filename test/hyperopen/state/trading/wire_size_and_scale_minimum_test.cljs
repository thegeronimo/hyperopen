(ns hyperopen.state.trading.wire-size-and-scale-minimum-test
  "Order sizes go on the wire floored to the market's szDecimals without float
   error and without exponent notation, and a scale ladder only validates when
   every leg clears the $10 minimum at the price and size actually sent."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.api.gateway.orders.commands :as commands]
            [hyperopen.domain.trading.core :as trading-core]
            [hyperopen.domain.trading.validation :as domain-validation]))

(defn- perp-context
  [sz-decimals]
  {:active-asset "ZETA"
   :asset-idx 7
   :market {:market-type :perp :szDecimals sz-decimals}})

(defn- codes
  [errors]
  (set (map :code errors)))

(deftest floor-size-to-decimals-is-exact-on-lot-aligned-sizes-test
  (is (= 0.29 (trading-core/floor-size-to-decimals 0.29 2)))
  (is (= 0.57 (trading-core/floor-size-to-decimals 0.57 2)))
  (is (= 1.13 (trading-core/floor-size-to-decimals 1.13 2)))
  (is (= 0.29 (trading-core/floor-size-to-decimals 0.295 2)))
  (is (= (trading-core/floor-size-to-decimals 0.295 2)
         (trading-core/floor-size-to-decimals
          (trading-core/floor-size-to-decimals 0.295 2) 2))))

(deftest size-wire-text-is-a-plain-truncated-decimal-test
  (is (= "0.0000005" (trading-core/size->wire-text 0.0000005 7)))
  (is (= "0.12345" (trading-core/size->wire-text 0.123456789 5)))
  (is (= "0.23" (trading-core/size->wire-text (* 2.3 0.1) 2)))
  (is (= "173" (trading-core/size->wire-text 173.58 0)))
  (is (nil? (trading-core/size->wire-text 0.4 0)))
  (is (nil? (trading-core/size->wire-text 0 2))))

(deftest a-large-lot-aligned-size-keeps-its-last-lot-test
  (testing "past 1e12 scaled units the float error exceeds 0.001 of a unit"
    (is (= 300002.93310731 (trading-core/floor-size-to-decimals 300002.93310731 8)))
    (is (= "300002.93310731" (trading-core/size->wire-text 300002.93310731 8)))
    (is (= "567886864.76463" (trading-core/size->wire-text 567886864.76463 5))))
  (testing "an off-grid size still floors and is never pushed up"
    (is (= "300002.93310731" (trading-core/size->wire-text 300002.9331073165 8)))
    (is (= "1000000000000" (trading-core/size->wire-text 1000000000000.4 0)))))

(deftest scale-ladder-legs-are-whole-lots-on-the-wire-test
  (testing "0.58 split in two at 2 decimals is 0.29 + 0.29, not 0.28 + 0.28"
    (let [request (commands/build-order-request
                   (perp-context 2)
                   {:type :scale :side :buy :size "0.58"
                    :scale {:count 2 :skew 1 :start "150" :end "160"}})]
      (is (= ["0.29" "0.29"] (mapv :s (:orders request))))))
  (testing "0.3 in three at 1 decimal is three 0.1 legs, never zero-size legs"
    (is (= [1 1 1]
           (mapv #(js/Math.round (* 10 (:size %)))
                 (trading-core/scale-order-legs "0.3" "3" "1" "100" "90" {:sz-decimals 1})))))
  (testing "tiny legs never use exponent notation"
    (is (= ["0.0000005" "0.0000005"]
           (mapv :s (commands/build-scale-orders 1 :buy {:size 0.000001 :count 2 :skew 1}
                                                 "100" "90" false false))))))

(deftest standard-and-tpsl-wire-sizes-are-truncated-to-sz-decimals-test
  (let [request (commands/build-order-request
                 (perp-context 5)
                 {:type :limit :side :buy :size "0.123456789" :price "100" :tif :gtc
                  :tp {:enabled? true :trigger "110" :is-market true}})]
    (is (= ["0.12345" "0.12345"] (mapv :s (:orders request)))))
  (is (nil? (commands/build-order-request
             (perp-context 0)
             {:type :limit :side :buy :size "0.4" :price "100" :tif :gtc}))))

(deftest scale-validation-checks-every-leg-at-its-wire-notional-test
  (testing "an interior leg of $9 blocks submit even when both endpoints clear $10"
    (is (contains? (codes (domain-validation/validate-order-form
                           (perp-context 0)
                           {:type :scale :side :buy :size "5"
                            :scale {:count "3" :skew "2" :start "12" :end "6"}}))
                   :scale/endpoint-notional-too-small)))
  (testing "a leg that clears $10 only before the price is truncated to 5 significant figures"
    (is (contains? (codes (domain-validation/validate-order-form
                           (perp-context 2)
                           {:type :scale :side :buy :size "1.62"
                            :scale {:count "2" :skew "1" :start "12.34599" :end "20"}}))
                   :scale/endpoint-notional-too-small)))
  (testing "a ladder whose every wire leg clears $10 validates"
    (is (not (contains? (codes (domain-validation/validate-order-form
                                (perp-context 0)
                                {:type :scale :side :buy :size "6"
                                 :scale {:count "3" :skew "1" :start "12" :end "11"}}))
                        :scale/endpoint-notional-too-small)))))

(deftest a-size-below-one-lot-is-an-invalid-size-test
  (is (contains? (codes (domain-validation/validate-order-form
                         (perp-context 0)
                         {:type :limit :side :buy :size "0.4" :price "100" :tif :gtc}))
                 :order/size-invalid))
  (is (not (contains? (codes (domain-validation/validate-order-form
                              (perp-context 0)
                              {:type :limit :side :buy :size "1" :price "100" :tif :gtc}))
                      :order/size-invalid))))
