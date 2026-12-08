(ns hyperopen.views.account-info.position-tpsl-modal.fields-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.account-info.position-tpsl-modal.fields :as fields]))

(def ^:private locale-gen
  (gen/elements ["en-US" "de-DE" nil]))

(def ^:private tiny-number-gen
  (gen/one-of [(gen/return 0)
               (gen/return -0.0)
               (gen/return 0.0)
               (gen/return 1e-12)
               (gen/return -1e-12)
               (gen/return 1e-9)
               (gen/double* {:infinite? false :NaN? false :min -9e-9 :max 9e-9})]))

(def ^:private unparseable-text-gen
  (gen/elements ["" "abc" "   " "-" "." "NaN"]))

(def ^:private mid-number-gen
  (gen/one-of [(gen/double* {:infinite? false :NaN? false :min 1e-6 :max 1e9})
               (gen/fmap - (gen/double* {:infinite? false :NaN? false :min 1e-6 :max 1e9}))
               (gen/fmap #(/ % 100) (gen/choose 1 100000000))]))

(defn- parse-en-us
  [text]
  (js/parseFloat (str/replace text "," "")))

(deftest usd-input-text-collapses-zero-and-unparseable-values-to-bare-zero-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [modal-locale locale-gen
                               value (gen/one-of [tiny-number-gen unparseable-text-gen])]
                  (let [text (fields/usd-input-text {:locale modal-locale} value)]
                    (and (= "0" text)
                         (not (str/includes? text "."))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest usd-input-text-keeps-meaningful-amounts-formatted-and-round-trippable-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [modal-locale locale-gen
                               value mid-number-gen]
                  (let [text (fields/usd-input-text {:locale modal-locale} value)]
                    (and (not= "0" text)
                         (some? (re-matches #"-?[0-9,]+\.[0-9]{2}" text))
                         (<= (js/Math.abs (- (parse-en-us text) value))
                             (+ 0.005 (* 1e-9 (js/Math.abs value))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
