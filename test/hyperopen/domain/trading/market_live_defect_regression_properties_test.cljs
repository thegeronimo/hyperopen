(ns hyperopen.domain.trading.market-live-defect-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.domain.trading.core :as core]
            [hyperopen.domain.trading.market :as market]))

(def ^:private market-gen
  (gen/let [spot? gen/boolean
            sz-decimals (gen/choose 0 5)]
    {:market-type (if spot? :spot :perp) :szDecimals sz-decimals}))

(def ^:private integer-price-gen
  (gen/one-of [(gen/large-integer* {:min 1 :max 89999999})
               (gen/fmap #(* % 1000) (gen/large-integer* {:min 1 :max 89999}))
               (gen/elements [10000 999939 1000000 12345678])]))

(deftest integer-order-prices-are-sent-unchanged-property-test
  (let [result (tc/quick-check
                300
                (prop/for-all [m market-gen
                               price integer-price-gen]
                  (= (str price)
                     (market/canonical-order-price-string {:market m} price))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest order-prices-never-exceed-the-input-property-test
  (let [result (tc/quick-check
                300
                (prop/for-all [m market-gen
                               mantissa (gen/large-integer* {:min 1 :max 9999999})
                               exponent (gen/choose 0 8)]
                  (let [price (/ mantissa (js/Math.pow 10 exponent))
                        formatted (market/canonical-order-price-string {:market m} price)]
                    (or (nil? formatted)
                        (<= (core/parse-num formatted) price)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest float-noise-below-a-tick-still-floors-to-the-tick-test
  (is (= "0.29" (market/canonical-order-price-string {:market {:market-type :perp :szDecimals 1}} 0.29)))
  (is (= "0.29" (market/base-size-string {:market {:szDecimals 2}} 0.29))))

(defn- spot-context
  [sz-decimals usdc]
  {:market {:market-type :spot :szDecimals sz-decimals}
   :spot {:clearinghouse-state {:balances [{:coin "USDC" :total (str usdc) :hold "0"}]}}})

(def ^:private percent-case-gen
  (gen/let [sz-decimals (gen/choose 0 4)
            usdc (gen/choose 1 5000)
            percent (gen/choose 1 100)
            price (gen/fmap #(/ % 100) (gen/choose 1 500000))]
    {:sz-decimals sz-decimals :usdc usdc :percent percent :price price}))

(deftest percent-sized-spot-buys-never-keep-a-size-the-balance-cannot-pay-for-property-test
  (let [result (tc/quick-check
                300
                (prop/for-all [{:keys [sz-decimals usdc percent price]} percent-case-gen
                               stale-size (gen/elements ["0.01" "1" "250"])]
                  (let [form {:type :limit :side :buy :price (str price)
                              :size stale-size :size-display "9" :size-percent percent}
                        synced (market/sync-size-from-percent (spot-context sz-decimals usdc) form)
                        size (core/parse-num (:size synced))
                        affordable (* usdc (/ percent 100))
                        lot (js/Math.pow 10 (- sz-decimals))]
                    (and (= percent (:size-percent synced))
                         (if (number? size)
                           (<= (* size price) (* affordable (+ 1 1e-9)))
                           (and (= "" (:size synced))
                                (= "" (:size-display synced))
                                (< (/ affordable price) (* lot (+ 1 1e-9)))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest percent-sizing-keeps-the-form-while-no-price-or-balance-is-known-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [percent (gen/choose 1 100)
                               size (gen/elements ["" "0.5" "3"])]
                  (let [form {:type :limit :side :buy :price "" :size size :size-display "7" :size-percent percent}
                        synced (market/sync-size-from-percent (spot-context 2 100) form)]
                    (and (= size (:size synced)) (= "7" (:size-display synced))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
