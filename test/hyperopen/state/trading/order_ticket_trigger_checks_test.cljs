(ns hyperopen.state.trading.order-ticket-trigger-checks-test
  "Trigger orders and TP/SL legs from the order ticket go out priced where the
   user put them: stop and take market orders at their trigger, TP/SL offsets
   at the market's tick, TP and SL on the right side of the entry, and no Post
   Only offered where the request cannot carry it."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.api.gateway.orders.commands :as commands]
            [hyperopen.domain.trading.market :as market]
            [hyperopen.domain.trading.validation :as domain-validation]
            [hyperopen.trading.order-form-tpsl-policy :as tpsl-policy]
            [hyperopen.trading.order-type-registry :as order-type-registry]
            [hyperopen.trading.submit-policy :as submit-policy]))

(def ^:private btc-context
  {:active-asset "BTC"
   :asset-idx 0
   :market {:market-type :perp :szDecimals 5 :mark "100"}})

(defn- codes
  [errors]
  (set (map :code errors)))

(deftest stop-and-take-market-orders-are-priced-at-their-trigger-test
  (doseq [[order-type tpsl] [[:stop-market "sl"] [:take-market "tp"]]]
    (let [{:keys [form]} (submit-policy/prepare-order-form-for-submit
                          btc-context
                          {:type order-type :side :sell :size "1"
                           :price "106.05" :trigger-px "90" :reduce-only true})
          order (first (:orders (commands/build-order-request btc-context form)))]
      (is (= "90" (:p order)) (str order-type " ignores the hidden price left by a market order"))
      (is (= {:isMarket true :triggerPx "90" :tpsl tpsl}
             (into {} (get-in order [:t :trigger])))))))

(deftest tpsl-offsets-resolve-to-the-market-tick-test
  (let [low-context {:market {:market-type :perp :szDecimals 0}}
        trigger (fn [offset]
                  (tpsl-policy/trigger-from-offset-input
                   {:raw-input offset
                    :baseline 0.013717
                    :inverse true
                    :unit :position-percent
                    :price->text #(market/canonical-order-price-string low-context %)}))]
    (testing "a 10% stop on a 0.013717 entry is 0.012345, within a tick, not 0.01235"
      (is (= "0.012345" (trigger "10"))))
    (testing "a negative offset would put the stop above the entry, so it yields no trigger"
      (is (= "" (trigger "-10"))))))

(deftest ticket-tpsl-legs-must-sit-on-the-right-side-of-the-entry-test
  (let [validate (fn [side tp sl]
                   (codes (domain-validation/validate-order-form
                           btc-context
                           {:type :limit :side side :size "1" :price "100" :tif :gtc
                            :tp {:enabled? (some? tp) :trigger tp :is-market true}
                            :sl {:enabled? (some? sl) :trigger sl :is-market true}})))]
    (is (contains? (validate :buy "90" nil) :tpsl/tp-wrong-side))
    (is (contains? (validate :buy nil "110") :tpsl/sl-wrong-side))
    (is (empty? (validate :buy "110" "90")))
    (is (contains? (validate :sell "110" nil) :tpsl/tp-wrong-side))
    (is (contains? (validate :sell nil "90") :tpsl/sl-wrong-side))
    (is (empty? (validate :sell "90" "110"))))
  (testing "a stop market order's entry is its trigger"
    (is (contains? (codes (domain-validation/validate-order-form
                           btc-context
                           {:type :stop-market :side :buy :size "1" :trigger-px "120"
                            :tp {:enabled? true :trigger "115" :is-market true}}))
                   :tpsl/tp-wrong-side))))

(deftest trigger-limit-orders-do-not-offer-post-only-test
  (is (false? (:supports-post-only? (order-type-registry/order-type-entry :stop-limit))))
  (is (false? (:supports-post-only? (order-type-registry/order-type-entry :take-limit))))
  (is (true? (:supports-post-only? (order-type-registry/order-type-entry :scale)))))
