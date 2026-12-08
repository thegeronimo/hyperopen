(ns hyperopen.chart.actions-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.chart.actions :as actions]))

(def ^:private flag-keys
  {:tf :timeframes-dropdown-visible
   :ct :chart-type-dropdown-visible
   :ind :indicators-dropdown-visible})

(def ^:private flag-gen
  (gen/elements [nil true false]))

(def ^:private chart-options-gen
  (gen/let [tf flag-gen ct flag-gen ind flag-gen]
    (cond-> {}
      (some? tf) (assoc (:tf flag-keys) tf)
      (some? ct) (assoc (:ct flag-keys) ct)
      (some? ind) (assoc (:ind flag-keys) ind))))

(def ^:private op-gen
  (gen/one-of
   [(gen/elements [[:toggle-tf] [:toggle-ct] [:toggle-ind]])
    (gen/fmap (fn [tf] [:select-tf tf]) (gen/elements [:1m :5m :1h :1d]))
    (gen/fmap (fn [ct] [:select-ct ct]) (gen/elements [:candlestick :line :bar]))]))

(defn- apply-effect
  [state [effect-id & args]]
  (case effect-id
    :effects/save-many (reduce (fn [acc [path value]] (assoc-in acc path value))
                               state
                               (first args))
    :effects/save (assoc-in state (first args) (second args))
    state))

(defn- run-op
  [state [op arg]]
  (let [effects (case op
                  :toggle-tf (actions/toggle-timeframes-dropdown state)
                  :toggle-ct (actions/toggle-chart-type-dropdown state)
                  :toggle-ind (actions/toggle-indicators-dropdown state)
                  :select-tf (actions/select-chart-timeframe state arg)
                  :select-ct (actions/select-chart-type state arg))]
    (reduce apply-effect state effects)))

(defn- open-count
  [state]
  (count (filter #(true? (get-in state [:chart-options %])) (vals flag-keys))))

(defn- open-flag
  [state k]
  (true? (get-in state [:chart-options (get flag-keys k)])))

(deftest chart-dropdown-toggle-and-select-leave-at-most-one-open-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [chart-options chart-options-gen
                               ops (gen/vector op-gen 1 12)]
                  (loop [state {:chart-options chart-options}
                         remaining ops]
                    (if-let [op (first remaining)]
                      (let [next-state (run-op state op)]
                        (if (<= (open-count next-state) 1)
                          (recur next-state (rest remaining))
                          false))
                      true))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest chart-dropdown-toggle-opens-closed-menu-and-closes-others-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [chart-options chart-options-gen
                               which (gen/elements [:tf :ct :ind])]
                  (let [state {:chart-options chart-options}
                        was-open? (open-flag state which)
                        next-state (run-op state [(case which
                                                    :tf :toggle-tf
                                                    :ct :toggle-ct
                                                    :ind :toggle-ind)])
                        others (remove #{which} [:tf :ct :ind])]
                    (and (= (not was-open?) (open-flag next-state which))
                         (every? #(not (open-flag next-state %)) others)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest chart-dropdown-select-sets-choice-and-closes-all-menus-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [chart-options chart-options-gen
                               timeframe (gen/elements [:1m :5m :1h :1d])
                               chart-type (gen/elements [:candlestick :line :bar])]
                  (let [state {:chart-options chart-options}
                        after-tf (run-op state [:select-tf timeframe])
                        after-ct (run-op state [:select-ct chart-type])]
                    (and (zero? (open-count after-tf))
                         (zero? (open-count after-ct))
                         (= timeframe (get-in after-tf [:chart-options :selected-timeframe]))
                         (= chart-type (get-in after-ct [:chart-options :selected-chart-type]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest chart-dropdown-double-toggle-closes-all-or-leaves-only-that-menu-open-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [chart-options chart-options-gen
                               which (gen/elements [:tf :ct :ind])]
                  (let [toggle-op [(case which
                                     :tf :toggle-tf
                                     :ct :toggle-ct
                                     :ind :toggle-ind)]
                        state {:chart-options chart-options}
                        was-open? (open-flag state which)
                        once (run-op state toggle-op)
                        twice (run-op once toggle-op)
                        others (remove #{which} [:tf :ct :ind])]
                    (if was-open?
                      (and (zero? (open-count once))
                           (open-flag twice which)
                           (every? #(not (open-flag twice %)) others))
                      (and (open-flag once which)
                           (every? #(not (open-flag once %)) others)
                           (zero? (open-count twice)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
