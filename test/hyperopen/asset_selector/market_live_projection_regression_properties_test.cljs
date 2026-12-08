(ns hyperopen.asset-selector.market-live-projection-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.asset-selector.market-live-projection :as projection]))

(def ^:private price-gen
  (gen/fmap #(/ % 100) (gen/choose 1 100000000)))

(def ^:private quantity-gen
  (gen/fmap #(/ % 10) (gen/choose 0 100000000)))

(def ^:private funding-rate-gen
  (gen/fmap #(/ % 10000000) (gen/choose -100000 100000)))

(def ^:private representation-gen
  (gen/elements [:string :number]))

(defn- render
  [representation n]
  (if (= :string representation) (str n) n))

(defn- close?
  [expected actual]
  (and (number? actual)
       (<= (js/Math.abs (- expected actual))
           (* 1.0e-9 (max 1 (js/Math.abs expected))))))

(defn- project
  [ctx]
  (let [market {:key "perp:BTC" :coin "BTC" :market-type :perp
                :mark 1 :markRaw "1" :change24h 0 :change24hPct 0
                :volume24h 0 :fundingRate 0 :openInterest 0}
        state {:asset-selector {:markets [market]
                                :market-by-key {"perp:BTC" market}
                                :market-index-by-key {"perp:BTC" 0}}}
        next-state (projection/apply-active-asset-ctx-update state "BTC" ctx)]
    (get-in next-state [:asset-selector :market-by-key "perp:BTC"])))

(deftest perp-ctx-update-derives-mark-change-open-interest-and-funding-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [mark price-gen
                               prev-day price-gen
                               volume quantity-gen
                               open-interest quantity-gen
                               funding-rate funding-rate-gen
                               representation representation-gen]
                  (let [render* #(render representation %)
                        patched (project {:markPx (render* mark)
                                          :prevDayPx (render* prev-day)
                                          :dayNtlVlm (render* volume)
                                          :openInterest (render* open-interest)
                                          :funding (render* funding-rate)})]
                    (and (close? mark (:mark patched))
                         (close? (- mark prev-day) (:change24h patched))
                         (close? (* 100 (/ (- mark prev-day) prev-day)) (:change24hPct patched))
                         (close? volume (:volume24h patched))
                         (close? (* open-interest mark) (:openInterest patched))
                         (close? funding-rate (:fundingRate patched))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest perp-ctx-update-is-identical-for-string-and-number-fields-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [mark price-gen
                               prev-day price-gen
                               volume quantity-gen
                               open-interest quantity-gen
                               funding-rate funding-rate-gen]
                  (let [numeric {:markPx mark :prevDayPx prev-day
                                 :dayNtlVlm volume :openInterest open-interest
                                 :funding funding-rate}
                        textual (into {} (map (fn [[k v]] [k (str v)])) numeric)]
                    (= (dissoc (project numeric) :markRaw :prevDayRaw)
                       (dissoc (project textual) :markRaw :prevDayRaw)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest perp-ctx-update-ignores-a-mid-price-when-mark-is-reported-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [mark price-gen
                               mid price-gen
                               prev-day price-gen]
                  (let [patched (project {:markPx (str mark) :midPx (str mid) :prevDayPx (str prev-day)})]
                    (close? mark (:mark patched)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
