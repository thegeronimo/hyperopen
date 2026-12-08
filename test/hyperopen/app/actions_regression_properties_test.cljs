(ns hyperopen.app.actions-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.app.actions :as app-actions]
            [hyperopen.portfolio.optimizer.actions :as portfolio-optimizer-actions]
            [hyperopen.portfolio.optimizer.runtime-catalog :as optimizer-runtime-catalog]
            [hyperopen.portfolio.route-runtime-module]
            [hyperopen.schema.runtime-registration.portfolio :as portfolio-registration]))

(def ^:private eager-optimizer-actions
  {:load-portfolio-optimizer-route
   portfolio-optimizer-actions/load-portfolio-optimizer-route
   :restore-or-preseed-portfolio-optimizer-draft
   portfolio-optimizer-actions/restore-or-preseed-portfolio-optimizer-draft})

(def ^:private optimizer-binding-keys
  (->> portfolio-registration/action-binding-rows
       (map second)
       (filter #(str/includes? (name %) "portfolio-optimizer"))
       vec))

(def ^:private gen-optimizer-binding-key
  (gen/elements optimizer-binding-keys))

(defn- runtime-optimizer-deps
  []
  (:portfolio-optimizer (app-actions/runtime-action-deps)))

(defn- lazy-module-optimizer-deps
  []
  (let [action-deps-fn (aget (aget js/globalThis "hyperopen" "portfolio" "route_runtime_module")
                             "action_deps")]
    (:portfolio-optimizer (action-deps-fn))))

(deftest every-optimizer-binding-key-has-a-callable-runtime-handler-property-test
  (let [deps (runtime-optimizer-deps)
        result (tc/quick-check
                100
                (prop/for-all [k gen-optimizer-binding-key]
                  (fn? (get deps k))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest eager-optimizer-actions-resolve-to-real-handlers-property-test
  (let [deps (runtime-optimizer-deps)
        result (tc/quick-check
                100
                (prop/for-all [k (gen/elements (keys eager-optimizer-actions))]
                  (identical? (get eager-optimizer-actions k) (get deps k))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest lazy-module-exports-exclude-every-eager-optimizer-action-property-test
  (let [exported (lazy-module-optimizer-deps)
        result (tc/quick-check
                100
                (prop/for-all [k (gen/elements (keys eager-optimizer-actions))]
                  (not (contains? exported k))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest lazy-module-exports-are-catalog-minus-eager-keys-property-test
  (let [catalog-keys (set (keys (:portfolio-optimizer (optimizer-runtime-catalog/action-deps))))
        exported-keys (set (keys (lazy-module-optimizer-deps)))
        result (tc/quick-check
                100
                (prop/for-all [k (gen/elements (vec catalog-keys))]
                  (= (contains? exported-keys k)
                     (not (contains? eager-optimizer-actions k)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))
    (is (= (apply disj catalog-keys (keys eager-optimizer-actions)) exported-keys))))
