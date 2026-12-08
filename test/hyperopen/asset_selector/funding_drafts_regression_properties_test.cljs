(ns hyperopen.asset-selector.funding-drafts-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.active-asset.funding-policy :as funding-policy]
            [hyperopen.asset-selector.funding-drafts :as funding-drafts]))

(def ^:private mark-gen
  (gen/fmap #(/ % 100) (gen/choose 1 100000000)))

(def ^:private magnitude-text-gen
  (gen/fmap #(.toFixed (/ % 100) 2) (gen/choose 100 1000000000)))

(def ^:private sign-gen
  (gen/elements ["-" "+" ""]))

(defn- sign-multiplier
  [sign]
  (if (= "-" sign) -1 1))

(defn- entry-after-typing
  [mark text]
  (let [effects (funding-drafts/set-funding-hypothetical-value {} "BTC" mark text)
        [_ path by-coin] (first effects)]
    {:path path
     :entry (get by-coin "BTC")}))

(deftest typed-signed-value-derives-signed-size-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [mark mark-gen
                               magnitude magnitude-text-gen
                               sign sign-gen]
                  (let [text (str sign magnitude)
                        {:keys [path entry]} (entry-after-typing mark text)
                        size (js/parseFloat (:size-input entry))
                        expected (* (sign-multiplier sign) (/ (js/parseFloat magnitude) mark))]
                    (and (= [:funding-ui :hypothetical-position-by-coin] path)
                         (= text (:value-input entry))
                         (<= (js/Math.abs (- size expected)) 0.00005001)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest negative-typed-value-never-yields-a-positive-size-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [mark mark-gen
                               magnitude magnitude-text-gen]
                  (let [{:keys [entry]} (entry-after-typing mark (str "-" magnitude))
                        size (js/parseFloat (:size-input entry))]
                    (and (not (js/isNaN size))
                         (<= size 0)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest negative-typed-value-before-and-after-sign-is-sign-symmetric-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [mark mark-gen
                               magnitude magnitude-text-gen]
                  (let [positive (:entry (entry-after-typing mark magnitude))
                        negative (:entry (entry-after-typing mark (str "-" magnitude)))
                        pos-size (js/parseFloat (:size-input positive))
                        neg-size (js/parseFloat (:size-input negative))]
                    (<= (js/Math.abs (+ pos-size neg-size)) 0.00001))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest policy-model-reads-negative-value-as-short-with-absolute-position-value-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [mark mark-gen
                               magnitude magnitude-text-gen
                               sign sign-gen]
                  (let [text (str sign magnitude)
                        model (funding-policy/funding-tooltip-model
                               nil nil "BTC" mark 0.01 nil {:size-input "" :value-input text} nil)
                        short? (= "-" sign)
                        expected-value (js/parseFloat magnitude)]
                    (and (= (if short? :short :long) (:direction model))
                         (= (if short? :short :long) (:hypothetical-side model))
                         (<= (js/Math.abs (- expected-value (:position-value model))) 0.0001)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
