(ns hyperopen.views.trade.order-form-component-primitives-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.trade.order-form-component-primitives :as primitives]))

(defn- hiccup-nodes [node]
  (cond
    (vector? node) (cons node (mapcat hiccup-nodes (rest node)))
    (seq? node) (mapcat hiccup-nodes node)
    :else []))

(defn- nodes-with-tag [tree tag]
  (filter #(= tag (first %)) (hiccup-nodes tree)))

(defn- node-attrs [node]
  (let [attrs (second node)]
    (when (map? attrs) attrs)))

(defn- node-text [node]
  (apply str (filter string? (drop 1 node))))

(def ^:private label-gen
  (gen/one-of [gen/string-alphanumeric
               (gen/elements ["" "---" "!!" "Take Profit / Stop Loss" "Reduce Only"])]))

(defn- toggle-tree [label checked?]
  (primitives/row-toggle label checked? [:actions/toggle]))

(deftest row-toggle-root-is-not-a-label-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [label label-gen
                               checked? gen/any]
                  (not= :label (first (toggle-tree label checked?)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest row-toggle-binds-one-label-to-one-checkbox-by-id-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [label label-gen
                               checked? gen/any]
                  (let [tree (toggle-tree label checked?)
                        inputs (nodes-with-tag tree :input)
                        labels (nodes-with-tag tree :label)
                        input-attrs (node-attrs (first inputs))
                        label-attrs (node-attrs (first labels))]
                    (and (= 1 (count inputs))
                         (= 1 (count labels))
                         (= "checkbox" (:type input-attrs))
                         (string? (:id input-attrs))
                         (seq (:id input-attrs))
                         (= (:id input-attrs) (:for label-attrs))
                         (= label (node-text (first labels)))
                         (= (boolean checked?) (:checked input-attrs))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest row-toggle-explicit-id-wins-for-both-input-and-label-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [label label-gen
                               toggle-id (gen/not-empty gen/string-alphanumeric)]
                  (let [tree (primitives/row-toggle label true [:actions/toggle] toggle-id)
                        input-attrs (node-attrs (first (nodes-with-tag tree :input)))
                        label-attrs (node-attrs (first (nodes-with-tag tree :label)))]
                    (and (= toggle-id (:id input-attrs))
                         (= toggle-id (:for label-attrs))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
