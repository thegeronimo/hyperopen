(ns hyperopen.views.active-asset.outcome-tooltip-regression-properties-test
  (:require [clojure.string :as str]
            [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.active-asset.outcome-tooltip :as outcome-tooltip]))

(def ^:private default-summary
  "This market resolves to YES or NO based on the following settlement condition at the specified time.")

(def ^:private word-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (seq "abcdefghijklmnopqrstuvwxyz0123456789 ")) 1 24)))

(def ^:private text-gen
  (gen/fmap #(str "cond " %) word-gen))

(def ^:private payout-label-gen
  (gen/fmap #(str "side " %) word-gen))

(def ^:private padding-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements [\space \tab \newline]) 0 3)))

(def ^:private panel-scenario-gen
  (gen/let [text text-gen
            other text-gen
            lead padding-gen
            trail padding-gen
            summary-mode (gen/elements [:default :same :other])
            settlement-mode (gen/elements [:same-padded :other :default-text])
            yes-label (gen/one-of [(gen/return nil) payout-label-gen])
            no-label (gen/one-of [(gen/return nil) payout-label-gen])]
    {:summary (case summary-mode
                :default nil
                :same text
                :other other)
     :settlement-label (case settlement-mode
                         :same-padded (str lead text trail)
                         :other (str lead other trail)
                         :default-text default-summary)
     :text text
     :yes-label yes-label
     :no-label no-label}))

(defn- render-panel
  [{:keys [summary settlement-label yes-label no-label]}]
  (outcome-tooltip/outcome-tooltip-panel
   {:title "T"
    :summary summary
    :settlement-label settlement-label
    :settlement-time-label "May 3"
    :yes-label yes-label
    :no-label no-label
    :yes-payout-label "$1"
    :no-payout-label "$0"
    :footer-label "Footer"}))

(defn- effective-summary
  [{:keys [summary]}]
  (or summary default-summary))

(deftest settlement-row-appears-only-when-copy-differs-from-summary-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario panel-scenario-gen]
                  (let [strings (set (hiccup/collect-strings (render-panel scenario)))
                        differs? (not= (str/trim (effective-summary scenario))
                                       (str/trim (:settlement-label scenario)))]
                    (= differs? (contains? strings "Settlement Condition")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest settlement-text-is-never-rendered-twice-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario panel-scenario-gen]
                  (let [strings (hiccup/collect-strings (render-panel scenario))
                        target (str/trim (:settlement-label scenario))
                        copies (count (filter #(= target (str/trim %)) strings))]
                    (= 1 copies))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest payout-rule-row-is-always-present-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario panel-scenario-gen]
                  (let [node (render-panel scenario)
                        strings (set (hiccup/collect-strings node))]
                    (and (contains? strings "Payout Rule")
                         (contains? strings (or (:yes-label scenario) "YES"))
                         (contains? strings (or (:no-label scenario) "NO"))
                         (some? (hiccup/find-by-data-role node "outcome-tooltip-payout-icon"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest tooltip-has-a-single-scroll-container-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario panel-scenario-gen]
                  (let [node (render-panel scenario)
                        scrollers (hiccup/find-all-nodes
                                   node
                                   #(contains? (hiccup/node-class-set %) "overflow-y-auto"))]
                    (and (= 1 (count scrollers))
                         (= "outcome-tooltip-scroll-container"
                            (:data-role (hiccup/node-attrs (first scrollers))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest settlement-label-wraps-instead-of-overflowing-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario panel-scenario-gen]
                  (let [label-node (hiccup/find-by-data-role (render-panel scenario)
                                                             "outcome-tooltip-settlement-label")
                        classes (hiccup/node-class-set label-node)]
                    (or (nil? label-node)
                        (and (contains? classes "whitespace-normal")
                             (contains? classes "break-words")
                             (not (contains? classes "whitespace-nowrap")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- detail-rows
  [node]
  (hiccup/find-all-nodes node #(contains? (hiccup/node-class-set %) "grid")))

(defn- element-children
  [node]
  (filter vector? (hiccup/node-children node)))

(deftest detail-row-bodies-are-shrinkable-grid-cells-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario panel-scenario-gen]
                  (let [node (render-panel scenario)
                        rows (detail-rows node)
                        settlement-shown? (some? (hiccup/find-by-data-role node "outcome-tooltip-settlement-label"))]
                    (and (= (if settlement-shown? 2 1) (count rows))
                         (every? (fn [row]
                                   (let [cells (element-children row)]
                                     (and (= 3 (count cells))
                                          (contains? (hiccup/node-class-set (nth cells 2)) "min-w-0"))))
                                 rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
