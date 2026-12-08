(ns hyperopen.schema.contracts-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.schema.contracts :as contracts]
            [hyperopen.schema.contracts.action-args :as action-args]
            [hyperopen.schema.contracts.common :as common]))

(def ^:private optional-string-action-ids
  (->> action-args/action-args-spec-by-id
       (filter (fn [[_ spec]] (= ::common/optional-string-args spec)))
       (mapv key)
       sort
       vec))

(def ^:private arg-gen
  (gen/one-of [gen/string
               (gen/return nil)
               gen/small-integer
               gen/keyword
               (gen/return {})]))

(def ^:private args-gen
  (gen/one-of [(gen/return [])
               (gen/vector arg-gen 1)
               (gen/vector arg-gen 2 4)]))

(defn- accepted?
  [action-id args]
  (try
    (contracts/assert-action-args! action-id args {:phase :test})
    true
    (catch :default _ false)))

(defn- model-accepts?
  [args]
  (and (<= (count args) 1)
       (or (empty? args)
           (nil? (first args))
           (string? (first args)))))

(deftest optional-string-action-ids-are-discovered-test
  (is (some #{:actions/start-spectate-mode} optional-string-action-ids))
  (is (some #{:actions/add-spectate-mode-watchlist-address} optional-string-action-ids)))

(deftest optional-string-actions-accept-zero-arg-dispatch-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [action-id (gen/elements optional-string-action-ids)]
                  (= [] (contracts/assert-action-args! action-id [] {:phase :test}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest optional-string-actions-accept-exactly-nil-or-string-args-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [action-id (gen/elements optional-string-action-ids)
                               args args-gen]
                  (= (model-accepts? args) (accepted? action-id args))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
