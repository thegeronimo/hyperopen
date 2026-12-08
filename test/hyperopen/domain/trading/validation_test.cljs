(ns hyperopen.domain.trading.validation-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.domain.trading.validation :as validation]))

(defn- validation-codes [errors]
  (set (map :code errors)))

(defn- limit-price-codes [price]
  (validation-codes
   (validation/validate-order-form {:market {:szDecimals 2 :market-type :perp}}
                                   {:type :limit :side :sell :size "1" :price price})))

(deftest price-and-trigger-text-must-be-complete-positive-decimals-test
  (testing "text that parseFloat reads only a prefix of is rejected"
    (doseq [price ["1,50" "1.2.3" "95abc" "Infinity" "-Infinity" "NaN" "1e5" "$1" "-1"]]
      (is (= #{:order/price-required} (limit-price-codes price))
          (str "price " (pr-str price)))))
  (testing "non-finite numbers are rejected"
    (doseq [price [js/NaN js/Infinity]]
      (is (= #{:order/price-required} (limit-price-codes price)))))
  (testing "complete positive decimals and finite numbers still validate"
    (doseq [price ["1.5" " 1.5 " "1." ".5" "+1.5" "100" 1.5 100]]
      (is (= #{} (limit-price-codes price))
          (str "price " (pr-str price)))))
  (testing "stop trigger text is checked the same way"
    (is (= #{:order/trigger-required}
           (validation-codes
            (validation/validate-order-form
             {:type :stop-market :side :sell :size "1" :trigger-px "95,5"})))))
  (testing "scale endpoints are checked the same way"
    (is (contains? (validation-codes
                    (validation/validate-order-form
                     {:type :scale :side :buy :size "10"
                      :scale {:start "12abc" :end "10" :count 2 :skew "1"}}))
                   :scale/inputs-invalid)))
  (testing "enabled TP/SL triggers and limit prices are checked the same way"
    (let [base {:type :limit :side :buy :size "1" :price "100"}]
      (is (= [:tpsl/tp-trigger-required :tpsl/sl-trigger-required]
             (mapv :code (validation/validate-order-form
                          (assoc base
                                 :tp {:enabled? true :trigger "120x"}
                                 :sl {:enabled? true :trigger "60,5"})))))
      (is (= [:tpsl/sl-trigger-required]
             (mapv :code (validation/validate-order-form
                          (assoc base :sl {:enabled? true :trigger "60" :limit "59abc"})))))
      (is (= []
             (validation/validate-order-form
              (assoc base
                     :tp {:enabled? true :trigger "120" :limit ""}
                     :sl {:enabled? true :trigger "60" :limit "59.5"}))))))
  (testing "TWAP trigger and stop prices are checked the same way"
    (is (= [:twap/trigger-price-invalid :twap/stop-price-invalid]
           (mapv :code (validation/validate-order-form
                        {:type :twap :side :buy :size "1" :price ""
                         :twap {:hours 0 :minutes 30 :randomize false
                                :trigger-px "95abc" :stop-px "1.2.3"}}))))))
