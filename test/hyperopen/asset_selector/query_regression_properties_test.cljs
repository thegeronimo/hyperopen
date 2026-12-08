(ns hyperopen.asset-selector.query-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.asset-selector.query :as query]))

(def sort-field-by-key
  {:volume :volume24h
   :price :mark
   :change :change24hPct
   :openInterest :openInterest
   :funding :fundingRate})

(def number-mode-value-gen
  (gen/one-of [(gen/double* {:infinite? false :NaN? false})
               gen/large-integer
               (gen/return nil)
               (gen/return js/NaN)]))

(def string-mode-value-gen
  (gen/one-of [(gen/fmap str (gen/double* {:infinite? false :NaN? false}))
               (gen/fmap str (gen/choose -1000 100000))
               (gen/return nil)
               (gen/return "NaN")
               (gen/return "abc")]))

(defn- reference-number
  [value]
  (let [n (if (number? value) value (js/parseFloat value))]
    (if (js/isNaN n) 0 n)))

(defn- reference-sort-value
  [sort-key asset]
  (let [v (reference-number (get asset (sort-field-by-key sort-key)))]
    (if (= :price sort-key) (max v 0) v)))

(def sort-case-gen
  (gen/let [sort-key (gen/elements (keys sort-field-by-key))
            direction (gen/elements [:asc :desc])
            mode (gen/elements [:number :string])
            values (gen/vector (if (= mode :number) number-mode-value-gen string-mode-value-gen) 0 12)]
    {:sort-key sort-key
     :direction direction
     :assets (vec (map-indexed (fn [i v]
                                 {:key (str "perp:A" i)
                                  :coin (str "A" i)
                                  :symbol (str "A" i)
                                  :market-type :perp
                                  (sort-field-by-key sort-key) v})
                               values))}))

(defn- monotone?
  [direction xs]
  (every? (fn [[a b]] (if (= :asc direction) (<= a b) (>= a b)))
          (partition 2 1 xs)))

(deftest numeric-sort-is-permutation-ordered-by-coerced-value-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [sort-key direction assets]} sort-case-gen]
                  (let [sorted (query/filter-and-sort-assets assets "" sort-key direction #{} false false :all)
                        values (map #(reference-sort-value sort-key %) sorted)]
                    (and (= (sort (map :key assets)) (sort (map :key sorted)))
                         (monotone? direction values)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest numeric-string-sort-orders-by-magnitude-not-text-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [sort-key (gen/elements (keys sort-field-by-key))
                               direction (gen/elements [:asc :desc])
                               a (gen/choose 0 99999)
                               b (gen/choose 0 99999)]
                  (let [field (sort-field-by-key sort-key)
                        assets [{:key "perp:A" :coin "A" :market-type :perp field (str a)}
                                {:key "perp:B" :coin "B" :market-type :perp field (str b)}]
                        sorted (query/filter-and-sort-assets assets "" sort-key direction #{} false false :all)
                        values (map #(js/parseFloat (get % field)) sorted)]
                    (monotone? direction values))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def hip3-asset-gen
  (gen/let [market-type (gen/elements [:perp :spot])
            hip3? gen/boolean
            eligible (gen/elements [:absent true false])
            category (gen/elements [nil :crypto :tradfi])]
    (cond-> {:market-type market-type
             :hip3? hip3?}
      (not= :absent eligible) (assoc :hip3-eligible? eligible)
      category (assoc :category category))))

(def hip3-assets-gen
  (gen/fmap (fn [xs]
              (vec (map-indexed (fn [i x]
                                  (assoc x :key (str "k" i) :coin (str "C" i) :symbol (str "C" i)))
                                xs)))
            (gen/vector hip3-asset-gen 0 15)))

(defn- keys-for
  [assets tab strict?]
  (set (map :key (query/filter-and-sort-assets assets "" :name :asc #{} false strict? tab))))

(defn- perp? [a] (= :perp (:market-type a)))

(defn- strict-hidden?
  [a]
  (and (:hip3? a) (contains? a :hip3-eligible?) (false? (:hip3-eligible? a))))

(defn- keys-where
  [assets pred]
  (set (map :key (filter pred assets))))

(deftest non-strict-hip3-and-perps-tabs-ignore-eligibility-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [assets hip3-assets-gen]
                  (and (= (keys-where assets #(and (perp? %) (:hip3? %)))
                          (keys-for assets :hip3 false))
                       (= (keys-where assets perp?)
                          (keys-for assets :perps false)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest strict-hip3-and-perps-tabs-hide-ineligible-hip3-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [assets hip3-assets-gen]
                  (and (= (keys-where assets #(and (perp? %) (:hip3? %) (not (strict-hidden? %))))
                          (keys-for assets :hip3 true))
                       (= (keys-where assets #(and (perp? %) (not (strict-hidden? %))))
                          (keys-for assets :perps true))
                       (every? (keys-for assets :perps false) (keys-for assets :perps true))
                       (every? (keys-for assets :hip3 false) (keys-for assets :hip3 true)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
