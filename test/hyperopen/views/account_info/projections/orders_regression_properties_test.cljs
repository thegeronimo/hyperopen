(ns hyperopen.views.account-info.projections.orders-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.trading.cancel-request :as cancel-request]
            [hyperopen.views.account-info.projections.orders :as orders]))

(def ^:private asset-id-aliases
  [:asset-id :assetId :asset-idx :assetIdx :asset :a])

(def ^:private dex-gen
  (gen/elements [nil "" "xyz" "abc"]))

(def ^:private base-coin-gen
  (gen/elements ["SILVER" "GOLD" "BTC" "TSLA" "NVDA"]))

(def ^:private asset-id-number-gen
  (gen/large-integer* {:min 0 :max 199999}))

(def ^:private asset-id-value-gen
  (gen/bind asset-id-number-gen
            (fn [n]
              (gen/elements [n (str n)]))))

(def ^:private oid-gen
  (gen/bind (gen/large-integer* {:min 1 :max 999999999})
            (fn [n]
              (gen/elements [n (str n)]))))

(defn- order-coin
  [dex base]
  (if (seq dex)
    (str dex ":" base)
    base))

(def ^:private open-order-case-gen
  (gen/let [dex dex-gen
            base base-coin-gen
            alias (gen/elements asset-id-aliases)
            placement (gen/elements [:root :nested])
            asset-id asset-id-value-gen
            oid oid-gen
            conflicting-idx (gen/large-integer* {:min 0 :max 400})
            market-entry? gen/boolean]
    (let [coin (order-coin dex base)
          order-fields (cond-> {:coin coin
                                :oid oid
                                :limitPx "64.2"
                                :side "B"
                                :sz "1"}
                         (some? dex) (assoc :dex dex))
          raw (case placement
                :root (merge {:order order-fields} {alias asset-id})
                :nested {:order (assoc order-fields alias asset-id)})]
      {:raw raw
       :asset-id asset-id
       :oid oid
       :state {:asset-contexts {coin {:idx conflicting-idx}
                                (keyword coin) {:idx conflicting-idx}}
               :asset-selector {:market-by-key (if market-entry?
                                                 {(str "perp:" coin) {:key (str "perp:" coin)
                                                                      :coin coin
                                                                      :dex dex
                                                                      :idx conflicting-idx}}
                                                 {})}}})))

(defn- parse-int-reference
  [value]
  (if (number? value)
    value
    (js/parseInt value 10)))

(deftest normalize-open-order-preserves-asset-id-under-every-alias-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [raw asset-id]} open-order-case-gen]
                  (= asset-id (:asset-id (orders/normalize-open-order raw)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest cancel-of-normalized-open-order-targets-row-asset-id-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [raw asset-id oid state]} open-order-case-gen]
                  (let [row (orders/normalize-open-order raw)
                        request (cancel-request/build-cancel-orders-request state [row])]
                    (= {:action {:type "cancel"
                                 :cancels [{:a (parse-int-reference asset-id)
                                            :o (parse-int-reference oid)}]}}
                       request))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
