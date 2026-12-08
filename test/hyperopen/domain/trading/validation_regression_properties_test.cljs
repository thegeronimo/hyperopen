(ns hyperopen.domain.trading.validation-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.domain.trading.validation :as validation]
            [hyperopen.state.trading :as trading]
            [hyperopen.views.trade.order-form-vm :as vm]))

(def ^:private minutes-per-day 1440)

(def ^:private shortest-twap-runtime-minutes 5)

(def ^:private longest-twap-runtime-minutes (* 7 minutes-per-day))

(def ^:private runtime-invalid-message
  (validation/validation-error-message :twap/runtime-invalid))

(def ^:private twap-runtime-gen
  (gen/hash-map :days (gen/choose 0 8)
                :hours (gen/choose 0 30)
                :minutes (gen/choose 0 120)))

(defn- runtime-in-venue-range? [{:keys [days hours minutes]}]
  (<= shortest-twap-runtime-minutes
      (+ (* days minutes-per-day) (* hours 60) minutes)
      longest-twap-runtime-minutes))

(def ^:private twap-context
  {:active-asset "BTC"
   :market {:coin "BTC" :market-type :perp :szDecimals 4 :mark 100}
   :orderbook {:bids [{:px "99" :sz "5"}]
               :asks [{:px "101" :sz "5"}]}})

(defn- twap-form [runtime side]
  {:type :twap
   :side side
   :size "2"
   :twap (assoc runtime :randomize false)})

(deftest twap-runtime-error-names-no-required-field-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [runtime twap-runtime-gen
                               side (gen/elements [:buy :sell])]
                  (let [errors (validation/validate-order-form twap-context (twap-form runtime side))
                        codes (set (map :code errors))]
                    (if (runtime-in-venue-range? runtime)
                      (and (not (contains? codes :twap/runtime-invalid))
                           (empty? (validation/submit-required-fields errors)))
                      (and (contains? codes :twap/runtime-invalid)
                           (empty? (validation/submit-required-fields errors)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- twap-ticket-state [runtime side]
  {:active-asset "BTC"
   :active-market {:coin "BTC"
                   :quote "USDC"
                   :mark 100
                   :maxLeverage 40
                   :market-type :perp
                   :szDecimals 4}
   :orderbooks {"BTC" {:bids [{:px "99"}]
                       :asks [{:px "101"}]}}
   :webdata2 {:clearinghouseState {:marginSummary {:accountValue "1000"
                                                   :totalMarginUsed "250"}}}
   :order-form (merge (trading/default-order-form)
                      {:type :twap
                       :side side
                       :size "2"
                       :twap (merge (:twap (trading/default-order-form))
                                    runtime
                                    {:randomize false})})
   :order-form-ui (merge (trading/default-order-form-ui)
                         {:entry-mode :pro
                          :size-input-mode :base
                          :size-display "2"})})

(deftest twap-ticket-explains-out-of-range-runtime-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [runtime twap-runtime-gen
                               side (gen/elements [:buy :sell])]
                  (let [submit (:submit (vm/order-form-vm (twap-ticket-state runtime side)))]
                    (if (runtime-in-venue-range? runtime)
                      (not= runtime-invalid-message (:tooltip submit))
                      (and (true? (:disabled? submit))
                           (= :validation-errors (:reason submit))
                           (= runtime-invalid-message (:tooltip submit)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
