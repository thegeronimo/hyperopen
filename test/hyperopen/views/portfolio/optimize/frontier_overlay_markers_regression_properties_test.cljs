(ns hyperopen.views.portfolio.optimize.frontier-overlay-markers-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.portfolio.optimize.frontier-chart-model :as chart-model]
            [hyperopen.views.portfolio.optimize.frontier-overlay-markers :as markers]
            [hyperopen.views.portfolio.optimize.frontier-regression-support :as support]))

(def ^:private focus-ring-class "portfolio-frontier-focus-ring")

(defn- vault-overlay?
  [point]
  (or (= :vault (:market-type point))
      (str/starts-with? (str (:instrument-id point)) "vault:")))

(defn- class-names
  [node]
  (let [classes (:class (support/node-attrs node))]
    (cond
      (string? classes) (str/split classes #"\s+")
      (sequential? classes) (vec classes)
      :else [])))

(defn- has-class?
  [node class-name]
  (boolean (some #{class-name} (class-names node))))

(defn- render-marker
  [point mode]
  (markers/marker
   {:bounds chart-model/chart-bounds
    :overlay-mode mode
    :point-position chart-model/point-position
    :x-domain [0 2]
    :y-domain [-2 2]
    :point point
    :render-callout? false}))

(def ^:private overlay-case-gen
  (gen/tuple (gen/such-that seq support/overlay-points-gen)
             (gen/elements [:standalone :contribution])))

(deftest vault-markers-never-render-the-shared-focus-ring-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[points mode] overlay-case-gen]
                  (every?
                   (fn [point]
                     (let [nodes (support/hiccup-nodes (render-marker point mode))
                           rings (filter #(has-class? % focus-ring-class) nodes)]
                       (if (vault-overlay? point)
                         (empty? rings)
                         (= 1 (count rings)))))
                   points)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-markers-never-request-a-remote-image-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[points mode] overlay-case-gen]
                  (every?
                   (fn [point]
                     (or (not (vault-overlay? point))
                         (empty? (filter #(= :image (first %))
                                         (support/hiccup-nodes (render-marker point mode))))))
                   points)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
