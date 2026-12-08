(ns hyperopen.portfolio.optimizer.actions.common-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.common :as common]
            [hyperopen.portfolio.optimizer.actions.run :as run-actions]))

(def ^:private uncached-vault-index-effect
  [:effects/api-fetch-vault-index])

(def ^:private cached-vault-index-effect
  [:effects/api-fetch-vault-index-with-cache])

(def ^:private vault-row-gen
  (gen/hash-map :vault-address (gen/fmap #(str "0x" %) gen/string-alphanumeric)
                :name gen/string-alphanumeric
                :tvl gen/nat))

(def ^:private merged-index-rows-gen
  (gen/one-of [(gen/return ::absent)
               (gen/return nil)
               (gen/return [])
               (gen/return '())
               (gen/vector vault-row-gen 1 4)]))

(def ^:private unrelated-state-gen
  (gen/hash-map :asset-selector (gen/hash-map :phase (gen/elements [:full :bootstrap nil]))
                :wallet (gen/hash-map :address (gen/elements [nil "0xabc"]))))

(defn- state-with-rows
  [base rows vaults-extra]
  (if (= ::absent rows)
    (cond-> base
      vaults-extra (assoc :vaults vaults-extra))
    (assoc base :vaults (assoc (or vaults-extra {}) :merged-index-rows rows))))

(def ^:private vault-state-gen
  (gen/let [base unrelated-state-gen
            rows merged-index-rows-gen
            vaults-extra (gen/elements [nil {} {:loading? true}])]
    {:state (state-with-rows base rows vaults-extra)
     :rows-loaded? (and (not= ::absent rows) (boolean (seq rows)))}))

(def ^:private optimizer-path-gen
  (gen/one-of [(gen/elements ["/portfolio/optimize"
                              "/portfolio/optimize/new"])
               (gen/fmap #(str "/portfolio/optimize/scn_" %)
                         (gen/not-empty gen/string-alphanumeric))
               (gen/fmap #(str "/portfolio/optimize/scn_" % "/tear-sheet")
                         (gen/not-empty gen/string-alphanumeric))]))

(def ^:private non-optimizer-path-gen
  (gen/elements ["/portfolio" "/trade" "/vaults" "/portfolio/trader/0xabc" "/"]))

(defn- effect-count
  [effects effect]
  (count (filter #(= effect %) effects)))

(deftest vault-metadata-bootstrap-fetches-index-through-cache-only-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state rows-loaded?]} vault-state-gen]
                  (let [effects (common/vault-list-metadata-fetch-effects state)]
                    (and (zero? (effect-count effects uncached-vault-index-effect))
                         (if rows-loaded?
                           (= [] effects)
                           (= 1 (effect-count effects cached-vault-index-effect)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest optimizer-route-load-never-fetches-uncached-vault-index-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [state rows-loaded?]} vault-state-gen
                               [optimizer-route? path] (gen/one-of
                                                        [(gen/tuple (gen/return true) optimizer-path-gen)
                                                         (gen/tuple (gen/return false) non-optimizer-path-gen)])]
                  (let [effects (run-actions/load-portfolio-optimizer-route state path)
                        cached (effect-count effects cached-vault-index-effect)]
                    (and (zero? (effect-count effects uncached-vault-index-effect))
                         (= cached
                            (if (and optimizer-route? (not rows-loaded?)) 1 0))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
