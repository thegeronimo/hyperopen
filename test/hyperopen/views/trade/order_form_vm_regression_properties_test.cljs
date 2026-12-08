(ns hyperopen.views.trade.order-form-vm-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.trade.order-form-handlers :as handlers]
            [hyperopen.views.trade.order-form-view :as view]
            [hyperopen.views.trade.order-form-vm :as vm]
            [hyperopen.views.trade.order-form.test-support :as support]))

(def ^:private label-kind-gen
  (gen/elements [:side-label :side-name :none]))

(def ^:private sides-gen
  (gen/let [indexes (gen/fmap #(vec (sort %))
                              (gen/not-empty (gen/set (gen/choose 0 3))))
            kinds (gen/vector label-kind-gen (count indexes))]
    (mapv (fn [idx kind]
            (cond-> {:side-index idx
                     :coin (str "#" idx)}
              (= kind :side-label) (assoc :side-label (str "Label" idx))
              (= kind :side-name) (assoc :side-name (str "Name" idx))))
          indexes
          kinds)))

(defn- outcome-state [form-overrides market-overrides sides]
  (assoc (support/base-state (merge {:type :limit} form-overrides))
         :active-asset "outcome:0"
         :active-market (merge {:coin "outcome:0"
                                :quote "USDH"
                                :market-type :outcome
                                :szDecimals 0
                                :outcome-sides sides}
                               market-overrides)))

(defn- own-side-label [side]
  (or (:side-label side)
      (:side-name side)
      (str "Side " (:side-index side))))

(defn- labelled? [side]
  (boolean (or (:side-label side) (:side-name side))))

(defn- base-symbol-names-selected-side? [sides selected base-symbol]
  (let [matched (first (filter #(= selected (:side-index %)) sides))
        fallback (first sides)]
    (cond
      matched (= (own-side-label matched) base-symbol)
      (labelled? fallback) (= (own-side-label fallback) base-symbol)
      :else (and (string? base-symbol)
                 (str/starts-with? base-symbol "Side ")))))

(deftest outcome-base-symbol-is-the-selected-side-label-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [sides sides-gen
                               selected (gen/choose 0 5)]
                  (base-symbol-names-selected-side?
                   sides
                   selected
                   (:base-symbol
                    (vm/order-form-vm
                     (outcome-state {:outcome-side selected} {} sides))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private form-handlers (handlers/build-handlers))

(def ^:private perp-only-markers
  {:leverage (get-in form-handlers [:leverage :on-toggle-leverage-popover])
   :reduce-only (get-in form-handlers [:toggles :on-toggle-reduce-only])
   :tpsl-toggle (get-in form-handlers [:toggles :on-toggle-tpsl-panel])
   :tpsl-panel (get-in form-handlers [:tp-sl :on-set-tp-trigger])
   :post-only (get-in form-handlers [:toggles :on-toggle-post-only])})

(defn- dispatched-payloads [tree]
  (into #{}
        (comp (filter vector?)
              (keep hiccup/node-attrs)
              (mapcat (comp vals :on)))
        (tree-seq #(or (vector? %) (seq? %)) seq tree)))

(defn- present-markers [tree]
  (let [payloads (dispatched-payloads tree)]
    (set (keep (fn [[marker-key marker]]
                 (when (contains? payloads marker) marker-key))
               perp-only-markers))))

(defn- only-nil-children? [node]
  (let [children (hiccup/node-children node)]
    (and (seq children)
         (every? nil? children))))

(defn- empty-containers [tree]
  (support/find-all-nodes tree
                          #(and (= :div (first %))
                                (only-nil-children? %))))

(defn- side-buttons [tree]
  (support/find-all-nodes tree
                          #(and (= :button (first %))
                                (contains? (hiccup/node-class-set %) "of-side-btn"))))

(defn- click-of [node]
  (get-in node [1 :on :click]))

(defn- buy-long-sell-short-clicks []
  (let [select-side (get-in form-handlers [:side :on-select-side])]
    #{(select-side :buy) (select-side :sell)}))

(defn- render-standard-form [state controls]
  (let [view-model (vm/order-form-vm state)]
    (#'view/render-standard-order-form
     {:state state
      :vm (update view-model :controls merge controls)
      :handlers form-handlers
      :ui {}})))

(def ^:private controls-gen
  (gen/let [limit-like? gen/boolean
            tpsl-toggle? gen/boolean
            tpsl-panel? gen/boolean
            post-only? gen/boolean]
    {:show-limit-like-controls? limit-like?
     :show-tpsl-toggle? tpsl-toggle?
     :show-tpsl-panel? tpsl-panel?
     :show-post-only? post-only?
     :show-vol-range? false}))

(def ^:private form-gen
  (gen/let [order-type (gen/elements [:limit :market])
            side (gen/elements [:buy :sell])
            reduce-only? gen/boolean
            post-only? gen/boolean]
    {:type order-type
     :side side
     :reduce-only reduce-only?
     :post-only post-only?}))

(defn- expected-perp-markers [controls]
  (cond-> #{:leverage :reduce-only}
    (:show-tpsl-toggle? controls) (conj :tpsl-toggle)
    (:show-tpsl-panel? controls) (conj :tpsl-panel)
    (:show-post-only? controls) (conj :post-only)))

(deftest outcome-standard-form-hides-perp-only-controls-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [sides sides-gen
                               selected (gen/choose 0 5)
                               form form-gen
                               controls controls-gen]
                  (let [perp-tree (render-standard-form (support/base-state form) controls)
                        outcome-tree (render-standard-form
                                      (outcome-state (assoc form :outcome-side selected) {} sides)
                                      controls)
                        side-clicks (buy-long-sell-short-clicks)]
                    (and (= (expected-perp-markers controls) (present-markers perp-tree))
                         (= side-clicks (set (map click-of (side-buttons perp-tree))))
                         (empty? (present-markers outcome-tree))
                         (empty? (empty-containers outcome-tree))
                         (not-any? #(contains? side-clicks (click-of %))
                                   (side-buttons outcome-tree))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- outcome-side-button-matches? [selected action-prefix side button]
  (let [side-index (:side-index side)
        classes (hiccup/node-class-set button)
        select-outcome-side (get-in form-handlers [:outcome :on-select-outcome-side])]
    (and (= (str action-prefix (own-side-label side))
            (hiccup/node-text button))
         (= (select-outcome-side side-index) (click-of button))
         (or (not= selected side-index)
             (contains? classes (if (= 1 side-index) "bg-ho-sell-hi" "bg-ho-accent"))))))

(deftest outcome-side-buttons-carry-action-and-side-label-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [sides sides-gen
                               selected (gen/choose 0 5)
                               form form-gen
                               controls controls-gen]
                  (let [tree (render-standard-form
                              (outcome-state (assoc form :outcome-side selected) {} sides)
                              controls)
                        buttons (side-buttons tree)
                        action-prefix (if (= :sell (:side form)) "Sell " "Buy ")]
                    (and (= (count sides) (count buttons))
                         (not-any? #{"Outcome"} (hiccup/collect-strings tree))
                         (every? true?
                                 (map (partial outcome-side-button-matches? selected action-prefix)
                                      sides
                                      buttons))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vm-size-input-mode-and-quote-follow-form-and-market-property-test
  (let [two-sides [{:side-index 0 :side-label "Yes" :coin "#0"}
                   {:side-index 1 :side-label "No" :coin "#1"}]
        result (tc/quick-check
                150
                (prop/for-all [market-type (gen/elements [:perp :spot :outcome])
                               quote-symbol (gen/elements ["USDC" "USDH" "USDT0"])
                               mode (gen/elements [:base :quote])]
                  (let [state (outcome-state {:size-input-mode mode}
                                             {:quote quote-symbol
                                              :market-type market-type}
                                             two-sides)
                        view-model (vm/order-form-vm state)]
                    (and (= mode (:size-input-mode view-model))
                         (= quote-symbol (:quote-symbol view-model))
                         (= (= :outcome market-type) (:outcome? view-model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
