(ns hyperopen.account.history.actions-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.history.actions :as history-actions]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.positions-vm :as positions-vm]
            [hyperopen.views.account-info.tabs.positions.mobile :as positions-mobile]
            [hyperopen.views.account-info.tabs.positions.test-support :as positions-support]
            [hyperopen.views.account-info.test-support.fixtures :as fixtures]))

(def ^:private anchor-keys
  [:left :right :top :bottom :width :height :viewport-width :viewport-height])

(def ^:private foreign-keys
  [:x :y :toJSON])

(def ^:private finite-number-gen
  (gen/one-of [gen/small-integer
               (gen/double* {:infinite? false :NaN? false :min -5000 :max 5000})]))

(def ^:private anchor-value-gen
  (gen/one-of
   [(gen/fmap (fn [n] {:raw n :expected n}) finite-number-gen)
    (gen/fmap (fn [n] {:raw (str n) :expected n}) finite-number-gen)
    (gen/fmap (fn [n] {:raw (str "  " n " ") :expected n}) gen/small-integer)
    (gen/fmap (fn [junk] {:raw junk :expected nil})
              (gen/elements ["" "   " "auto" "px" nil]))]))

(def ^:private anchor-spec-gen
  (gen/let [keys* (gen/fmap #(vec (distinct %))
                            (gen/vector (gen/elements (concat anchor-keys foreign-keys)) 0 11))
            values (gen/vector anchor-value-gen (count keys*))]
    (zipmap keys* values)))

(defn- raw-anchor-map
  [spec]
  (into {} (map (fn [[k {:keys [raw]}]] [k raw])) spec))

(defn- expected-anchor
  [spec]
  (let [expected (into {}
                       (keep (fn [[k {:keys [expected]}]]
                               (when (and (some #{k} anchor-keys)
                                          (some? expected))
                                 [k expected])))
                       spec)]
    (when (seq expected)
      expected)))

(def ^:private open-actions
  {:tpsl history-actions/open-position-tpsl-modal
   :margin history-actions/open-position-margin-modal
   :reduce history-actions/open-position-reduce-popover})

(def ^:private position-row
  (-> (fixtures/sample-position-row "xyz:NVDA" 10 "0.500")
      (assoc-in [:position :leverage :type] "isolated")))

(defn- opened-anchor
  [open-action anchor]
  (get-in (first (open-action {} position-row anchor)) [1 0 1 :anchor]))

(deftest open-position-overlay-anchor-is-same-for-js-object-and-map-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [spec anchor-spec-gen]
                  (let [expected (expected-anchor spec)
                        clj-anchor (raw-anchor-map spec)
                        js-anchor (clj->js clj-anchor)]
                    (every? (fn [open-action]
                              (and (= expected (opened-anchor open-action clj-anchor))
                                   (= expected (opened-anchor open-action js-anchor))))
                            (vals open-actions)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private phone-overlay-breakpoint-px 640)

(def ^:private overlay-action-ids
  #{:actions/open-position-tpsl-modal
    :actions/open-position-margin-modal
    :actions/open-position-reduce-popover})

(def ^:private action-id->open-action
  {:actions/open-position-tpsl-modal history-actions/open-position-tpsl-modal
   :actions/open-position-margin-modal history-actions/open-position-margin-modal
   :actions/open-position-reduce-popover history-actions/open-position-reduce-popover})

(def ^:private position-row-vm
  (positions-vm/position-row-vm position-row))

(defn- render-mobile-card
  [width height]
  (positions-support/with-viewport
    width
    height
    (fn []
      (positions-mobile/mobile-position-card-from-vm (:row-key position-row-vm)
                                                     position-row-vm
                                                     nil nil nil
                                                     false))))

(defn- overlay-click-actions
  [card]
  (->> (hiccup/find-all-nodes card #(and (vector? %)
                                         (map? (second %))
                                         (vector? (get-in % [1 :on :click]))))
       (mapcat #(get-in % [1 :on :click]))
       (filter #(contains? overlay-action-ids (first %)))
       vec))

(defn- detail-trigger-click-actions
  [card data-attr]
  (->> (hiccup/find-all-nodes card #(and (vector? %)
                                         (map? (second %))
                                         (= "true" (get-in % [1 data-attr]))))
       (map #(get-in % [1 :on :click]))
       vec))

(def ^:private detail-trigger->action-id
  {:data-position-margin-trigger :actions/open-position-margin-modal
   :data-position-tpsl-trigger :actions/open-position-tpsl-modal})

(def ^:private expected-overlay-action-frequencies
  {:actions/open-position-margin-modal 2
   :actions/open-position-tpsl-modal 2
   :actions/open-position-reduce-popover 1})

(defn- anchor-inside-viewport?
  [{:keys [left right top bottom viewport-width viewport-height]} width height]
  (and (= width viewport-width)
       (= height viewport-height)
       (<= 0 left right width)
       (<= 0 top bottom height)
       (< left right)
       (< top bottom)))

(defn- overlay-action-anchored-for-viewport?
  [width height [action-id row anchor]]
  (and (= (:row-data position-row-vm) row)
       (if (<= width phone-overlay-breakpoint-px)
         (and (map? anchor)
              (anchor-inside-viewport?
               (opened-anchor (action-id->open-action action-id) anchor)
               width
               height))
         (= :event.currentTarget/bounds anchor))))

(defn- detail-trigger-opens-its-overlay?
  [card width height [data-attr action-id]]
  (let [clicks (detail-trigger-click-actions card data-attr)]
    (and (= 1 (count clicks))
         (= 1 (count (first clicks)))
         (= action-id (ffirst (first clicks)))
         (overlay-action-anchored-for-viewport? width height (first (first clicks))))))

(deftest mobile-position-triggers-carry-viewport-anchor-on-phones-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [width (gen/choose 200 1023)
                               height (gen/choose 400 1400)]
                  (let [card (render-mobile-card width height)
                        actions (overlay-click-actions card)]
                    (and (= expected-overlay-action-frequencies
                            (frequencies (map first actions)))
                         (every? #(overlay-action-anchored-for-viewport? width height %)
                                 actions)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest mobile-position-detail-edit-triggers-open-matching-overlay-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [width (gen/choose 200 1023)
                               height (gen/choose 400 1400)]
                  (let [card (render-mobile-card width height)]
                    (every? #(detail-trigger-opens-its-overlay? card width height %)
                            detail-trigger->action-id))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
