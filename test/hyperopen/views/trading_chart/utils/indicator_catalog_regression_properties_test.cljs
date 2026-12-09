(ns hyperopen.views.trading-chart.utils.indicator-catalog-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.domain.trading.indicators.schema :as indicator-schema]
            [hyperopen.views.trading-chart.utils.indicator-catalog :as catalog]))

(def ^:private id-gen
  (gen/elements [:a :b :c :d :e :f :g :h]))

(def ^:private name-gen
  (gen/one-of [(gen/return nil)
               (gen/return "")
               (gen/fmap #(apply str %)
                         (gen/vector (gen/elements (seq "aAbBcCzZ")) 1 4))]))

(def ^:private definition-gen
  (gen/let [id id-gen
            nm name-gen
            tag gen/small-integer]
    {:id id :name nm :tag tag}))

(def ^:private definitions-gen
  (gen/vector definition-gen 0 14))

(defn- catalog-for
  [definitions]
  (with-redefs [indicator-schema/indicator-definitions (fn [] definitions)]
    (catalog/get-available-indicators)))

(defn- sort-key
  [{:keys [id name]}]
  [(str/lower-case (or name "")) (cljs.core/name id)])

(defn- first-occurrences
  [definitions]
  (vals (reduce (fn [acc d] (if (contains? acc (:id d)) acc (assoc acc (:id d) d)))
                {}
                definitions)))

(defn- non-decreasing?
  [items]
  (every? (fn [[a b]] (not (pos? (compare (sort-key a) (sort-key b)))))
          (partition 2 1 items)))

(deftest catalog-is-sorted-case-insensitively-by-name-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [definitions definitions-gen]
                  (non-decreasing? (catalog-for definitions))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest catalog-keeps-first-occurrence-of-each-id-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [definitions definitions-gen]
                  (let [out (catalog-for definitions)]
                    (and (= (count out) (count (distinct (map :id out))))
                         (= (set out) (set (first-occurrences definitions)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest catalog-orders-mixed-case-names-alphabetically-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [names (gen/vector-distinct
                                      (gen/fmap #(apply str %)
                                                (gen/vector (gen/elements (seq "aAbBzZ")) 1 5))
                                      {:min-elements 1 :max-elements 6
                                       :key-fn str/lower-case})]
                  (let [definitions (map-indexed (fn [i n] {:id (keyword (str "i" i)) :name n})
                                                 names)
                        out (catalog-for definitions)]
                    (= (map :name out) (sort-by str/lower-case names)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest real-registry-catalog-is-sorted-and-unique-property-test
  (let [out (catalog/get-available-indicators)]
    (is (non-decreasing? out))
    (is (= (count out) (count (distinct (map :id out)))))))
