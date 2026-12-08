(ns hyperopen.vaults.application.list-vm.rows-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.endpoints.vaults.snapshots :as snapshots]
            [hyperopen.vaults.application.list-vm.rows :as rows]))

(def ^:private all-ranges
  [:day :week :month :three-month :six-month :one-year :two-year :all-time])

(def ^:private preference-by-range
  {:day [:day :week :month :all-time]
   :week [:week :month :all-time :day]
   :month [:month :week :all-time :day]
   :three-month [:all-time :month :week :day]
   :six-month [:all-time :month :week :day]
   :one-year [:all-time :month :week :day]
   :two-year [:all-time :month :week :day]
   :all-time [:all-time :month :week :day]})

(def ^:private aliases-by-key
  {:day ["day"]
   :week ["week"]
   :month ["month"]
   :three-month ["3m" "3-m" "3month" "3-month" "threemonth" "three-month" "three-months" "quarter"]
   :six-month ["6m" "6-m" "6month" "6-month" "sixmonth" "six-month" "six-months" "halfyear" "half-year"]
   :one-year ["1y" "1-y" "1year" "1-year" "oneyear" "one-year" "one-years" "year"]
   :two-year ["2y" "2-y" "2year" "2-year" "twoyear" "two-year" "two-years"]
   :all-time ["alltime" "all-time"]})

(def ^:private series-value-gen
  (gen/fmap #(/ % 100) (gen/choose -400 400)))

(def ^:private series-gen
  (gen/one-of [(gen/return [])
               (gen/vector series-value-gen 1 6)]))

(def ^:private snapshot-by-key-gen
  (gen/fmap (fn [entries]
              (into {} (remove (comp nil? val)) entries))
            (gen/hash-map :day (gen/one-of [(gen/return nil) series-gen])
                          :week (gen/one-of [(gen/return nil) series-gen])
                          :month (gen/one-of [(gen/return nil) series-gen])
                          :all-time (gen/one-of [(gen/return nil) series-gen]))))

(defn- scale-percent
  [n]
  (if (<= (Math/abs n) 1) (* 100 n) n))

(defn- reference-series
  [snapshot-by-key snapshot-range]
  (or (some (fn [k]
              (let [values (get snapshot-by-key k)]
                (when (seq values)
                  (mapv scale-percent values))))
            (get preference-by-range snapshot-range))
      []))

(deftest snapshot-series-takes-first-non-empty-fallback-series-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [snapshot-by-key snapshot-by-key-gen
                               snapshot-range (gen/elements all-ranges)]
                  (= (reference-series snapshot-by-key snapshot-range)
                     (rows/snapshot-series-for-range {:snapshot-by-key snapshot-by-key}
                                                     snapshot-range))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest parsed-vault-row-sparkline-falls-back-to-first-non-empty-series-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [snapshot-by-key snapshot-by-key-gen
                               snapshot-range (gen/elements all-ranges)]
                  (let [parsed (rows/parse-vault-row {:vault-address "0x00000000000000000000000000000000000000aa"
                                                      :name "Vault"
                                                      :snapshot-by-key snapshot-by-key}
                                                     nil
                                                     {}
                                                     snapshot-range
                                                     0)]
                    (= (reference-series snapshot-by-key snapshot-range)
                       (:snapshot-series parsed)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest extended-ranges-never-empty-when-any-fallback-series-has-data-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [snapshot-by-key snapshot-by-key-gen
                               snapshot-range (gen/elements all-ranges)]
                  (let [has-data? (some seq (vals snapshot-by-key))
                        series (rows/snapshot-series-for-range {:snapshot-by-key snapshot-by-key}
                                                               snapshot-range)]
                    (if has-data?
                      (seq series)
                      (empty? series)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest snapshot-key-aliases-normalize-across-case-and-separators-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[snapshot-key alias] (gen/let [k (gen/elements (keys aliases-by-key))
                                                              a (gen/elements (get aliases-by-key k))]
                                                      [k a])
                               separator (gen/elements ["-" "_" " " "--" "."])
                               prefix (gen/elements ["" "_" "(" "-" "." "__" "[ "])
                               suffix (gen/elements ["" "_" ")" "-" "." "!" " ]"])
                               style (gen/elements [str/lower-case str/upper-case])]
                  (= snapshot-key
                     (snapshots/normalize-snapshot-key
                      (str prefix (style (str/replace alias "-" separator)) suffix)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- camel-case-alias
  [alias capitalize-first?]
  (let [[first-word & more-words] (str/split alias #"-")]
    (apply str
           (if capitalize-first? (str/capitalize first-word) first-word)
           (map str/capitalize more-words))))

(deftest snapshot-key-camel-case-aliases-normalize-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[snapshot-key alias] (gen/let [k (gen/elements (keys aliases-by-key))
                                                              a (gen/elements (get aliases-by-key k))]
                                                      [k a])
                               capitalize-first? gen/boolean
                               prefix (gen/elements ["" "_" "(" "-" "." "__" "[ "])
                               suffix (gen/elements ["" "_" ")" "-" "." "!" " ]"])]
                  (= snapshot-key
                     (snapshots/normalize-snapshot-key
                      (str prefix (camel-case-alias alias capitalize-first?) suffix)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
