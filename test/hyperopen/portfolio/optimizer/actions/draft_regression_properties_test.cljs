(ns hyperopen.portfolio.optimizer.actions.draft-regression-properties-test
  (:require [cljs.spec.alpha :as s]
            [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.common :as common]
            [hyperopen.portfolio.optimizer.actions.draft :as draft-actions]
            [hyperopen.schema.contracts.common :as contracts-common]
            [hyperopen.views.portfolio.optimize.instrument-overrides-panel :as overrides-panel]))

(def ^:private constraints-path
  [:portfolio :optimizer :draft :constraints])

(def ^:private universe-path
  [:portfolio :optimizer :draft :universe])

(def ^:private token-gen
  (gen/fmap str/join
            (gen/vector (gen/elements (seq "ABCXYZ0129@:")) 1 5)))

(def ^:private market-type-gen
  (gen/elements [:perp :spot :vault]))

(defn- instrument-id-for
  [market-type token]
  (str (name market-type) ":" token))

(def ^:private instrument-gen
  (gen/let [market-type market-type-gen
            token token-gen]
    {:instrument-id (instrument-id-for market-type token)
     :market-type market-type
     :coin token}))

(def ^:private universe-gen
  (gen/fmap (fn [instruments]
              (vec (vals (into {} (map (juxt :instrument-id identity)) instruments))))
            (gen/vector instrument-gen 0 5)))

(def ^:private weight-gen
  (gen/fmap #(/ % 100) (gen/choose 0 100)))

(def ^:private cap-entry-gen
  (gen/one-of [(gen/hash-map :max-weight weight-gen)
               (gen/hash-map :max-weight weight-gen :note gen/string-alphanumeric)]))

(defn- cap-map-gen
  [ids]
  (if (seq ids)
    (gen/one-of [(gen/return nil)
                 (gen/fmap #(into {} %)
                           (gen/vector (gen/tuple (gen/elements ids) cap-entry-gen) 0 4))])
    (gen/return nil)))

(def ^:private value-gen
  (gen/let [weight weight-gen
            form (gen/elements [:number :string :padded-string])]
    {:expected weight
     :input (case form
              :number weight
              :string (str weight)
              :padded-string (str " " weight " "))}))

(defn- pad-id
  [id padded?]
  (if padded? (str "  " id " ") id))

(def ^:private override-scenario-gen
  (gen/let [universe universe-gen
            extra instrument-gen
            pool-ids (gen/return (mapv :instrument-id (conj universe extra)))
            asset-overrides (cap-map-gen pool-ids)
            perp-leverage (cap-map-gen pool-ids)
            target (gen/elements (conj universe extra))
            padded? gen/boolean
            value value-gen]
    {:state (-> {}
                (assoc-in universe-path universe)
                (assoc-in constraints-path
                          (cond-> {:held-locks []}
                            asset-overrides (assoc :asset-overrides asset-overrides)
                            perp-leverage (assoc :perp-leverage perp-leverage))))
     :target-id (:instrument-id target)
     :raw-id (pad-id (:instrument-id target) padded?)
     :value value}))

(defn- save-many-args-valid?
  [path-values]
  (s/valid? ::contracts-common/save-many-args [path-values]))

(defn- apply-effect
  [state [effect-id & args]]
  (case effect-id
    :effects/save-many (let [[path-values] args]
                         (if (save-many-args-valid? path-values)
                           (reduce (fn [acc [path value]] (assoc-in acc path value))
                                   state
                                   path-values)
                           state))
    :effects/save (let [[path value] args]
                    (if (s/valid? ::contracts-common/save-args [path value])
                      (assoc-in state path value)
                      state))
    state))

(defn- apply-effects
  [state effects]
  (reduce apply-effect state effects))

(defn- every-save-many-path-keyword-only?
  [effects]
  (every? (fn [[effect-id & args]]
            (or (not= :effects/save-many effect-id)
                (save-many-args-valid? (first args))))
          effects))

(defn- cap-update-honoured?
  [state state* map-key target-id expected]
  (let [before (or (get-in state (conj constraints-path map-key)) {})
        after (get-in state* (conj constraints-path map-key))]
    (and (= expected (get-in after [target-id :max-weight]))
         (= (dissoc (get before target-id {}) :max-weight)
            (dissoc (get after target-id {}) :max-weight))
         (= (dissoc before target-id) (dissoc after target-id)))))

(deftest asset-max-weight-override-saves-keyword-paths-and-lands-in-state-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state target-id raw-id value]} override-scenario-gen]
                  (let [effects (draft-actions/set-portfolio-optimizer-asset-override
                                 state :max-weight raw-id (:input value))
                        state* (apply-effects state effects)]
                    (and (seq effects)
                         (every-save-many-path-keyword-only? effects)
                         (cap-update-honoured? state state* :asset-overrides
                                               target-id (:expected value))
                         (= (get-in state (conj constraints-path :perp-leverage))
                            (get-in state* (conj constraints-path :perp-leverage)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest perp-max-weight-override-saves-keyword-paths-and-lands-in-state-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state target-id raw-id value]} override-scenario-gen]
                  (let [effects (draft-actions/set-portfolio-optimizer-asset-override
                                 state :perp-max-weight raw-id (:input value))
                        state* (apply-effects state effects)
                        target-resolves-to-perp? (= :perp (common/instrument-market-type
                                                           state target-id))]
                    (and (every-save-many-path-keyword-only? effects)
                         (if target-resolves-to-perp?
                           (and (seq effects)
                                (cap-update-honoured? state state* :perp-leverage
                                                      target-id (:expected value))
                                (= (get-in state (conj constraints-path :asset-overrides))
                                   (get-in state* (conj constraints-path :asset-overrides))))
                           (= [] effects))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private action-handlers
  {:actions/set-portfolio-optimizer-instrument-filter
   draft-actions/set-portfolio-optimizer-instrument-filter
   :actions/set-portfolio-optimizer-asset-override
   draft-actions/set-portfolio-optimizer-asset-override})

(defn- interpolate-event
  [event action]
  (mapv (fn [arg]
          (cond
            (= [:event.target/checked] arg) (:checked event)
            (= [:event.target/value] arg) (:value event)
            :else arg))
        action))

(defn- control-nodes
  [node]
  (cond
    (and (vector? node) (= :input (first node)) (map? (second node)))
    [(second node)]

    (sequential? node)
    (mapcat control-nodes node)

    :else
    []))

(defn- control-action
  [attrs]
  (first (or (get-in attrs [:on :change])
             (get-in attrs [:on :input]))))

(defn- dispatch-control
  [state attrs event]
  (let [[action-id & args] (interpolate-event event (control-action attrs))
        handler (get action-handlers action-id)]
    (apply-effects state (apply handler state args))))

(defn- control-outcome-matches-event?
  [state* attrs event]
  (let [[action-id key-arg id] (control-action attrs)
        constraints (get-in state* constraints-path)]
    (case [action-id key-arg]
      [:actions/set-portfolio-optimizer-instrument-filter :allowlist]
      (= (:checked event) (boolean (some #{id} (:allowlist constraints))))

      [:actions/set-portfolio-optimizer-instrument-filter :blocklist]
      (= (:checked event) (boolean (some #{id} (:blocklist constraints))))

      [:actions/set-portfolio-optimizer-asset-override :held-lock?]
      (= (:checked event) (boolean (some #{id} (:held-locks constraints))))

      [:actions/set-portfolio-optimizer-asset-override :max-weight]
      (= (:expected-weight event) (get-in constraints [:asset-overrides id :max-weight]))

      [:actions/set-portfolio-optimizer-asset-override :perp-max-weight]
      (= (:expected-weight event) (get-in constraints [:perp-leverage id :max-weight]))

      false)))

(def ^:private panel-scenario-gen
  (gen/let [universe (gen/such-that seq universe-gen)
            ids (gen/return (mapv :instrument-id universe))
            allowlist (gen/fmap vec (gen/set (gen/elements ids)))
            blocklist (gen/fmap vec (gen/set (gen/elements ids)))
            held-locks (gen/fmap vec (gen/set (gen/elements ids)))
            asset-overrides (cap-map-gen ids)
            control-index gen/nat
            checked gen/boolean
            weight weight-gen]
    {:draft {:universe universe
             :constraints (cond-> {:allowlist allowlist
                                   :blocklist blocklist
                                   :held-locks held-locks}
                            asset-overrides (assoc :asset-overrides asset-overrides))}
     :control-index control-index
     :event {:checked checked
             :value (str weight)
             :expected-weight weight}}))

(deftest override-panel-controls-round-trip-their-event-into-draft-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [draft control-index event]} panel-scenario-gen]
                  (let [controls (vec (filter control-action
                                              (control-nodes
                                               (overrides-panel/instrument-overrides-panel draft))))
                        attrs (nth controls (mod control-index (count controls)))
                        state (assoc-in {} [:portfolio :optimizer :draft] draft)
                        state* (dispatch-control state attrs event)]
                    (control-outcome-matches-event? state* attrs event))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
