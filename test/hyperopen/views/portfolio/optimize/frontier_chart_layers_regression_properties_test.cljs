(ns hyperopen.views.portfolio.optimize.frontier-chart-layers-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.portfolio.optimize.frontier-chart-layers :as layers]
            [hyperopen.views.portfolio.optimize.frontier-regression-support :as support]))

(def ^:private callout-prefix "portfolio-optimizer-frontier-callout-")

(def ^:private callout-layer-role "portfolio-optimizer-frontier-callout-layer")

(def ^:private marker-prefixes
  ["portfolio-optimizer-frontier-overlay-"
   "portfolio-optimizer-frontier-target-"
   "portfolio-optimizer-frontier-current-"
   "portfolio-optimizer-frontier-point-"])

(defn- role-of
  [node]
  (:data-role (support/node-attrs node)))

(defn- starts-with-any?
  [prefixes role]
  (and (string? role)
       (some #(str/starts-with? role %) prefixes)))

(defn- render
  [result mode]
  (layers/chart-svg support/draft result (support/chart-model-for result mode)))

(defn- callout-node?
  [node]
  (let [role (role-of node)]
    (and (string? role)
         (str/starts-with? role callout-prefix)
         (not= role callout-layer-role))))

(defn- document-order-indexes
  [tree pred]
  (vec (keep-indexed (fn [idx node] (when (pred node) idx))
                     (support/hiccup-nodes tree))))

(defn- layer-node
  [tree]
  (first (filter #(= callout-layer-role (role-of %))
                 (support/hiccup-nodes tree))))

(deftest callouts-are-painted-after-every-marker-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [chart-result support/chart-result-gen
                               mode support/overlay-mode-gen]
                  (let [tree (render chart-result mode)
                        marker-idxs (document-order-indexes
                                     tree
                                     #(starts-with-any? marker-prefixes (role-of %)))
                        callout-idxs (document-order-indexes tree callout-node?)]
                    (and (seq callout-idxs)
                         (< (apply max marker-idxs) (apply min callout-idxs))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest every-callout-lives-inside-the-callout-layer-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [chart-result support/chart-result-gen
                               mode support/overlay-mode-gen]
                  (let [tree (render chart-result mode)
                        layer (layer-node tree)
                        in-layer (count (filter callout-node?
                                                (rest (support/hiccup-nodes layer))))
                        total (count (filter callout-node? (support/hiccup-nodes tree)))]
                    (and (some? layer)
                         (pos? total)
                         (= total in-layer)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest overlay-and-target-callouts-are-never-nested-in-marker-groups-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [chart-result support/chart-result-gen
                               mode (gen/elements [:standalone :contribution])]
                  (let [tree (render chart-result mode)
                        marker-groups (filter
                                       #(starts-with-any?
                                         ["portfolio-optimizer-frontier-overlay-standalone-"
                                          "portfolio-optimizer-frontier-overlay-contribution-"
                                          "portfolio-optimizer-frontier-target-marker"
                                          "portfolio-optimizer-frontier-current-marker"]
                                         (role-of %))
                                       (support/hiccup-nodes tree))]
                    (every? #(empty? (filter callout-node? (rest (support/hiccup-nodes %))))
                            marker-groups))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private overlay-marker-role-re
  #"^portfolio-optimizer-frontier-overlay-(standalone|contribution)-(.+)$")

(defn- trigger-link
  [node]
  (let [attrs (support/node-attrs node)
        role (role-of node)
        trigger-id (:data-frontier-callout-trigger attrs)
        [_ overlay-kind overlay-id] (when (string? role)
                                      (re-matches overlay-marker-role-re role))]
    (cond
      (= role "portfolio-optimizer-frontier-target-marker")
      {:trigger (str "[data-role=\"" role "\"]")
       :callout "[data-role=\"portfolio-optimizer-frontier-callout-target\"]"
       :key [:role "portfolio-optimizer-frontier-callout-target"]}

      (= role "portfolio-optimizer-frontier-current-marker")
      {:trigger (str "[data-role=\"" role "\"]")
       :callout "[data-role=\"portfolio-optimizer-frontier-callout-current\"]"
       :key [:role "portfolio-optimizer-frontier-callout-current"]}

      (and overlay-id (not (str/ends-with? overlay-id "-hitbox")))
      (let [callout-role (str callout-prefix overlay-kind "-" overlay-id)]
        {:trigger (str "[data-role=\"" role "\"]")
         :callout (str "[data-role=\"" callout-role "\"]")
         :key [:role callout-role]})

      trigger-id
      {:trigger (str "[data-frontier-callout-trigger=\"" trigger-id "\"]")
       :callout (str "[data-frontier-callout-id=\"" trigger-id "\"]")
       :key [:id trigger-id]}

      :else nil)))

(defn- callout-key-frequencies
  [nodes]
  (frequencies
   (mapcat (fn [node]
             (let [attrs (support/node-attrs node)]
               (cond-> []
                 (:data-role attrs) (conj [:role (:data-role attrs)])
                 (:data-frontier-callout-id attrs) (conj [:id (:data-frontier-callout-id attrs)]))))
           nodes)))

(defn- style-text
  [tree]
  (apply str (mapcat support/node-strings
                     (filter #(= :style (first %)) (support/hiccup-nodes tree)))))

(deftest every-hover-trigger-reveals-its-own-callout-from-the-callout-layer-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [chart-result (gen/one-of [support/chart-result-gen
                                                         support/rich-chart-result-gen])
                               mode support/overlay-mode-gen]
                  (let [model (support/chart-model-for chart-result mode)
                        tree (layers/chart-svg support/draft chart-result model)
                        nodes (support/hiccup-nodes tree)
                        layer-counts (callout-key-frequencies
                                      (rest (support/hiccup-nodes (layer-node tree))))
                        css (style-text tree)
                        links (keep trigger-link nodes)
                        overlay-links (filter #(re-find #"overlay-(standalone|contribution)-"
                                                        (:trigger %))
                                              links)]
                    (and (some #(= "[data-role=\"portfolio-optimizer-frontier-target-marker\"]"
                                   (:trigger %))
                               links)
                         (= (count (:overlay-points model)) (count overlay-links))
                         (every? (fn [{:keys [trigger callout key]}]
                                   (and (= 1 (get layer-counts key))
                                        (str/includes? css (str ":has(" trigger ":hover) " callout))
                                        (str/includes? css (str ":has(" trigger ":focus) " callout))))
                                 links)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
