(ns hyperopen.portfolio.optimizer.application.run-identity-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.run :as run-actions]
            [hyperopen.portfolio.optimizer.application.run-identity :as run-identity]
            [hyperopen.portfolio.optimizer.application.scenario-workflow :as scenario-workflow]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.view-model.workspace :as workspace-vm]))

(def ^:private scenario-id "scn_props")

(def ^:private input-gen
  (gen/hash-map
   :universe (gen/fmap (fn [ids] (vec (distinct ids)))
                       (gen/vector (gen/elements ["perp:BTC" "perp:ETH" "perp:SOL"]) 1 3))
   :objective-kind (gen/elements [:minimum-variance :max-sharpe])
   :max-asset-weight (gen/elements [0.5 1])
   :nav-usdc (gen/elements [1000 2000])))

(def ^:private px-text-gen
  (gen/fmap str (gen/choose 1 500)))

(def ^:private cost-context-gen
  (gen/hash-map
   :source (gen/elements [:live-orderbook :snapshot])
   :best-bid (gen/hash-map :px px-text-gen :sz px-text-gen)
   :best-ask (gen/hash-map :px px-text-gen :sz px-text-gen)
   :stale? gen/boolean))

(def ^:private volatile-gen
  (gen/hash-map
   :cost-contexts-by-id (gen/map (gen/elements ["perp:BTC" "perp:ETH" "perp:SOL"])
                                 cost-context-gen
                                 {:max-elements 3})
   :prices-by-id (gen/map (gen/elements ["perp:BTC" "perp:ETH"])
                          (gen/choose 1 100000)
                          {:max-elements 2})
   :freshness (gen/hash-map :as-of-ms (gen/choose 0 5000)
                            :age-ms (gen/choose 0 500)
                            :stale? gen/boolean)
   :frontier-points (gen/vector (gen/choose 0 50) 0 3)
   :as-of-ms (gen/choose 0 5000)))

(defn- optimizer-request
  [{:keys [universe objective-kind max-asset-weight nav-usdc]} volatile]
  (let [instruments (mapv (fn [id] {:instrument-id id}) universe)]
    {:scenario-id scenario-id
     :as-of-ms (:as-of-ms volatile)
     :requested-universe instruments
     :universe instruments
     :current-portfolio {:capital {:nav-usdc nav-usdc}}
     :return-model {:kind :historical-mean}
     :risk-model {:kind :diagonal-shrink}
     :objective {:kind objective-kind
                 :frontier-points (:frontier-points volatile)}
     :constraints {:max-asset-weight max-asset-weight}
     :execution-assumptions {:default-order-type :market
                             :fallback-slippage-bps 25
                             :fee-mode :taker
                             :cost-contexts-by-id (:cost-contexts-by-id volatile)
                             :prices-by-id (:prices-by-id volatile)}
     :history {:return-series-by-instrument (zipmap universe (repeat [0.01 0.02]))
               :freshness (:freshness volatile)}}))

(def ^:private signature-form-gen
  (gen/elements [:rebuilt :enriched-request-only :without-input-signature]))

(defn- signature-for
  [input volatile-at-run volatile-later form]
  (let [run-signature (run-identity/build-request-signature
                       (optimizer-request input volatile-at-run))]
    (case form
      :rebuilt
      (run-identity/build-request-signature (optimizer-request input volatile-later))

      :enriched-request-only
      (assoc run-signature :request (optimizer-request input volatile-later))

      :without-input-signature
      (-> (run-identity/build-request-signature (optimizer-request input volatile-later))
          (dissoc :input-signature)))))

(def ^:private completed-ctx-gen
  (gen/let [input input-gen
            readiness-input input-gen
            [v-run v-readiness v-late] (gen/vector volatile-gen 3)
            run-form signature-form-gen
            last-form signature-form-gen
            dirty? (gen/elements [false nil :absent])]
    {:input input
     :readiness-input readiness-input
     :ctx {:draft (if (= :absent dirty?) {} {:metadata {:dirty? dirty?}})
           :readiness {:request (optimizer-request readiness-input v-readiness)}
           :run-state {:status :succeeded
                       :run-id "run-1"
                       :request-signature (signature-for input v-run v-run run-form)}
           :running? false
           :last-successful-run {:request-signature (signature-for input v-run v-late last-form)
                                 :result {:status :solved
                                          :expected-return 0.1
                                          :volatility 0.2}
                                 :computed-at-ms 10}}}))

(defn- ctx->state
  [{:keys [draft run-state running? last-successful-run]}]
  {:portfolio {:optimizer (cond-> {:draft draft
                                   :run-state run-state
                                   :last-successful-run last-successful-run}
                            running? (assoc :optimization-progress {:status :running}))}})

(deftest completed-run-is-current-and-never-stale-under-any-readiness-drift-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [ctx]} completed-ctx-gen]
                  (let [state (ctx->state ctx)
                        readiness (:readiness ctx)]
                    (and (true? (boolean (run-identity/completed-run? ctx)))
                         (true? (boolean (run-identity/current-solved-run? ctx)))
                         (false? (boolean (run-identity/stale-run? ctx)))
                         (true? (boolean (workspace-vm/current-result? state readiness)))
                         (false? (boolean (workspace-vm/scenario-stale? state readiness)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private shown-address
  "0x1111111111111111111111111111111111111111")

(defn- made-for
  "`ctx` with a run that notes `run-account`, shown to `shown-address`."
  [ctx run-account]
  (let [note #(cond-> %
                (:request %) (assoc-in [:request :current-portfolio :address] run-account)
                (:input-signature %) (assoc-in [:input-signature :current-portfolio :address]
                                               run-account))]
    (-> ctx
        (assoc-in [:readiness :shown-address] shown-address)
        (update-in [:run-state :request-signature] note)
        (update-in [:last-successful-run :request-signature] note))))

(deftest completed-run-of-another-account-is-never-current-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [ctx]} completed-ctx-gen
                               run-account (gen/elements
                                            [shown-address
                                             "0x2222222222222222222222222222222222222222"
                                             nil])]
                  (let [ctx* (made-for ctx run-account)
                        state (ctx->state ctx*)
                        readiness (:readiness ctx*)
                        own? (= shown-address run-account)]
                    (and (= own? (boolean (run-identity/completed-run? ctx*)))
                         (= own? (boolean (run-identity/current-solved-run? ctx*)))
                         (= own? (not (run-identity/stale-run? ctx*)))
                         (= own? (not (run-identity/completed-for-other-account? ctx*)))
                         (= own? (boolean (workspace-vm/current-result? state readiness)))
                         (= own? (not (workspace-vm/scenario-stale? state readiness)))
                         (= own? (not (workspace-vm/other-accounts-result? state readiness)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest completed-run-requires-matching-optimizer-inputs-and-scenario-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[{:keys [ctx input]} other-input]
                               (gen/bind completed-ctx-gen
                                         (fn [completed]
                                           (gen/tuple (gen/return completed)
                                                      (gen/frequency [[1 (gen/return (:input completed))]
                                                                      [2 input-gen]]))))
                               v-other volatile-gen
                               other-form signature-form-gen
                               other-scenario? gen/boolean]
                  (let [other-signature (cond-> (signature-for other-input v-other v-other other-form)
                                          other-scenario? (assoc :scenario-id "scn_other"))
                        ctx* (assoc-in ctx [:last-successful-run :request-signature] other-signature)
                        same-run? (and (= input other-input) (not other-scenario?))]
                    (= same-run? (boolean (run-identity/completed-run? ctx*))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest completed-run-is-attachable-on-save-and-current-in-workspace-model-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [ctx]} completed-ctx-gen]
                  (let [state (ctx->state ctx)
                        last-run (:last-successful-run ctx)]
                    (with-redefs [setup-readiness/build-readiness (constantly (:readiness ctx))]
                      (let [model (workspace-vm/workspace-model
                                   state
                                   {:kind :optimize-scenario :scenario-id "draft"})]
                        (and (= last-run
                                (#'scenario-workflow/attachable-saved-run state (:draft ctx)))
                             (true? (:current-result? model))
                             (= (:request-signature last-run)
                                (get-in model [:last-successful-run :request-signature]))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private perturbed-ctx-gen
  (gen/let [{:keys [ctx]} completed-ctx-gen
            dirty? (gen/frequency [[3 (gen/return false)] [1 (gen/return true)] [1 (gen/return nil)]])
            running? (gen/frequency [[3 (gen/return false)] [1 (gen/return true)]])
            status (gen/frequency [[3 (gen/return :succeeded)]
                                   [1 (gen/elements [:failed :running :infeasible nil])]])
            result-status (gen/frequency [[3 (gen/return :solved)]
                                          [1 (gen/elements [:infeasible nil])]])
            drop-last-run? (gen/frequency [[5 (gen/return false)] [1 (gen/return true)]])
            other-input (gen/frequency [[3 (gen/return nil)] [1 input-gen]])
            v-other volatile-gen]
    (cond-> (-> ctx
                (assoc-in [:draft :metadata :dirty?] dirty?)
                (assoc :running? (or running? (= :running status)))
                (assoc-in [:run-state :status] status)
                (assoc-in [:last-successful-run :result :status] result-status))
      other-input (assoc-in [:run-state :request-signature]
                            (run-identity/build-request-signature
                             (optimizer-request other-input v-other)))
      drop-last-run? (assoc :last-successful-run nil))))

(deftest current-and-stale-verdicts-are-mutually-exclusive-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [ctx perturbed-ctx-gen]
                  (let [current? (boolean (run-identity/current-solved-run? ctx))
                        stale? (boolean (run-identity/stale-run? ctx))
                        completed? (boolean (run-identity/completed-run? ctx))
                        dirty? (true? (get-in ctx [:draft :metadata :dirty?]))]
                    (and (not (and current? stale?))
                         (or (not completed?) (and current? (not stale?)))
                         (or (not (or dirty? (:running? ctx))) (not current?))
                         (or (some? (:last-successful-run ctx)) (not stale?))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest workspace-view-model-verdicts-agree-with-run-identity-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [ctx perturbed-ctx-gen]
                  (let [state (ctx->state ctx)
                        readiness (:readiness ctx)]
                    (and (= (boolean (run-identity/current-solved-run? ctx))
                            (boolean (workspace-vm/current-result? state readiness)))
                         (= (boolean (run-identity/stale-run? ctx))
                            (boolean (workspace-vm/scenario-stale? state readiness)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- stale-draft-state
  [input]
  (let [lsr-request (optimizer-request (assoc input :universe ["perp:OLD"]) {})]
    {:portfolio
     {:optimizer
      {:draft {:universe (mapv (fn [id] {:instrument-id id}) (:universe input))
               :metadata {:dirty? false}}
       :run-state {:status :idle}
       :last-successful-run {:request-signature (run-identity/build-request-signature lsr-request)
                             :result {:status :solved}}}}}))

(defn- auto-recompute-with-request
  [state request]
  (with-redefs [setup-readiness/build-readiness (fn [_state]
                                                  {:runnable? true
                                                   :request request})]
    (run-actions/auto-recompute-stale-portfolio-optimizer-scenario state)))

(defn- apply-save-effects
  [state effects]
  (reduce (fn [state* [effect-type path value]]
            (if (= :effects/save effect-type)
              (assoc-in state* path value)
              state*))
          state
          effects))

(deftest stale-auto-recompute-fires-once-per-optimizer-input-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [input input-gen
                               next-input input-gen
                               [v-first v-drift v-next] (gen/vector volatile-gen 3)]
                  (let [state (stale-draft-state input)
                        first-effects (auto-recompute-with-request
                                       state
                                       (optimizer-request input v-first))
                        state* (apply-save-effects state first-effects)
                        drift-effects (auto-recompute-with-request
                                       state*
                                       (optimizer-request input v-drift))
                        next-effects (auto-recompute-with-request
                                      state*
                                      (optimizer-request next-input v-next))
                        fired? (fn [effects]
                                 (some #(= [:effects/run-portfolio-optimizer-pipeline] %) effects))]
                    (and (fired? first-effects)
                         (= [] drift-effects)
                         (= (not= input next-input)
                            (boolean (fired? next-effects)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
