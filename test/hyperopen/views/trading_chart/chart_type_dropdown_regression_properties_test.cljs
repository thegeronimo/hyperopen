(ns hyperopen.views.trading-chart.chart-type-dropdown-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.views.trading-chart.chart-type-dropdown :as chart-type-dropdown]))

(def ^:private selected-type-gen
  (gen/one-of
   [(gen/elements (mapv :key chart-type-dropdown/supported-chart-types))
    (gen/elements [:histogram :unknown-type nil])
    gen/keyword
    gen/string-alphanumeric]))

(def ^:private visible-gen
  (gen/elements [true false nil]))

(defn- class-values-in
  [node]
  (cond
    (vector? node)
    (let [attrs (when (map? (second node)) (second node))
          children (if attrs (drop 2 node) (drop 1 node))]
      (concat (when (contains? attrs :class) [(:class attrs)])
              (mapcat class-values-in children)))

    (seq? node)
    (mapcat class-values-in node)

    :else []))

(defn- space-separated-string-class?
  [value]
  (and (string? value) (str/includes? value " ")))

(defn- token-with-space?
  [value]
  (and (sequential? value)
       (some #(and (string? %) (re-find #"\s" %)) value)))

(defn- menu-class-set
  [view]
  (set (get-in view [2 1 :class])))

(deftest dropdown-class-attrs-are-never-space-separated-strings-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [selected selected-type-gen
                               visible visible-gen]
                  (let [view (chart-type-dropdown/chart-type-dropdown
                              {:selected-chart-type selected
                               :chart-type-dropdown-visible visible})
                        classes (class-values-in view)]
                    (and (seq classes)
                         (not-any? space-separated-string-class? classes)
                         (not-any? token-with-space? classes)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest dropdown-menu-visibility-classes-follow-open-state-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [selected selected-type-gen
                               visible visible-gen]
                  (let [classes (menu-class-set
                                 (chart-type-dropdown/chart-type-dropdown
                                  {:selected-chart-type selected
                                   :chart-type-dropdown-visible visible}))]
                    (if visible
                      (and (contains? classes "opacity-100")
                           (contains? classes "scale-y-100")
                           (contains? classes "translate-y-0")
                           (not (contains? classes "opacity-0"))
                           (not (contains? classes "pointer-events-none")))
                      (and (contains? classes "opacity-0")
                           (contains? classes "scale-y-95")
                           (contains? classes "-translate-y-2")
                           (contains? classes "pointer-events-none")
                           (not (contains? classes "opacity-100")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
