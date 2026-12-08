(ns hyperopen.views.trade-confirmation-toasts-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.notifications-view :as notifications-view]))

(def ^:private symbols
  ["UPUMP" "SOL" "MOON" "HYPE" "BTC" "ETH"])

(def ^:private qty-gen
  (gen/one-of [(gen/double* {:min 0.001 :max 10 :NaN? false :infinite? false})
               (gen/double* {:min 0.001 :max 10000000 :NaN? false :infinite? false})
               (gen/elements [1000000 100 10 0.5 1])]))

(def ^:private price-gen
  (gen/one-of [(gen/double* {:min 0.0001 :max 100000 :NaN? false :infinite? false})
               (gen/double* {:min 0.0001 :max 50 :NaN? false :infinite? false})
               (gen/elements [0.0005 25.125 1.2342 1])]))

(def ^:private fill-spec-gen
  (gen/tuple (gen/elements [:buy :sell]) qty-gen price-gen))

(def ^:private fill-specs-gen
  (gen/vector fill-spec-gen 1 6))

(defn- spec->fill
  [index [side qty price]]
  {:id (str "fill-" index)
   :side side
   :symbol (nth symbols index)
   :qty qty
   :price price
   :orderType "limit"
   :ts (+ 1800000000000 (* index 3300))})

(defn- signed-flow
  [specs]
  (reduce (fn [sum [side qty price]]
            (+ sum (* (if (= :buy side) 1 -1) qty price)))
          0
          specs))

(defn- blotter-node
  [specs]
  (let [fills (vec (map-indexed spec->fill specs))
        view-node (notifications-view/notifications-view
                   {:ui {:toasts [{:id "blotter"
                                   :kind :success
                                   :toast-surface :trade-confirmation
                                   :variant :stack
                                   :expanded? true
                                   :fills fills}]}})]
    (hiccup/find-by-data-role view-node "BlotterCard")))

(defn- net-flow-text
  [specs]
  (let [text (str/join " " (hiccup/collect-strings (blotter-node specs)))]
    (second (re-find #"Net Flow\s+(\S+)\s+Notional" text))))

(defn- net-flow-label-node?
  [node]
  (and (vector? node)
       (contains? (hiccup/node-class-set node) "k")
       (= ["Net Flow"] (hiccup/collect-strings node))))

(defn- net-flow-value-classes
  [specs]
  (let [cell (hiccup/find-first-node (blotter-node specs)
                                     (fn [node]
                                       (some net-flow-label-node?
                                             (hiccup/node-children node))))
        value-node (second (drop-while (complement net-flow-label-node?)
                                       (hiccup/node-children cell)))]
    (hiccup/node-class-set value-node)))

(defn- parse-net-flow
  [text]
  (when-let [[_ sign body k] (re-find #"^([+-])\$([\d,.]+)(k?)$" (or text ""))]
    (let [magnitude (* (js/parseFloat (str/replace body "," ""))
                       (if (= "k" k) 1000 1))]
      {:sign sign
       :signed (if (= "-" sign) (- magnitude) magnitude)
       :compact? (= "k" k)})))

(deftest net-flow-is-signed-usd-notional-sum-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [specs fill-specs-gen]
                  (let [parsed (parse-net-flow (net-flow-text specs))
                        expected (signed-flow specs)
                        tolerance (+ (if (:compact? parsed) 50.01 0.0051)
                                     (* 1e-9 (js/Math.abs expected)))]
                    (and (some? parsed)
                         (<= (js/Math.abs (- (:signed parsed) expected)) tolerance)
                         (or (< (js/Math.abs expected) 0.01)
                             (= (if (neg? expected) "-" "+") (:sign parsed)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest net-flow-is-invariant-to-asset-scale-at-constant-notional-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [specs fill-specs-gen
                               index-seed (gen/choose 0 5)
                               scale (gen/elements [2 4 0.5 0.25 1024])]
                  (let [index (mod index-seed (count specs))
                        rescaled (update specs index
                                         (fn [[side qty price]]
                                           [side (* qty scale) (/ price scale)]))]
                    (= (net-flow-text specs) (net-flow-text rescaled)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private quantity-and-notional-disagree-gen
  (gen/let [small-qty (gen/choose 1 10)
            qty-ratio (gen/choose 2 100)
            low-price-cents (gen/choose 1 100)
            price-ratio (gen/choose 2 10)
            buy-is-small? gen/boolean]
    (let [large-qty (* small-qty qty-ratio)
          low-price (/ low-price-cents 100)
          high-price (* low-price qty-ratio price-ratio)
          small-side (if buy-is-small? :buy :sell)
          large-side (if buy-is-small? :sell :buy)]
      [[small-side small-qty high-price]
       [large-side large-qty low-price]])))

(deftest net-flow-tone-follows-the-sign-of-signed-usd-notional-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [specs (gen/one-of [fill-specs-gen
                                                  quantity-and-notional-disagree-gen])]
                  (let [classes (net-flow-value-classes specs)
                        negative? (neg? (signed-flow specs))]
                    (and (= negative? (contains? classes "neg"))
                         (= (not negative?) (contains? classes "pos"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
