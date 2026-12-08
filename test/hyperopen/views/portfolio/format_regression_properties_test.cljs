(ns hyperopen.views.portfolio.format-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.chart-view :as chart-view]
            [hyperopen.views.portfolio.format :as portfolio-format]))

(def ^:private min-gutter-px 56)

(def ^:private char-width-px 7.5)

(def ^:private padding-px 30)

(def ^:private axis-kind-gen
  (gen/elements [:value :percent]))

(def ^:private magnitude-gen
  (gen/one-of [(gen/double* {:infinite? false :NaN? false :min -1e12 :max 1e12})
               (gen/double* {:infinite? false :NaN? false :min -100 :max 100})
               (gen/elements [1234567890 -1500000 0 nil 999999999999])]))

(def ^:private tick-gen
  (gen/let [value magnitude-gen
            y-ratio (gen/double* {:infinite? false :NaN? false :min 0 :max 1})]
    {:value value :y-ratio y-ratio}))

(def ^:private ticks-gen
  (gen/vector tick-gen 0 8))

(defn- label-length
  [axis-kind tick]
  (count (portfolio-format/format-axis-label axis-kind (:value tick))))

(defn- reference-gutter
  [axis-kind ticks]
  (let [widest-chars (reduce max 0 (map #(label-length axis-kind %) ticks))]
    (max min-gutter-px (Math/ceil (+ padding-px (* char-width-px widest-chars))))))

(deftest gutter-width-is-an-integer-no-narrower-than-the-minimum-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [axis-kind axis-kind-gen
                               ticks ticks-gen]
                  (let [width (portfolio-format/y-axis-gutter-width axis-kind ticks)]
                    (and (integer? width)
                         (>= width min-gutter-px)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest gutter-width-fits-the-widest-rendered-label-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [axis-kind axis-kind-gen
                               ticks ticks-gen]
                  (let [width (portfolio-format/y-axis-gutter-width axis-kind ticks)]
                    (every? (fn [tick]
                              (>= width (+ padding-px (* char-width-px (label-length axis-kind tick)))))
                            ticks))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest gutter-width-matches-widest-label-reference-model-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [axis-kind axis-kind-gen
                               ticks ticks-gen]
                  (= (reference-gutter axis-kind ticks)
                     (portfolio-format/y-axis-gutter-width axis-kind ticks))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest gutter-width-never-shrinks-when-a-tick-is-added-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [axis-kind axis-kind-gen
                               ticks ticks-gen
                               extra tick-gen]
                  (<= (portfolio-format/y-axis-gutter-width axis-kind ticks)
                      (portfolio-format/y-axis-gutter-width axis-kind (conj ticks extra)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest gutter-width-ignores-tick-order-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [axis-kind axis-kind-gen
                               ticks ticks-gen]
                  (= (portfolio-format/y-axis-gutter-width axis-kind ticks)
                     (portfolio-format/y-axis-gutter-width axis-kind (reverse ticks))
                     (portfolio-format/y-axis-gutter-width axis-kind (sort-by :y-ratio ticks)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest large-magnitude-labels-widen-the-gutter-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [magnitude (gen/choose 1000000000 999999999999)
                               sign (gen/elements [-1 1])]
                  (let [ticks [{:value 0 :y-ratio 0}
                               {:value (* sign magnitude) :y-ratio 1}]
                        width (portfolio-format/y-axis-gutter-width :value ticks)]
                    (> width (portfolio-format/y-axis-gutter-width :value [{:value 0 :y-ratio 0}])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private large-magnitude-tick-gen
  (gen/let [magnitude (gen/one-of [(gen/choose 1000000 999999999999)
                                   (gen/double* {:infinite? false :NaN? false :min 1e6 :max 1e12})])
            sign (gen/elements [-1 1])
            y-ratio (gen/double* {:infinite? false :NaN? false :min 0 :max 1})]
    {:value (* sign magnitude) :y-ratio y-ratio}))

(def ^:private chart-ticks-gen
  (gen/let [large (gen/vector large-magnitude-tick-gen 1 4)
            other ticks-gen
            ordered (gen/shuffle (into large other))]
    (vec ordered)))

(defn- render-chart-card
  [axis-kind ticks]
  (chart-view/chart-card
   {:chart {:selected-tab :pnl
            :axis-kind axis-kind
            :tabs [{:value :account-value :label "Account Value"}
                   {:value :pnl :label "PNL"}]
            :points []
            :series []
            :y-ticks ticks
            :hover {:active? false}}
    :selectors {:summary-time-range {:value :month}}}))

(defn- rendered-y-axis
  [view]
  (let [axis (hiccup/find-by-data-role view "portfolio-chart-y-axis")
        width-style (get-in axis [1 :style :width])]
    {:width (some->> width-style (re-find #"^([0-9.]+)px$") second js/parseFloat)
     :labels (mapv hiccup/node-text
                   (hiccup/find-all-nodes axis #(= :span (first %))))}))

(deftest chart-card-y-axis-renders-each-tick-label-and-fits-the-widest-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [axis-kind axis-kind-gen
                               ticks chart-ticks-gen]
                  (let [{:keys [width labels]} (rendered-y-axis (render-chart-card axis-kind ticks))
                        expected-labels (mapv #(portfolio-format/format-axis-label axis-kind (:value %)) ticks)
                        widest-chars (reduce max 0 (map count labels))]
                    (and (= expected-labels labels)
                         (number? width)
                         (>= width min-gutter-px)
                         (>= width (+ padding-px (* char-width-px widest-chars)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
