(ns hyperopen.portfolio.optimizer.actions.execution-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.draft :as draft-actions]
            [hyperopen.portfolio.optimizer.actions.execution :as exec-actions]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.application.view-model.execution :as execution-vm]
            [hyperopen.portfolio.optimizer.application.view-model.execution-reconcile :as reconcile]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.views.portfolio.optimize.execution-tab :as execution-tab-view]))

(def ^:private phase-path
  [:portfolio :optimizer :execution-modal :phase])

(def ^:private modal-error-path
  [:portfolio :optimizer :execution-modal :error])

(def ^:private solved-run-signature
  {:scenario-id "draft-1" :input-signature "sig-current"})

(def ^:private ready-row
  {:row-id "perp:BTC"
   :instrument-id "perp:BTC"
   :status :ready
   :side :buy
   :instrument-type :perp
   :delta-notional-usd 30000
   :intent {:kind :perp-order :side :buy :quantity 0.25 :order-type :market}})

(def ^:private ready-plan
  {:scenario-id "draft-1"
   :status :ready
   :execution-disabled? false
   :summary {:ready-count 1}
   :rows [ready-row]})

(def ^:private stored-preview
  {:summary {:estimated-fees-usd nil :estimated-slippage-usd nil}
   :rows [{:instrument-id "perp:BTC"
           :instrument-type :perp
           :status :ready
           :side :buy
           :quantity 0.25
           :delta-notional-usd 1000}]})

(def ^:private draft-edits
  {:max-asset-weight #(draft-actions/set-portfolio-optimizer-constraint % :max-asset-weight "0.3")
   :objective #(draft-actions/set-portfolio-optimizer-objective-kind % :max-sharpe)
   :blocklist #(draft-actions/set-portfolio-optimizer-instrument-filter % :blocklist "perp:ETH" true)
   :risk-model #(draft-actions/set-portfolio-optimizer-risk-model-kind % :sample-covariance)})

(defn- apply-effect
  [state [effect-id & args]]
  (case effect-id
    :effects/save-many (reduce (fn [acc [path value]] (assoc-in acc path value))
                               state
                               (first args))
    :effects/save (assoc-in state (first args) (second args))
    state))

(defn- apply-draft-edits
  [state edit-keys]
  (reduce (fn [acc edit-key]
            (reduce apply-effect acc ((get draft-edits edit-key) acc)))
          state
          edit-keys))

(def ^:private run-scenario-gen
  (gen/hash-map :initial-dirty? gen/boolean
                :edits (gen/vector (gen/elements (keys draft-edits)) 0 2)
                :run-status (gen/elements [:succeeded :succeeded :failed :idle nil])
                :run-scenario-id (gen/elements ["draft-1" "draft-1" "draft-2"])
                :run-input-signature (gen/elements ["sig-current" "sig-current" "sig-old"])
                :running? (gen/frequency [[5 (gen/return false)] [1 (gen/return true)]])
                :solved? (gen/frequency [[5 (gen/return true)] [1 (gen/return false)]])))

(defn- scenario-state
  [{:keys [initial-dirty? edits run-status run-scenario-id run-input-signature running? solved?]}]
  (-> {:wallet {:agent {:status :ready}}
       :portfolio
       {:optimizer
        {:draft {:id "draft-1"
                 :metadata {:dirty? initial-dirty?}
                 :execution-assumptions {:default-order-type :market}}
         :run-state (when run-status
                      {:status run-status
                       :request-signature {:scenario-id run-scenario-id
                                           :input-signature run-input-signature}})
         :optimization-progress {:status (if running? :running :idle)}
         :last-successful-run
         (fixtures/sample-last-successful-run
          {:request-signature solved-run-signature
           :result (if solved?
                     {:rebalance-preview stored-preview}
                     {:status :infeasible})})
         :execution-modal {:open? true
                           :phase :staged
                           :submitting? false
                           :plan ready-plan
                           :default-order-type :market
                           :overrides {}
                           :params {}}}}}
      (apply-draft-edits edits)))

(defn- expected-stale?
  [{:keys [initial-dirty? edits run-status run-scenario-id run-input-signature running? solved?]}]
  (let [dirty? (or initial-dirty? (boolean (seq edits)))
        completed? (and (= :succeeded run-status)
                        (not running?)
                        (not dirty?)
                        (= "draft-1" run-scenario-id)
                        (= "sig-current" run-input-signature))]
    (and solved? (not completed?))))

(deftest arming-is-refused-exactly-when-recommendation-is-stale-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [scenario run-scenario-gen
                               phase (gen/elements [:armed "armed" :staged "staged"])]
                  (let [state (scenario-state scenario)
                        stale? (expected-stale? scenario)
                        arm? (contains? #{:armed "armed"} phase)
                        effects (exec-actions/set-portfolio-optimizer-execution-phase state phase)
                        armed-saved? (boolean (some #{[:effects/save phase-path :armed]} effects))
                        error-saved (some (fn [[effect-id path value]]
                                            (when (and (= :effects/save effect-id)
                                                       (= modal-error-path path))
                                              value))
                                          effects)]
                    (and (= armed-saved? (and arm? (not stale?)))
                         (if (and arm? stale?)
                           (string? error-saved)
                           (nil? error-saved))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest confirm-never-releases-orders-for-a-stale-recommendation-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [scenario run-scenario-gen]
                  (let [effects (exec-actions/confirm-portfolio-optimizer-execution
                                 (assoc-in (scenario-state scenario) phase-path :armed))
                        executes? (boolean (some #(= :effects/execute-portfolio-optimizer-plan (first %))
                                                 effects))]
                    (= executes? (not (expected-stale? scenario))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest tab-entry-stages-a-stale-recommendation-as-disabled-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [scenario run-scenario-gen]
                  (let [plan (get-in (exec-actions/open-portfolio-optimizer-execution
                                      (scenario-state scenario))
                                     [0 2 :plan])
                        stale? (expected-stale? scenario)]
                    (if (:solved? scenario)
                      (and (= (:rows stored-preview)
                              (mapv #(select-keys % (keys (first (:rows stored-preview))))
                                    (:rows plan)))
                           (= stale? (true? (:execution-disabled? plan)))
                           (= stale? (= :stale-recommendation (:disabled-reason plan))))
                      (nil? plan)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- find-by-data-role
  [node data-role]
  (cond
    (and (vector? node) (map? (second node)) (= data-role (:data-role (second node))))
    node

    (sequential? node)
    (some #(find-by-data-role % data-role) node)

    :else
    nil))

(defn- button-live?
  [view data-role action]
  (let [[_ attrs] (find-by-data-role view data-role)]
    (and (some? attrs)
         (not (:disabled attrs))
         (= [action] (get-in attrs [:on :click])))))

(defn- arm-button-live?
  [view]
  (button-live? view "portfolio-optimizer-execution-arm"
                [:actions/set-portfolio-optimizer-execution-phase :armed]))

(defn- arm-button-title
  [view]
  (:title (second (find-by-data-role view "portfolio-optimizer-execution-arm"))))

(defn- stale-notice-text
  [view]
  (last (find-by-data-role view "portfolio-optimizer-execution-stale")))

(deftest execution-tab-disables-arm-for-a-stale-recommendation-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [scenario run-scenario-gen]
                  (let [state (scenario-state scenario)
                        model (execution-vm/execution-tab-model state)
                        staged-view (execution-tab-view/execution-tab state)
                        stale? (expected-stale? scenario)]
                    (cond
                      stale? (and (true? (:arm-disabled? model))
                                  (true? (:stale? model))
                                  (true? (:confirm-disabled? model))
                                  (not (arm-button-live? staged-view))
                                  (= exec-actions/stale-recommendation-message
                                     (arm-button-title staged-view))
                                  (= exec-actions/stale-recommendation-message
                                     (stale-notice-text staged-view)))
                      (:solved? scenario) (and (false? (:arm-disabled? model))
                                               (false? (:stale? model))
                                               (false? (:confirm-disabled? model))
                                               (arm-button-live? staged-view)
                                               (nil? (arm-button-title staged-view))
                                               (nil? (stale-notice-text staged-view)))
                      :else true))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private oid-number-gen
  (gen/choose 1 4))

(def ^:private oid-gen
  (gen/let [n oid-number-gen
            as-string? gen/boolean]
    (if as-string? (str n) n)))

(def ^:private any-ledger-row-kind-gen
  (gen/frequency [[6 (gen/return :resting)]
                  [1 (gen/return :resting-without-oid)]
                  [2 (gen/elements [:submitted :failed :blocked :ready])]]))

(def ^:private accepted-ledger-row-kind-gen
  (gen/frequency [[3 (gen/return :resting)]
                  [1 (gen/return :submitted)]]))

(defn- ledger-row-gen
  [kind-gen]
  (gen/let [index gen/nat
            kind kind-gen
            oid oid-gen]
    (let [base {:row-id (str "perp:R" index)
                :instrument-id (str "perp:R" index)
                :coin (str "R" index)
                :side :buy
                :price 100
                :quantity 1
                :delta-notional-usd 100}]
      (case kind
        :resting (assoc base :status :resting
                        :response {:status "ok"
                                   :response {:data {:statuses [{:resting {:oid oid}}]}}})
        :resting-without-oid (assoc base :status :resting
                                    :response {:status "ok"
                                               :response {:data {:statuses [{:filled {:totalSz "1"}}]}}})
        (assoc base :status kind
               :response {:status "ok"
                          :response {:data {:statuses [{:resting {:oid oid}}]}}})))))

(def ^:private fill-gen
  (gen/let [oid oid-gen
            px (gen/one-of [(gen/fmap str (gen/choose 90 110))
                            (gen/choose 90 110)
                            (gen/return nil)])
            sz (gen/one-of [(gen/fmap str (gen/choose 1 5))
                            (gen/choose 1 5)])]
    (cond-> {:oid oid :coin "R0" :sz sz}
      (some? px) (assoc :px px))))

(def ^:private open-order-gen
  (gen/let [oid oid-gen
            nested? gen/boolean]
    (if nested?
      {:order {:oid oid :coin "R0"}}
      {:oid oid :coin "R0"})))

(def ^:private live-feeds-gen
  (gen/hash-map :fills (gen/vector fill-gen 0 4)
                :open-orders (gen/vector open-order-gen 0 3)
                :hydrated? gen/boolean))

(defn- feeds-state
  [{:keys [fills open-orders hydrated?]}]
  {:orders {:fills fills
            :open-orders open-orders
            :open-orders-hydrated? hydrated?}})

(defn- ledger-row-oid
  [row]
  (when (= :resting (:status row))
    (some-> (get-in row [:response :response :data :statuses 0 :resting :oid]) str)))

(defn- number-value
  [v]
  (cond
    (number? v) v
    (string? v) (js/parseFloat v)
    :else nil))

(defn- volume-weighted-fill
  [fills]
  (let [priced (keep (fn [{:keys [px sz]}]
                       (let [px* (number-value px)
                             sz* (number-value sz)]
                         (when (and (some? px*) (pos? sz*)) [px* sz*])))
                     fills)
        total-size (reduce + 0 (map second priced))]
    (when (pos? total-size)
      {:avg-px (/ (reduce + 0 (map (fn [[px sz]] (* px sz)) priced)) total-size)
       :filled-qty total-size})))

(defn- expected-reconciliation
  [{:keys [fills open-orders hydrated?]} row]
  (let [oid (ledger-row-oid row)
        open-known? (or hydrated? (seq open-orders))
        open-set (into #{} (map #(str (or (:oid %) (get-in % [:order :oid])))) open-orders)
        own-fills (filter #(= oid (str (:oid %))) fills)
        vwap (volume-weighted-fill own-fills)]
    (cond
      (nil? oid) {:status (:status row)}
      (and open-known? (contains? open-set oid)) (cond-> {:status :resting}
                                                    vwap (assoc :reconciled :partial :vwap vwap))
      (seq own-fills) (cond-> {:status :submitted :reconciled :filled}
                        vwap (assoc :vwap vwap))
      :else {:status (:status row)})))

(defn- expected-row-status
  [feeds row]
  (:status (expected-reconciliation feeds row)))

(defn- approx=
  [a b]
  (and (number? a) (number? b) (< (js/Math.abs (- a b)) 1e-9)))

(defn- realized-matches-vwap?
  [row realized vwap]
  (if vwap
    (let [expected (execution/realized-from-avg row (:avg-px vwap) (:filled-qty vwap))]
      (and (map? realized)
           (= (set (keys expected)) (set (keys realized)))
           (every? (fn [[k v]] (approx= v (get realized k))) expected)))
    (nil? realized)))

(defn- reconciled-row-consistent?
  [feeds row row*]
  (let [{:keys [status reconciled vwap]} (expected-reconciliation feeds row)]
    (and (= status (:status row*))
         (= reconciled (:reconciled row*))
         (realized-matches-vwap? row (:realized row*) vwap)
         (= (dissoc row :status) (dissoc row* :status :realized :reconciled)))))

(deftest resting-rows-reflect-live-fills-from-the-own-account-feeds-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows (gen/vector (ledger-row-gen any-ledger-row-kind-gen) 0 5)
                               feeds live-feeds-gen]
                  (let [state (feeds-state feeds)
                        rows* (reconcile/reconcile-rows state rows)]
                    (and (= (count rows) (count rows*))
                         (every? true? (map #(reconciled-row-consistent? feeds %1 %2) rows rows*))
                         (= rows* (reconcile/reconcile-rows state rows*))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest execution-view-model-latest-attempt-reflects-live-fills-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [rows (gen/vector (ledger-row-gen accepted-ledger-row-kind-gen) 1 4)
                               feeds live-feeds-gen]
                  (let [state (merge (feeds-state feeds)
                                     {:portfolio
                                      {:optimizer
                                       {:execution {:status :resting
                                                    :history [{:rows rows :status :resting}]}
                                        :execution-modal {:open? true
                                                          :phase :staged
                                                          :plan {:scenario-id "draft-1"
                                                                 :status :resting
                                                                 :summary {:ready-count 0}
                                                                 :rows rows}}}}})
                        model (execution-vm/execution-tab-model state)
                        expected-statuses (mapv #(expected-row-status feeds %) rows)]
                    (and (= expected-statuses
                            (mapv :status (get-in model [:latest-attempt :rows])))
                         (= (if (some #{:resting} expected-statuses) :resting :executed)
                            (get-in model [:latest-attempt :status]))
                         (= (frequencies expected-statuses)
                            (frequencies (map :status (:rows model))))
                         (= (if (some #{:resting} expected-statuses) :resting :done)
                            (:phase model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private in-flight-source-gen
  (gen/elements [:run-attempt :staged-plan]))

(defn- in-flight-state
  [feeds source rows]
  (merge (feeds-state feeds)
         {:portfolio
          {:optimizer
           (case source
             :run-attempt {:execution {:status :running
                                       :run-attempt {:rows rows}}
                           :execution-modal {:open? true
                                             :phase :armed
                                             :submitting? true
                                             :plan {:scenario-id "draft-1"
                                                    :status :ready
                                                    :summary {:ready-count (count rows)}
                                                    :rows []}}}
             :staged-plan {:execution-modal {:open? true
                                             :phase :staged
                                             :submitting? false
                                             :plan {:scenario-id "draft-1"
                                                    :status :ready
                                                    :summary {:ready-count 0}
                                                    :rows rows}}})}}))

(defn- distinct-row-ids
  [rows]
  (vec (vals (into {} (map (juxt :row-id identity)) rows))))

(deftest execution-view-model-display-rows-reflect-live-fills-before-a-run-settles-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [rows (gen/fmap distinct-row-ids
                                              (gen/vector (ledger-row-gen any-ledger-row-kind-gen) 1 4))
                               feeds live-feeds-gen
                               source in-flight-source-gen]
                  (let [model (execution-vm/execution-tab-model (in-flight-state feeds source rows))
                        by-row-id (into {} (map (juxt :row-id identity)) (:rows model))]
                    (and (= (count rows) (count (:rows model)))
                         (every? (fn [row]
                                   (let [row* (get by-row-id (:row-id row))
                                         {:keys [status reconciled vwap]} (expected-reconciliation feeds row)]
                                     (and (= status (:status row*))
                                          (= reconciled (:reconciled row*))
                                          (realized-matches-vwap? row (:realized row*) vwap))))
                                 rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
