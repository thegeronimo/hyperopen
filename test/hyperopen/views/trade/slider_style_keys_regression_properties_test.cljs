(ns hyperopen.views.trade.slider-style-keys-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.history.position-margin :as position-margin]
            [hyperopen.account.history.position-reduce :as position-reduce]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.position-margin-modal :as position-margin-modal]
            [hyperopen.views.account-info.position-reduce-popover :as position-reduce-popover]
            [hyperopen.views.account-info.position-tpsl-modal.fields :as tpsl-fields]
            [hyperopen.views.account-info.test-support.fixtures :as fixtures]
            [hyperopen.views.trade.order-form-controls :as controls]
            [hyperopen.views.trade.order-form-handlers :as handlers]))

(def ^:private size-handlers
  (:size (handlers/build-handlers)))

(def ^:private slider-color-gen
  (gen/one-of [(gen/return nil)
               (gen/elements ["#22c55e" "#f59e0b" "#ef4444" "rgb(250, 204, 21)"])]))

(defn- hiccup-nodes
  [tree]
  (->> (tree-seq #(or (vector? %) (seq? %)) seq tree)
       (filter vector?)))

(defn- style-maps
  [tree]
  (->> (hiccup-nodes tree)
       (keep (comp :style hiccup/node-attrs))
       (filter map?)))

(defn- order-size-range-inputs
  [tree]
  (filter (fn [node]
            (let [attrs (hiccup/node-attrs node)]
              (and (= :input (first node))
                   (= "range" (:type attrs))
                   (some #{"order-size-slider"} (:class attrs)))))
          (hiccup-nodes tree)))

(defn- slider-progress-is-keyword-keyed?
  [tree pct]
  (let [sliders (order-size-range-inputs tree)
        slider-style (:style (hiccup/node-attrs (first sliders)))]
    (and (= 1 (count sliders))
         (every? #(every? keyword? (keys %)) (style-maps tree))
         (= (str pct "%") (get slider-style :--order-size-slider-progress)))))

(defn- order-form-size-row
  [pct slider-color]
  (controls/size-row {:size-display "1"
                      :size-input-mode :base
                      :quote-symbol "USDC"
                      :base-symbol "BTC"
                      :size-unit-dropdown-open? false
                      :display-size-percent (str pct)
                      :size-percent pct
                      :notch-overlap-threshold 4
                      :degen-risk (when slider-color {:slider-color slider-color})}
                     size-handlers))

(deftest order-form-size-slider-style-uses-keyword-progress-key-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [pct (gen/choose 0 100)
                               slider-color slider-color-gen]
                  (let [tree (order-form-size-row pct slider-color)
                        slider-style (:style (hiccup/node-attrs (first (order-size-range-inputs tree))))]
                    (and (slider-progress-is-keyword-keyed? tree pct)
                         (= slider-color (get slider-style :--order-size-slider-active))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private sample-position
  (fixtures/sample-position-row "xyz:NVDA" 10 "0.500"))

(deftest position-margin-modal-slider-style-uses-keyword-progress-key-property-test
  (let [modal (position-margin/from-position-row {} sample-position)
        result (tc/quick-check
                100
                (prop/for-all [pct (gen/choose 0 100)]
                  (slider-progress-is-keyword-keyed?
                   (position-margin-modal/position-margin-modal-view
                    (assoc modal :amount-percent-input (str pct)))
                   pct)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest position-reduce-popover-slider-style-uses-keyword-progress-key-property-test
  (let [popover (position-reduce/from-position-row sample-position)
        result (tc/quick-check
                100
                (prop/for-all [pct (gen/choose 0 100)]
                  (slider-progress-is-keyword-keyed?
                   (position-reduce-popover/position-reduce-popover-view
                    (assoc popover :size-percent-input (str pct)))
                   pct)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest position-tpsl-amount-slider-style-uses-keyword-progress-key-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [pct (gen/choose 0 100)
                               limit-price? gen/boolean]
                  (slider-progress-is-keyword-keyed?
                   (tpsl-fields/configure-amount-controls
                    {:size-input "0.25"
                     :size-percent-input (str pct)
                     :limit-price? limit-price?}
                    "xyz:NVDA"
                    pct)
                   pct)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
