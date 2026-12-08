(ns hyperopen.views.vaults.detail-vm.context-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.vaults.detail-vm.context :as context]
            [hyperopen.views.vaults.detail.format :as vf]
            [hyperopen.views.vaults.detail.hero :as hero]))

(def ^:private tvl-source-gen
  (gen/one-of [(gen/return :absent)
               (gen/return nil)
               (gen/return 0)
               (gen/return "0")
               (gen/double* {:infinite? false :NaN? false})
               (gen/fmap str (gen/double* {:infinite? false :NaN? false}))
               (gen/elements ["junk" "" "   " "NaN" "Infinity"])]))

(defn- with-tvl
  [tvl]
  (if (= :absent tvl) {} {:tvl tvl}))

(defn- reference-parse
  [value]
  (cond
    (and (number? value) (js/isFinite value)) value
    (and (string? value)
         (seq (str/trim value))
         (js/isFinite (js/Number (str/trim value)))) (js/Number (str/trim value))
    :else nil))

(deftest detail-tvl-is-details-then-row-then-nil-never-a-false-zero-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [details-tvl tvl-source-gen
                               row-tvl tvl-source-gen]
                  (let [tvl (:tvl (context/detail-metrics-context
                                   {}
                                   (with-tvl details-tvl)
                                   (with-tvl row-tvl)
                                   nil
                                   nil))
                        expected (let [d (reference-parse (when-not (= :absent details-tvl) details-tvl))
                                       r (reference-parse (when-not (= :absent row-tvl) row-tvl))]
                                   (or d r))]
                    (= expected tvl))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest detail-tvl-is-nil-when-neither-source-supplies-a-number-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [details-tvl (gen/elements [:absent nil "" "junk" "NaN"])
                               row-tvl (gen/elements [:absent nil "" "junk" "Infinity"])]
                  (nil? (:tvl (context/detail-metrics-context
                               {}
                               (with-tvl details-tvl)
                               (with-tvl row-tvl)
                               nil
                               nil)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private missing-tvl-source-gen
  (gen/elements [:absent nil "" "   " "junk" "NaN" "Infinity" "-Infinity"]))

(def ^:private missing-metrics-gen
  (gen/one-of [(gen/fmap (fn [[details-tvl row-tvl]]
                           (context/detail-metrics-context {}
                                                           (with-tvl details-tvl)
                                                           (with-tvl row-tvl)
                                                           nil
                                                           nil))
                         (gen/tuple missing-tvl-source-gen missing-tvl-source-gen))
               (gen/fmap (fn [tvl] {:tvl tvl})
                         (gen/elements [nil ##NaN ##Inf ##-Inf "junk" :tvl "" []]))]))

(def ^:private finite-tvl-gen
  (gen/one-of [(gen/return 0)
               (gen/double* {:infinite? false :NaN? false})
               gen/large-integer]))

(defn- tvl-card-value
  [tree]
  (some #(when (and (vector? %)
                    (vector? (nth % 2 nil))
                    (= "TVL" (last (nth % 2))))
           (last (nth % 3)))
        (tree-seq coll? seq tree)))

(defn- render-tvl-card
  [metrics]
  (tvl-card-value (hero/hero-section {:loading? false
                                      :name "Vault A"
                                      :vault-address "0x1234567890abcdef1234567890abcdef12345678"
                                      :metrics metrics}
                                     {})))

(deftest hero-tvl-card-shows-missing-placeholder-not-zero-dollars-for-missing-tvl-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [metrics missing-metrics-gen]
                  (let [value (render-tvl-card metrics)]
                    (and (= "—" value)
                         (not= "$0.00" value)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest hero-tvl-card-formats-finite-tvl-as-currency-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [tvl finite-tvl-gen]
                  (let [value (render-tvl-card {:tvl tvl})]
                    (and (string? value)
                         (str/starts-with? (str/replace value "-" "") "$")
                         (= (vf/format-currency tvl) value)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
