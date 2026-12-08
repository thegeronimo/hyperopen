(ns hyperopen.app.startup-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.app.startup :as app-startup]
            [hyperopen.runtime.effect-order-contract :as contract]))

(def hex-digit-gen
  (gen/elements (vec "0123456789abcdef")))

(def vault-address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector hex-digit-gen 40)))

(def vault-base-path-gen
  (gen/one-of [(gen/return "/vaults")
               (gen/fmap #(str "/vaults/" %) vault-address-gen)]))

(def path-suffix-gen
  (gen/elements ["" "/" "//" "?tab=returns" "/?range=30d" "#section" "?a=1&b=2"]))

(def vault-path-case-gen
  (gen/let [base vault-base-path-gen
            suffix path-suffix-gen]
    {:base base
     :path (str base suffix)}))

(def other-route-gen
  (gen/elements ["/trade" "/portfolio" "/vaults" "/leaderboard" "/staking"]))

(def state-gen
  (gen/let [router-path other-route-gen
            indicators (gen/vector (gen/elements [:sma :ema :rsi]) 0 3)
            benchmarks (gen/vector vault-address-gen 0 3)]
    {:router {:path router-path}
     :chart-options {:active-indicators indicators}
     :vaults-ui {:detail-returns-benchmark-coins benchmarks}}))

(def opts-gen
  (gen/hash-map :defer-trade-chart? gen/boolean
                :defer-trading-indicators? gen/boolean
                :defer-account-surfaces? gen/boolean
                :defer-account-tab-modules? gen/boolean))

(defn- route-change-effects
  [state path opts]
  (#'app-startup/route-change-effects state path opts))

(deftest vault-route-change-always-loads-route-data-once-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [base path]} vault-path-case-gen
                               state state-gen
                               opts opts-gen]
                  (let [effects (route-change-effects state path opts)
                        loads (filter #(= :actions/load-vault-route (first %)) effects)]
                    (= [[:actions/load-vault-route base]] (vec loads)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-route-data-load-follows-module-load-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [base path]} vault-path-case-gen
                               state state-gen
                               opts opts-gen]
                  (let [effects (route-change-effects state path opts)
                        ids (mapv first effects)
                        module-index (.indexOf ids :effects/load-route-module)
                        load-index (.indexOf ids :actions/load-vault-route)]
                    (and (pos? (count effects))
                         (<= (count (filter #{:effects/load-route-module} ids)) 1)
                         (or (neg? module-index)
                             (and (= [:effects/load-route-module base]
                                     (nth effects module-index))
                                  (< module-index load-index)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- heavy-effects-gen
  [action-id]
  (let [heavy-ids (vec (sort (:heavy-effect-ids (contract/action-policy action-id))))]
    (gen/let [ids (gen/vector (gen/elements heavy-ids) 1 6)
              duplicated (gen/elements ids)
              arg vault-address-gen]
      (mapv (fn [id] [id arg]) (conj ids duplicated)))))

(defn- vault-effects-gen
  [action-id]
  (gen/let [saves (gen/vector (gen/return [:effects/save [:vaults-ui :list-loading?] true]) 1 3)
            heavy (heavy-effects-gen action-id)]
    (into saves heavy)))

(deftest vault-load-actions-accept-duplicate-heavy-effects-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[action-id effects]
                               (gen/bind (gen/elements [:actions/load-vault-route
                                                        :actions/load-vault-detail])
                                         (fn [action-id]
                                           (gen/fmap (fn [effects] [action-id effects])
                                                     (vault-effects-gen action-id))))]
                  (let [summary (contract/effect-order-summary action-id effects)]
                    (and (seq (:duplicate-heavy-effect-ids summary))
                         (true? (:phase-order-valid summary))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
