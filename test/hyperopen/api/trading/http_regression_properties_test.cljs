(ns hyperopen.api.trading.http-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.trading.http :as http]
            [hyperopen.domain.trading.market :as market]
            [hyperopen.runtime.validation :as validation]
            [hyperopen.schema.contracts]))

(def ^:private padding-gen
  (gen/elements ["" " " "\n" "\t " "  \r\n"]))

(def ^:private plain-text-body-gen
  (gen/fmap (fn [[word words]]
              (str/join " " (cons word words)))
            (gen/tuple (gen/elements ["Failed" "Internal" "Bad" "Rate" "upstream" "nonce" "<html>"])
                       (gen/vector gen/string-alphanumeric 0 6))))

(def ^:private json-scalar-gen
  (gen/one-of [gen/small-integer
               gen/string-alphanumeric
               gen/boolean
               (gen/return nil)]))

(def ^:private json-object-gen
  (gen/let [status (gen/elements ["ok" "err"])
            extra (gen/map (gen/elements [:response :error :data :type :statuses])
                           (gen/one-of [json-scalar-gen
                                        (gen/vector json-scalar-gen 0 3)
                                        (gen/map (gen/elements [:type :data :oid]) json-scalar-gen
                                                 {:max-elements 3})])
                           {:max-elements 3})]
    (assoc extra :status status)))

(def ^:private body-case-gen
  (gen/let [status (gen/choose 100 599)
            kind (gen/elements [:blank :plain :json])
            lead padding-gen
            trail padding-gen
            text plain-text-body-gen
            blank (gen/elements [nil "" " " "\n\t"])
            payload json-object-gen]
    (case kind
      :blank {:status status :raw blank :kind :blank}
      :plain {:status status :raw (str lead text trail) :kind :plain :text text}
      :json {:status status
             :raw (str lead (js/JSON.stringify (clj->js payload)) trail)
             :kind :json
             :payload payload})))

(defn- expected-parse
  [{:keys [status kind text payload]}]
  (case kind
    :blank {:status "err" :error (str "HTTP " status)}
    :plain {:status "err" :error (str/trim text)}
    :json payload))

(deftest exchange-text-body-parses-json-and-surfaces-plain-text-errors-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [body-case body-case-gen]
                  (= (expected-parse body-case)
                     (http/parse-text-body (:raw body-case) (:status body-case)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- settled-thenable
  [outcome]
  (js-obj "then" (fn [on-ok on-err]
                   (let [[kind value] outcome
                         next-outcome (try
                                        (case kind
                                          :ok [:ok (if on-ok (on-ok value) value)]
                                          :err (if on-err [:ok (on-err value)] outcome))
                                        (catch :default e [:err e]))
                         [next-kind next-value] next-outcome]
                     (if (and (= :ok next-kind)
                              (some? next-value)
                              (fn? (.-then next-value)))
                       next-value
                       (settled-thenable next-outcome))))
          "catch" (fn [on-err]
                    (let [[kind value] outcome]
                      (if (= :err kind)
                        (settled-thenable (try [:ok (on-err value)]
                                               (catch :default e [:err e])))
                        (settled-thenable outcome))))))

(defn- fetch-like-response
  [raw status]
  (js-obj "status" status
          "text" (fn [] (settled-thenable [:ok (if (nil? raw) "" raw)]))
          "json" (fn []
                   (settled-thenable
                    (try
                      [:ok (js/JSON.parse (if (nil? raw) "" raw))]
                      (catch :default e [:err e]))))))

(defn- settle
  [thenable]
  (let [outcome (atom [:pending])]
    (-> thenable
        (.then (fn [value] (reset! outcome [:ok value]))
               (fn [error] (reset! outcome [:err error]))))
    @outcome))

(deftest exchange-response-parsing-never-rejects-on-text-or-empty-bodies-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [body-case body-case-gen]
                  (= [:ok (expected-parse body-case)]
                     (settle (http/parse-json! (fetch-like-response (:raw body-case)
                                                                    (:status body-case)))))))]
    (is (true? (validation/validation-enabled?)))
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private market-price-case-gen
  (gen/let [side (gen/elements [:buy :sell])
            sz-decimals (gen/choose 0 5)
            mantissa (gen/choose 1 9999999)
            scale (gen/choose 0 6)
            slippage-hundredths (gen/choose 0 1000)
            slippage-as-string? gen/boolean]
    (let [px (/ mantissa (js/Math.pow 10 scale))
          slippage (/ slippage-hundredths 100)]
      {:side side
       :sz-decimals sz-decimals
       :px px
       :slippage slippage
       :context {:market {:szDecimals sz-decimals
                          :market-type :perp}
                 :orderbook {:asks [{:px (str px)}]
                             :bids [{:px (str px)}]}}
       :form {:side side
              :slippage (if slippage-as-string? (str slippage) slippage)}})))

(defn- fraction-digits
  [price-text]
  (count (second (str/split price-text #"\." 2))))

(defn- significant-digits
  [price-text]
  (count (str/replace (str/replace price-text "." "") #"^0+" "")))

(deftest market-order-price-is-a-tick-and-sig-fig-bounded-decimal-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [side sz-decimals px slippage context form]} market-price-case-gen]
                  (let [price-text (:price (market/apply-market-price context form))
                        adjusted (* px (if (= :buy side)
                                         (+ 1 (/ slippage 100))
                                         (- 1 (/ slippage 100))))
                        max-decimals (- 6 sz-decimals)
                        parsed (some-> price-text js/parseFloat)
                        integer-text? (and (string? price-text) (not (str/includes? price-text ".")))]
                    (or (and (nil? price-text)
                             (< adjusted (js/Math.pow 10 (- max-decimals))))
                        (and (string? price-text)
                             (some? (re-matches #"\d+(\.\d*[1-9])?" price-text))
                             (<= (fraction-digits price-text) max-decimals)
                             (or integer-text? (<= (significant-digits price-text) 5))
                             (pos? parsed)
                             (<= parsed (* adjusted (+ 1 1e-12)))
                             (< (- adjusted parsed)
                                (+ (* adjusted 1e-4) (js/Math.pow 10 (- max-decimals)))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
