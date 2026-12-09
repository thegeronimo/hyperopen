(ns hyperopen.views.account-info.tabs.balances.shared-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.tabs.balances :as balances-tab]
            [hyperopen.views.account-info.tabs.balances.shared :as balances-shared]))

(defn- hiccup-nodes
  [tree]
  (tree-seq #(or (vector? %) (seq? %)) seq tree))

(defn- node-classes
  [node]
  (when (and (vector? node) (map? (second node)))
    (let [class-value (:class (second node))]
      (cond
        (vector? class-value) (set class-value)
        (string? class-value) #{class-value}
        :else #{}))))

(defn- class-sets-containing
  [tree class-name]
  (->> (hiccup-nodes tree)
       (keep node-classes)
       (filter #(contains? % class-name))))

(def ^:private tooltip-position-gen
  (gen/elements [:top :bottom nil :left :right]))

(def ^:private tooltip-args-gen
  (gen/fmap (fn [[coin balance decimals position]]
              {:coin coin
               :available-balance balance
               :amount-decimals decimals
               :tooltip-position position})
            (gen/tuple (gen/elements ["USDC" "HYPE" "BTC" nil])
                       (gen/one-of [(gen/double* {:min 0 :max 1000000 :NaN? false :infinite? false})
                                    (gen/fmap str (gen/choose 0 100000))])
                       (gen/choose 0 8)
                       tooltip-position-gen)))

(defn- disabled-node
  [args]
  (balances-shared/available-balance-value-node (assoc args :transfer-disabled? true)))

(defn- panel-classes
  [tree]
  (first (class-sets-containing tree "pointer-events-none")))

(defn- caret-classes
  [tree]
  (first (class-sets-containing tree "border-4")))

(deftest available-balance-tooltip-panel-and-caret-sit-on-opposite-sides-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [args tooltip-args-gen]
                  (let [tree (disabled-node args)
                        panel (panel-classes tree)
                        caret (caret-classes tree)
                        bottom? (= :bottom (:tooltip-position args))]
                    (and (some? panel)
                         (some? caret)
                         (if bottom?
                           (and (contains? panel "top-full")
                                (not (contains? panel "bottom-full"))
                                (contains? caret "bottom-full")
                                (not (contains? caret "top-full")))
                           (and (contains? panel "bottom-full")
                                (not (contains? panel "top-full"))
                                (contains? caret "top-full")
                                (not (contains? caret "bottom-full"))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest available-balance-tooltip-panel-is-centered-above-sticky-layers-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [args tooltip-args-gen]
                  (let [panel (panel-classes (disabled-node args))]
                    (and (contains? panel "z-[120]")
                         (contains? panel "left-1/2")
                         (contains? panel "-translate-x-1/2")
                         (not (contains? panel "right-0"))
                         (not (contains? panel "z-50"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest available-balance-without-transfer-restriction-is-plain-text-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [args tooltip-args-gen
                               disabled (gen/elements [false nil])]
                  (string? (balances-shared/available-balance-value-node
                            (assoc args :transfer-disabled? disabled)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private unified-balance-rows-gen
  (gen/fmap (fn [specs]
              (vec (map-indexed (fn [idx [coin balance decimals]]
                                  {:key (str "unified-row-" idx)
                                   :coin coin
                                   :total-balance balance
                                   :available-balance balance
                                   :usdc-value balance
                                   :amount-decimals decimals
                                   :transfer-disabled? true})
                                specs)))
            (gen/vector (gen/tuple (gen/elements ["USDC" "HYPE" "BTC" "PURR"])
                                   (gen/double* {:min 1 :max 1000000 :NaN? false :infinite? false})
                                   (gen/choose 0 8))
                        1 6)))

(defn- tooltip-panel-classes-in
  [node]
  (some-> (hiccup/find-first-node node #(and (= :div (first %))
                                             (contains? (hiccup/node-class-set %) "pointer-events-none")
                                             (contains? (hiccup/node-class-set %) "group-hover:opacity-100")))
          hiccup/node-class-set))

(defn- expected-panel-side
  [idx]
  (if (zero? idx) "top-full" "bottom-full"))

(defn- panel-on-side?
  [panel side]
  (let [other (if (= side "top-full") "bottom-full" "top-full")]
    (and (some? panel)
         (contains? panel side)
         (not (contains? panel other)))))

(deftest balances-table-opens-only-the-first-row-tooltip-downward-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [rows unified-balance-rows-gen]
                  (let [content (balances-tab/balances-tab-content rows false {:column nil :direction :asc})
                        viewport (hiccup/find-by-data-role content "account-tab-rows-viewport")
                        rendered-rows (vec (hiccup/node-children viewport))]
                    (and (= (count rows) (count rendered-rows))
                         (every? (fn [idx]
                                   (panel-on-side? (tooltip-panel-classes-in (nth rendered-rows idx))
                                                   (expected-panel-side idx)))
                                 (range (count rows)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest balances-mobile-card-tooltip-follows-its-table-position-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [[rows expanded-idx] (gen/bind unified-balance-rows-gen
                                                             (fn [rows]
                                                               (gen/tuple (gen/return rows)
                                                                          (gen/choose 0 (dec (count rows))))))]
                  (let [expanded-key (:key (nth rows expanded-idx))
                        content (balances-tab/balances-tab-content rows
                                                                   false
                                                                   {:column nil :direction :asc}
                                                                   ""
                                                                   {:mobile-expanded-card {:balances expanded-key}})
                        card (hiccup/find-by-data-role content (str "mobile-balance-card-" expanded-key))]
                    (panel-on-side? (tooltip-panel-classes-in card)
                                    (expected-panel-side expanded-idx)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
