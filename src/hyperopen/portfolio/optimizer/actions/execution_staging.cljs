(ns hyperopen.portfolio.optimizer.actions.execution-staging
  "Works out the orders of the current recommendation, or finds the run in which they
  were sent already."
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.portfolio.optimizer.actions.common :as common]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.application.execution-account :as execution-account]
            [hyperopen.portfolio.optimizer.application.execution-holdings :as execution-holdings]
            [hyperopen.portfolio.optimizer.application.execution-sent :as execution-sent]
            [hyperopen.portfolio.optimizer.application.rebalance-preview :as rebalance-preview]
            [hyperopen.portfolio.optimizer.application.run-identity :as run-identity]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.coercion :as coercion]
            [hyperopen.portfolio.optimizer.contracts :as contracts]))

(def stale-recommendation-message
  "Inputs changed since this recommendation was computed — re-run the optimizer before executing.")

(defn- optimizer-running?
  [state]
  (or (= :running (get-in state contracts/run-state-status-path))
      (= :running (get-in state contracts/optimization-progress-status-path))))

(defn stale-recommendation?
  "True when there IS a solved run but the current draft/readiness no longer matches it
  (universe / constraints / objective / model edited since the solve), so the staged plan
  is computed from inputs the trader has since moved off. Mirrors the Recommendation tab's
  `:stale?` signal but enforced in the execution gates, where a stale plan would otherwise
  release live orders. Short-circuits on `solved-run?` so a hand-built plan with no retained
  run (and the cheap pre-submit toggles) never pays for `build-readiness`."
  [state]
  (let [last-successful-run (get-in state contracts/last-successful-run-path)]
    (and (run-identity/solved-run? last-successful-run)
         (run-identity/stale-run?
          {:draft (get-in state contracts/draft-path)
           :readiness (setup-readiness/build-readiness state)
           :run-state (get-in state contracts/run-state-path)
           :running? (optimizer-running? state)
           :last-successful-run last-successful-run}))))

(defn sent-ledger
  "The run in which the traded account sent the orders of the current recommendation, or
  nil."
  [state]
  (execution-sent/ledger-of
   state
   (get-in state (conj contracts/last-successful-run-path :computed-at-ms))))

(defn- recommended-plan
  "The orders of the current recommendation, or nil when there is no solved run with a
  rebalance preview. Every order notes the size that was held when it was worked out.

  `exit-instrument-ids` (a set, usually the modal's) are the trader's per-staging
  \"sell this held-out asset to zero\" marks: when the set is PROVIDED (even empty —
  the toggle-off path must return the plan to the run's own preview) the preview is
  re-derived from the STORED run request (the source the stored preview was built
  from, cost contexts included) with those instruments treated as explicit exits —
  never from the live draft, whose divergence is the stale gate's concern, and never
  by mutating the request, so the input-signature stays untouched."
  [state exit-instrument-ids]
  (let [readiness (setup-readiness/build-readiness state)
        last-successful-run
        (rebalance-preview/last-successful-run-with-rebalance-preview
         (:request readiness)
         (get-in state contracts/last-successful-run-path))
        stored-request (get-in last-successful-run [:request-signature :request])
        last-successful-run
        (if (and (map? last-successful-run) (some? exit-instrument-ids))
          (update last-successful-run
                  :result
                  #(rebalance-preview/result-with-refreshed-rebalance-preview
                    stored-request
                    %
                    {:exit-instrument-ids exit-instrument-ids}))
          last-successful-run)
        result (:result last-successful-run)
        preview (:rebalance-preview result)]
    (when (and (= :solved (:status result))
               (map? preview))
      (-> (execution/build-execution-plan
           {:scenario-id (common/current-scenario-id state)
            :rebalance-preview preview
            :execution-assumptions (get-in state
                                           contracts/draft-execution-assumptions-path)
            :mutations-blocked-message
            (account-context/mutations-blocked-message state)})
          (assoc :account-address (execution-account/sized-for state last-successful-run)
                 :computed-at-ms (:computed-at-ms last-successful-run))
          (execution-holdings/with-held-sizes (:current-portfolio stored-request))))))

(defn staged-plan
  "The orders of the current recommendation as a plan that can still be sent, or nil.

  The entry gates on currency, not merely `solved?`: a stale recommendation (inputs edited
  since the solve) stages a plan flagged `:execution-disabled? :stale-recommendation`, so the
  trader sees what WOULD trade but can't arm or commit until the optimizer is re-run. A
  read-only (spectate) block takes precedence — it is the harder restriction and its message
  wins."
  ([state]
   (staged-plan state nil))
  ([state exit-instrument-ids]
   (when-let [plan (recommended-plan state exit-instrument-ids)]
     (if (and (not (:execution-disabled? plan))
              (stale-recommendation? state))
       (assoc plan
              :execution-disabled? true
              :disabled-reason :stale-recommendation
              :disabled-message stale-recommendation-message)
       plan))))

(defn- requested-universe-ids
  [last-successful-run]
  (into #{}
        (keep #(coercion/non-blank-text (:instrument-id %)))
        (get-in last-successful-run [:request-signature :request :requested-universe])))

(defn- auto-exit-candidate-ids
  "Held PERP positions the trader REMOVED from the allocation — the rows the auto-exit
  preference stages closing orders for (a long sells, a short buys back, both via the
  target-0 path). Two excluded groups are never auto-closed and stay held-by-default:
  spot holdings (an excluded asset class), and assets the trader REQUESTED but the
  engine dropped (present in the stored request's :requested-universe with no result
  target — missing history, calendar exclusion, ...): the trader wanted those
  allocated, so closing them on a data failure would trade against intent. Both remain
  manually closable per row."
  [last-successful-run plan]
  (let [requested (requested-universe-ids last-successful-run)]
    (into #{}
          (comp (filter #(= :skipped (:status %)))
                (filter #(= :excluded-from-optimization (:reason %)))
                (filter #(= :perp (:instrument-type %)))
                (keep #(coercion/non-blank-text (:instrument-id %)))
                (remove requested))
          (:rows plan))))

(defn- with-auto-exits
  "{:plan :exits}: the plan that `build` makes with the closing orders of `auto-exit?`."
  [state build auto-exit?]
  (let [base-plan (build state #{})
        exits (if (and (map? base-plan) auto-exit?)
                (auto-exit-candidate-ids
                 (get-in state contracts/last-successful-run-path)
                 base-plan)
                #{})]
    {:exits exits
     :plan (if (seq exits)
             (build state exits)
             base-plan)}))

(defn staging
  "{:plan :exits} to stage now."
  [state auto-exit?]
  (with-auto-exits state staged-plan auto-exit?))

(defn sent-staging
  "{:plan :exits} of a recommendation that was sent. Going on from its run needs no
  current recommendation, so the plan is not marked as out of date."
  [state auto-exit?]
  (with-auto-exits state recommended-plan auto-exit?))
