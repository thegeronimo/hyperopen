(ns hyperopen.workbench.support.layout-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.workbench.support.dispatch :as dispatch]
            [hyperopen.workbench.support.layout :as layout]
            [hyperopen.workbench.support.state :as ws]))

(def ^:private class-name-gen
  (gen/not-empty (gen/fmap #(apply str %)
                           (gen/vector (gen/elements (seq "abcxyz-[]0129:/")) 1 12))))

(def ^:private extra-classes-gen
  (gen/vector class-name-gen 0 6))

(def ^:private other-attrs-gen
  (gen/fmap (fn [entries]
              (into {} (map (fn [[k v]] [(keyword (str "attr-" k)) v])) entries))
            (gen/vector (gen/tuple (gen/choose 0 9) (gen/one-of [gen/string gen/small-integer gen/boolean]))
                        0 5)))

(def ^:private class-attrs-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap (fn [classes] {:class classes}) extra-classes-gen)]))

(defn- build-view
  [attrs]
  (dispatch/reset-registry!)
  (let [store (ws/create-store ::scene {:ok true})]
    {:store store
     :view (layout/interactive-shell store {} attrs [:div "content"])}))

(deftest interactive-shell-class-is-base-followed-by-caller-extras-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [class-attrs class-attrs-gen
                               others other-attrs-gen]
                  (let [attrs (merge others class-attrs)
                        extras (or (:class class-attrs) [])
                        {:keys [view]} (build-view attrs)]
                    (and (= :div (first view))
                         (= (into ["min-h-full"] extras) (:class (second view)))
                         (= [:div "content"] (nth view 2))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest interactive-shell-keeps-caller-attrs-and-scene-id-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [class-attrs class-attrs-gen
                               others other-attrs-gen]
                  (let [attrs (merge others class-attrs)
                        {:keys [store view]} (build-view attrs)
                        out (second view)]
                    (and (= (dissoc attrs :class) (dissoc out :class :data-workbench-scene-id))
                         (= (dispatch/scene-attr store) (:data-workbench-scene-id out))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest interactive-shell-caller-scene-id-overrides-default-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [class-attrs class-attrs-gen
                               custom-id class-name-gen]
                  (let [attrs (assoc (or class-attrs {}) :data-workbench-scene-id custom-id)
                        {:keys [view]} (build-view attrs)]
                    (and (= custom-id (:data-workbench-scene-id (second view)))
                         (= (into ["min-h-full"] (or (:class class-attrs) []))
                            (:class (second view)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
