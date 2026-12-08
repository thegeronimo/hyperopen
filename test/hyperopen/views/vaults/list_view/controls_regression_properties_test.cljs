(ns hyperopen.views.vaults.list-view.controls-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.vaults.list-view.controls :as controls]))

(def ^:private supported-ranges
  #{:day :week :month :three-month :six-month :one-year :two-year :all-time})

(def ^:private snapshot-range-gen
  (gen/elements [:day :week :month :three-month :six-month :one-year :two-year :all-time nil :bogus]))

(defn- click-values
  [tree]
  (->> (tree-seq coll? seq tree)
       (keep #(when (and (vector? %) (map? (second %)))
                (get-in (second %) [:on :click])))))

(deftest range-menu-option-clicks-are-single-dispatchable-actions-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [snapshot-range snapshot-range-gen]
                  (let [clicks (click-values (controls/range-menu snapshot-range))]
                    (and (= 8 (count clicks))
                         (every? (fn [click]
                                   (and (vector? click)
                                        (= 1 (count click))
                                        (vector? (first click))
                                        (keyword? (ffirst click))))
                                 clicks)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest range-menu-dispatches-every-supported-range-exactly-once-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [snapshot-range snapshot-range-gen]
                  (let [dispatched (->> (click-values (controls/range-menu snapshot-range))
                                        (map first)
                                        (filter #(= :actions/set-vaults-snapshot-range (first %)))
                                        (map second))]
                    (and (= (count supported-ranges) (count dispatched))
                         (= supported-ranges (set dispatched))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest filter-menu-option-clicks-are-single-dispatchable-actions-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [leading? gen/boolean
                               deposited? gen/boolean
                               others? gen/boolean
                               show-closed? gen/boolean]
                  (let [clicks (click-values (controls/role-filter-menu {:leading? leading?
                                                                          :deposited? deposited?
                                                                          :others? others?
                                                                          :show-closed? show-closed?}))]
                    (and (= 4 (count clicks))
                         (every? #(and (= 1 (count %))
                                       (= :actions/toggle-vaults-filter (ffirst %)))
                                 clicks)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
