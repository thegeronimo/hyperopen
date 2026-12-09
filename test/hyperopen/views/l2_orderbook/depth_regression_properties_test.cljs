(ns hyperopen.views.l2-orderbook.depth-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.l2-orderbook.depth :as depth]))

(def ^:private side-coloured-token-pattern
  #"sell|buy|bid-px|ask-px|red|green")

(def ^:private decimal-gen
  (gen/let [whole (gen/choose 1 99999)
            fraction (gen/choose 0 99)]
    (str whole "." (if (< fraction 10) (str "0" fraction) fraction))))

(def ^:private size-unit-gen
  (gen/elements [:base :quote]))

(defn- row-gen
  [side]
  (gen/let [px decimal-gen
            sz decimal-gen
            cum-size (gen/choose 1 100000)
            cum-value (gen/choose 1 1000000)]
    {:side side :px px :sz sz :cum-size cum-size :cum-value cum-value}))

(defn- cell-span
  [rendered role]
  (-> rendered
      (hiccup/find-by-data-role role)
      (hiccup/node-children)
      first))

(defn- span-classes
  [span]
  (vec (hiccup/class-values (get-in span [1 :class]))))

(defn- coloured-classes
  [classes]
  (filter #(re-find side-coloured-token-pattern %) classes))

(deftest only-the-price-cell-carries-the-side-colour-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [side (gen/elements [:ask :bid])
                               row-seed (row-gen :ask)
                               size-unit size-unit-gen]
                  (let [rendered (depth/order-row (assoc row-seed :side side) size-unit)
                        price (span-classes (cell-span rendered "orderbook-level-price-cell"))
                        size (span-classes (cell-span rendered "orderbook-level-size-cell"))
                        total (span-classes (cell-span rendered "orderbook-level-total-cell"))]
                    (and (seq (coloured-classes price))
                         (empty? (coloured-classes size))
                         (empty? (coloured-classes total))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest ask-and-bid-price-colours-differ-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [row-seed (row-gen :ask)
                               size-unit size-unit-gen]
                  (let [price-classes (fn [side]
                                        (span-classes
                                         (cell-span (depth/order-row (assoc row-seed :side side) size-unit)
                                                    "orderbook-level-price-cell")))]
                    (not= (price-classes :ask) (price-classes :bid)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest size-and-total-cells-are-identical-for-ask-and-bid-rows-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [row-seed (row-gen :ask)
                               size-unit size-unit-gen]
                  (let [cells (fn [side]
                                (let [rendered (depth/order-row (assoc row-seed :side side) size-unit)]
                                  [(cell-span rendered "orderbook-level-size-cell")
                                   (cell-span rendered "orderbook-level-total-cell")]))]
                    (= (cells :ask) (cells :bid)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
