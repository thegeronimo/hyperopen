(ns hyperopen.views.staking.popovers-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.staking.popovers :as popovers]))

(def ^:private kind-gen
  (gen/elements [:transfer :stake :unstake]))

(def ^:private anchor-gen
  (gen/let [top (gen/choose 0 400)
            height (gen/choose 0 80)
            right (gen/choose 100 1400)
            viewport-width (gen/choose 320 2000)
            viewport-height (gen/choose 1200 1600)
            bottom-offset (gen/one-of [(gen/return nil) (gen/choose 0 120)])]
    (cond-> {:top top
             :height height
             :right right
             :viewport-width viewport-width
             :viewport-height viewport-height}
      (some? bottom-offset) (assoc :bottom (+ top bottom-offset)))))

(defn- px
  [style k]
  (js/parseFloat (get style k)))

(defn- layout
  [anchor kind]
  (#'popovers/action-popover-layout-style anchor kind))

(defn- find-node
  [pred node]
  (cond
    (vector? node) (or (when (pred node) node)
                       (some #(find-node pred %) (rest node)))
    (seq? node) (some #(find-node pred %) node)
    :else nil))

(deftest popover-never-overlaps-its-trigger-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [anchor anchor-gen
                               kind kind-gen]
                  (let [style (layout anchor kind)
                        top (px style :top)
                        top-bound (:top anchor)
                        trigger-bottom (if (and (some? (:bottom anchor))
                                                (>= (- (:bottom anchor) top-bound) 8))
                                         (:bottom anchor)
                                         (+ top-bound (max 36 (:height anchor))))]
                    (>= top trigger-bottom))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest popover-stays-inside-viewport-horizontally-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [anchor anchor-gen
                               kind kind-gen]
                  (let [style (layout anchor kind)
                        left (px style :left)
                        width (px style :width)
                        viewport-width (max 320 (:viewport-width anchor) (+ (:right anchor) 12))]
                    (and (<= width 560)
                         (>= left 12)
                         (<= (+ left width 12) viewport-width)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- render-layer-without-dom
  [props]
  (let [had-document? (js-in "document" js/globalThis)
        previous (.-document js/globalThis)]
    (set! (.-document js/globalThis) nil)
    (try
      (popovers/action-popover-layer props)
      (finally
        (if had-document?
          (set! (.-document js/globalThis) previous)
          (js-delete js/globalThis "document"))))))

(deftest popover-panel-uses-the-deterministic-surface-class-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [anchor anchor-gen
                               kind kind-gen]
                  (let [layer (render-layer-without-dom
                               {:action-popover {:open? true :kind kind :anchor anchor}
                                :form {}
                                :balances {}
                                :validators []})
                        panel (find-node #(= "staking-action-popover" (get-in % [1 :data-role]))
                                         layer)
                        classes (get-in panel [1 :class])]
                    (and (some? panel)
                         (some #{"staking-action-popover-surface"} classes)
                         (not-any? #(str/starts-with? % "bg-[") classes)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
