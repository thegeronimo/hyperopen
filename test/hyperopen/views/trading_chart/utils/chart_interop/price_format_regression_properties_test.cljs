(ns hyperopen.views.trading-chart.utils.chart-interop.price-format-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.views.trading-chart.utils.chart-interop.price-format :as price-format]))

(def ^:private drift-factor (+ 1 (* 3 2.220446049250313e-16)))

(defn- call-with-drifting-pow
  [f]
  (let [original (.-pow js/Math)]
    (set! (.-pow js/Math) (fn [base exponent] (* drift-factor (.call original js/Math base exponent))))
    (try
      (f)
      (finally
        (set! (.-pow js/Math) original)))))

(defn- literal-min-move
  [decimals]
  (js/parseFloat (str "1e-" decimals)))

(defn- clamp-decimals
  [n]
  (-> n js/Math.floor (max 0) (min 12)))

(def ^:private decimals-input-gen
  (gen/one-of
   [(gen/choose -3 20)
    (gen/fmap (fn [[whole frac]] (+ whole (/ frac 10)))
              (gen/tuple (gen/choose 0 14) (gen/choose 0 9)))]))

(defn- min-move-of
  [price-decimals]
  (.-minMove ^js (price-format/infer-series-price-format [] (constantly []) {:price-decimals price-decimals})))

(deftest min-move-equals-the-literal-power-of-ten-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [input decimals-input-gen]
                  (= (literal-min-move (clamp-decimals input))
                     (min-move-of input))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest min-move-is-immune-to-math-pow-drift-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [input decimals-input-gen]
                  (let [observed (call-with-drifting-pow #(min-move-of input))]
                    (= (literal-min-move (clamp-decimals input)) observed))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest numeric-string-decimals-match-numeric-decimals-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [decimals (gen/choose 0 12)]
                  (call-with-drifting-pow
                   #(= (min-move-of decimals)
                       (min-move-of (str decimals))
                       (literal-min-move decimals)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest inferred-min-move-is-an-exact-power-of-ten-property-test
  (let [prices-gen (gen/vector (gen/fmap #(/ (inc %) 1000) (gen/choose 0 100000000)) 1 8)
        result (tc/quick-check
                100
                (prop/for-all [prices prices-gen]
                  (call-with-drifting-pow
                   (fn []
                     (let [min-move (.-minMove ^js (price-format/infer-series-price-format prices identity))]
                       (boolean (some #(= min-move (literal-min-move %)) (range 0 13))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
