(ns hyperopen.portfolio.optimizer.actions.execution
  (:require [hyperopen.account.guarded-effects :as guarded-effects]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.margin-rec.state :as margin-rec-state]
            [hyperopen.platform :as platform]
            [hyperopen.portfolio.optimizer.actions.execution-staging :as staging]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.application.execution-account :as execution-account]
            [hyperopen.portfolio.optimizer.application.execution-amend :as execution-amend]
            [hyperopen.portfolio.optimizer.application.execution-open-orders :as open-orders]
            [hyperopen.portfolio.optimizer.application.execution-refusal :as execution-refusal]
            [hyperopen.portfolio.optimizer.application.execution-sent :as execution-sent]
            [hyperopen.portfolio.optimizer.application.execution-workflow :as execution-workflow]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.defaults :as optimizer-defaults]
            [hyperopen.trading-settings :as trading-settings]))

(def stale-recommendation-message staging/stale-recommendation-message)
(def stale-recommendation? staging/stale-recommendation?)

(defn- new-plan-refusal
  "Why the staged `plan` is not sent now, or nil. Its recommendation must hold."
  [state plan]
  (execution-refusal/new-orders
   state
   {:plan plan
    :stale-message (when (stale-recommendation? state)
                     stale-recommendation-message)}))

(defn- run-status
  [state]
  (or (get-in state (conj contracts/execution-path :status)) :idle))

(defn- run-under-way?
  [state]
  (= :submitting (run-status state)))

(defn- refuse
  [message]
  [[:effects/save contracts/execution-modal-error-path message]])

(def ^:private phase-path (conj contracts/execution-modal-path :phase))
(def ^:private default-order-type-path
  (conj contracts/execution-modal-path :default-order-type))
(def ^:private overrides-path (conj contracts/execution-modal-path :overrides))
(def ^:private params-path (conj contracts/execution-modal-path :params))
(def ^:private open-row-path (conj contracts/execution-modal-path :open-row))
(def ^:private order-filter-path (conj contracts/execution-modal-path :order-filter))

(def ^:private show-tab
  [[:effects/save contracts/ui-results-tab-path :execution]
   [:effects/replace-shareable-route-query]])

(defn- opened-modal
  [{:keys [exits plan]} error]
  [:effects/save
   contracts/execution-modal-path
   (assoc (optimizer-defaults/default-execution-modal-state)
          :open? true
          :exit-instrument-ids exits
          :plan plan
          :error error)])

(defn open-portfolio-optimizer-execution
  "Stages the current rebalance into an execution plan and switches the scenario
  surface to the Execution tab. Always switches the tab (so the entry point is
  discoverable even with no solved run, which renders an empty state); the plan is
  rebuilt as a fresh snapshot on every entry.

  The orders of a recommendation are planned only until they were sent. After that the
  tab shows the run that sent them, with what can still be done about it, and new orders
  need a new recommendation. A run that is under way stays on screen as it is.

  When the persisted auto-exit preference is on (the default), held perp positions the
  trader removed from the allocation are pre-staged as closing orders: the modal's
  exit set is seeded with the candidates and the plan is re-derived with them, so the
  realized portfolio matches the allocation the optimizer actually produced. The
  per-row revert and the surface toggle both remain available.

  The plan is ALWAYS re-derived through the exits arity, even for an empty exit set:
  that arity rebuilds the rebalance preview from the stored run request, so a run
  restored from autosave or a saved scenario — whose frozen preview may predate a cost
  fix, e.g. the worker preview that charged no maker fee — is re-costed on entry
  instead of quoting a stale estimate."
  [state]
  (let [auto-exit? (trading-settings/optimizer-auto-exit-excluded? state)
        ledger (staging/sent-ledger state)]
    (cond
      (run-under-way? state)
      show-tab

      (some? ledger)
      (into [(opened-modal (staging/sent-staging state auto-exit?)
                           (execution-workflow/failure-message ledger))
             [:effects/save contracts/execution-path
              (execution-workflow/finished-run-state [ledger])]
             [:effects/refresh-portfolio-optimizer-open-orders]]
            show-tab)

      :else
      (into [(opened-modal (staging/staging state auto-exit?) nil)
             [:effects/save contracts/execution-path (optimizer-defaults/default-execution-state)]
             [:effects/refresh-portfolio-optimizer-open-orders]
             [:effects/refresh-portfolio-optimizer-rebalance-slippage-snapshots]]
            show-tab))))

(defn set-portfolio-optimizer-execution-phase
  "Pre-submit phase toggle: :armed asks for a second confirm, :staged returns to the
  default order-type selector. Clears any stale confirm-time error. Arming a stale
  recommendation is refused (the surface stays :staged with a re-run prompt) so a plan
  computed from since-edited inputs can never reach the live-commit button. So is
  arming whatever else confirm would refuse to send. A plan that was sent can't be
  armed again."
  [state phase]
  (let [arm? (= :armed (keyword phase))
        refusal (when arm?
                  (new-plan-refusal
                   state
                   (get-in state (conj contracts/execution-modal-path :plan))))]
    (if (and arm? (not= :idle (run-status state)))
      []
      [[:effects/save phase-path (if (and arm? (nil? refusal)) :armed :staged)]
       [:effects/save contracts/execution-modal-error-path refusal]])))

(defn set-portfolio-optimizer-execution-default-order-type
  [_state order-type]
  [[:effects/save default-order-type-path (keyword order-type)]])

(defn set-portfolio-optimizer-execution-row-order-type
  "Overrides one order's type. The :recommended sentinel clears the override so the
  row falls back to the algorithm-recommended type."
  [state row-id order-type]
  (let [overrides (or (get-in state overrides-path) {})
        order-type* (keyword order-type)]
    [[:effects/save
      overrides-path
      (if (= :recommended order-type*)
        (dissoc overrides row-id)
        (assoc overrides row-id order-type*))]]))

(defn toggle-portfolio-optimizer-execution-row
  "Expands/collapses one order's inline type editor (single-open accordion)."
  [state row-id]
  (let [open-row (get-in state open-row-path)]
    [[:effects/save open-row-path (when (not= open-row row-id) row-id)]]))

(defn set-portfolio-optimizer-execution-row-param
  [state row-id param-key value]
  (let [params (or (get-in state params-path) {})]
    [[:effects/save
      params-path
      (assoc-in params [row-id (keyword param-key)] value)]]))

(defn set-portfolio-optimizer-execution-order-filter
  "Sets the order-list filter (:all / :working / :filled)."
  [_state order-filter]
  [[:effects/save order-filter-path (keyword order-filter)]])

(def ^:private exit-instrument-ids-path
  (conj contracts/execution-modal-path :exit-instrument-ids))

(defn restage-portfolio-optimizer-execution-plan
  "Rebuilds the staged plan in place from the CURRENT run, keeping every staging choice
  (exit set, order-type default, per-row overrides/params, open row, filter).

  The snapshot-refresh effect dispatches this when fresher order-book data lands: the
  modal holds a plan SNAPSHOT taken at tab entry, so without a restage the surface keeps
  quoting costs estimated before the books arrived — flat fallback bps, which also make
  TWAP project identically to Market. The estimate a trader reads must be the freshest
  one the app has.

  No-ops unless the surface is still pre-commit and idle: an armed, submitting, or
  post-run plan must never change under the trader's hands, nor does one come back
  whose orders were sent. The choices made for another account's plan never pass to a
  plan for the account shown."
  [state]
  (let [modal (get-in state contracts/execution-modal-path)]
    (if (or (not (:open? modal))
            (not (map? (:plan modal)))
            (:submitting? modal)
            (not= :idle (run-status state))
            (not= :staged (:phase modal))
            (some? (staging/sent-ledger state))
            (execution-account/not-shown? state (:plan modal)))
      []
      (if-let [plan (staging/staged-plan state (or (get-in state exit-instrument-ids-path) #{}))]
        [[:effects/save (conj contracts/execution-modal-path :plan) plan]]
        []))))

(defn set-portfolio-optimizer-execution-exit
  "Marks (exit? true) or unmarks (exit? false) held instruments the allocator excluded
  as explicit sell-to-zero exits for THIS staged execution, then re-stages the plan so
  marked rows become real sell orders — quantity, cost estimate, and margin impact
  folded into the plan summary — and unmarked rows return to skipped holds.

  The marks are modal-scoped staging state (like :overrides / :overlap-cancels): they
  never touch the run request or its input-signature, so the stale-recommendation gate
  is unaffected, and they reset on every tab entry — a staged sell of a held-out asset
  is an explicit per-staging decision. Re-staging drops an :armed surface back to
  :staged: the order set just changed and must be re-reviewed before commit. No-ops
  while submitting or once a run attempt left :idle (the staged plan was already sent;
  a fresh staging starts from tab re-entry), and for another account's plan."
  [state instrument-ids exit?]
  (let [modal (get-in state contracts/execution-modal-path)
        ids (into #{}
                  (keep #(when (and (string? %) (seq %)) %))
                  instrument-ids)]
    (cond
      (or (not (map? (:plan modal)))
          (:submitting? modal)
          (not= :idle (run-status state))
          (empty? ids)
          (execution-account/not-shown? state (:plan modal)))
      []

      (execution-refusal/replaced? state (:plan modal))
      (refuse execution-refusal/replaced-plan-message)

      :else
      (let [exits (or (get-in state exit-instrument-ids-path) #{})
            exits* (if exit?
                     (into exits ids)
                     (reduce disj exits ids))]
        [[:effects/save exit-instrument-ids-path exits*]
         [:effects/save (conj contracts/execution-modal-path :plan)
          (staging/staged-plan state exits*)]
         [:effects/save phase-path :staged]
         [:effects/save contracts/execution-modal-error-path nil]]))))

(defn set-portfolio-optimizer-execution-auto-exit
  "Persists the trader's auto-exit preference — stage closing orders for held perp
  positions removed from the allocation — to the browser-local trading settings
  (localStorage, survives sessions), and when a pre-run plan is staged, immediately
  re-seeds it: ON recomputes the candidate set (which also clears any manual per-row
  reverts — the preference is the source of truth when toggled), OFF returns every
  auto-staged close to a held row. Mirrors the margin-rec settings persistence
  pattern (projection save + local-storage-set-json). No-ops for another account's
  plan, which is not re-seeded and would contradict the preference."
  [state enabled?]
  (let [enabled?* (boolean enabled?)
        settings (trading-settings/normalize-state
                  (merge (or (:trading-settings state)
                             trading-settings/default-state)
                         {:optimizer-auto-exit-excluded? enabled?*}))
        persist [[:effects/save [:trading-settings] settings]
                 [:effects/local-storage-set-json trading-settings/storage-key settings]]
        modal (get-in state contracts/execution-modal-path)
        restage? (and (map? (:plan modal))
                      (not (:submitting? modal))
                      (= :idle (run-status state))
                      (not (execution-refusal/replaced? state (:plan modal))))]
    (cond
      (execution-account/not-shown? state (:plan modal))
      []

      (not restage?)
      persist

      :else
      (let [{:keys [exits plan]} (staging/staging state enabled?*)]
        (into persist
              [[:effects/save exit-instrument-ids-path exits]
               [:effects/save (conj contracts/execution-modal-path :plan) plan]
               [:effects/save phase-path :staged]
               [:effects/save contracts/execution-modal-error-path nil]])))))

(def ^:private overlap-cancels-path
  (conj contracts/execution-modal-path :overlap-cancels))

(defn- with-cancels
  [state plan]
  (open-orders/with-cancels state plan (get-in state overlap-cancels-path)))

(defn set-portfolio-optimizer-execution-overlap-cancel
  "Records the user's cancel/keep choice for one overlapping order or TWAP that nothing
  shows the optimizer placed (keyed by its oid or \"twap:<id>\" as a string) on the
  decision surface. Confirm merges the checked ones into :cancel-orders."
  [state oid cancel?]
  (let [selections (or (get-in state overlap-cancels-path) {})
        oid-key (str oid)]
    [[:effects/save
      overlap-cancels-path
      (if cancel?
        (assoc selections oid-key true)
        (dissoc selections oid-key))]]))

(defn margin-rec-execution-intent-save
  "One-shot auto top-up intents for the isolated-margin legs of a confirmed
  execution plan (consumed post-fill by :actions/margin-rec-process-intents).
  Returns a projection effect or nil."
  [state plan]
  (when (trading-settings/margin-rec-auto-topup? state)
    (let [legs (margin-rec-state/isolated-execution-legs state (:rows plan))]
      (when (seq legs)
        [:effects/save
         margin-rec-state/intents-path
         (reduce (fn [intents leg]
                   (assoc intents
                          (:position-key leg)
                          (account-requests/for-this-account
                           state
                           (margin-rec-state/make-intent-draft
                            (assoc leg
                                   :target-equity nil
                                   :source :optimizer)))))
                 (get-in state margin-rec-state/intents-path)
                 legs)]))))

(defn- agent-gate
  "The effects that get trading ready before anything is sent, or nil when it is. A locked
  wallet is unlocked first, and `action` is carried out after that."
  [state action {:keys [awaiting enable]}]
  (case (get-in state [:wallet :agent :status])
    :ready
    nil

    :locked
    [[:effects/save contracts/execution-modal-error-path nil]
     [:effects/save-many [[[:wallet :agent :status] :unlocking]
                          [[:wallet :agent :error] nil]]]
     [:effects/unlock-agent-trading {:after-success-actions [action]}]]

    :unlocking
    (refuse awaiting)

    [[:effects/save [:wallet :agent :recovery-modal-open?] true]
     [:effects/save contracts/execution-modal-error-path enable]]))

(def ^:private before-executing
  {:awaiting "Awaiting passkey before executing."
   :enable "Enable trading before executing."})

(def ^:private before-updating
  {:awaiting "Awaiting passkey before updating the order."
   :enable "Enable trading before updating orders."})

(defn- held-back
  "The effects of a press that must not send `plan`, because the last run has no answer
  yet. The tab says that it is sending only when it does."
  [state plan]
  (guarded-effects/held-back state :effects/execute-portfolio-optimizer-plan plan
                             {:error-path contracts/execution-modal-error-path
                              :now-ms (platform/now-ms)}))

(defn- send-plan
  [plan]
  [[:effects/save contracts/execution-modal-submitting-path true]
   [:effects/save contracts/execution-modal-error-path nil]
   [:effects/execute-portfolio-optimizer-plan plan]])

(defn confirm-portfolio-optimizer-execution
  "Sends the armed plan, once: a plan that a run was made of is never sent again, and
  neither is one that was put back to :staged while the passkey was asked for."
  [state]
  (let [modal (get-in state contracts/execution-modal-path)
        base-plan (:plan modal)
        plan (when (map? base-plan)
               (execution/apply-order-type-selections
                base-plan
                {:default-order-type (:default-order-type modal)
                 :overrides (:overrides modal)
                 :params (:params modal)}))
        ready-count (get-in plan [:summary :ready-count])
        refusal (new-plan-refusal state plan)]
    (cond
      (not (map? plan))
      []

      (:submitting? modal)
      []

      (or (not= :armed (:phase modal))
          (not= :idle (run-status state)))
      []

      (some? refusal)
      (refuse refusal)

      (not (pos? (or ready-count 0)))
      (refuse "No executable rows are ready.")

      :else
      (or (agent-gate state [:actions/confirm-portfolio-optimizer-execution] before-executing)
          (held-back state plan)
          (let [intent-save (margin-rec-execution-intent-save state plan)]
            (into (if intent-save [intent-save] [])
                  (send-plan (with-cancels state plan))))))))

(defn- amend-refusal-message
  [error]
  (case error
    :not-amendable
    "This order is no longer on the book — it filled or was cancelled."
    :market-unavailable
    "Market metadata is unavailable for this order — try again shortly."
    :remaining-below-lot
    "The unfilled remainder is below one lot — manage it from the trade ticket."
    :remaining-below-minimum
    "The unfilled remainder is below the $10 order minimum — manage it from the trade ticket."
    "This order can't be updated right now."))

(defn amend-portfolio-optimizer-execution-order
  "Replaces ONE working (resting/open) order from the latest execution attempt: cancel
  it on the exchange, then submit a replacement priced off the LIVE mark — a new bps
  offset (or post-only at the touch), or a market order that crosses immediately for
  the REMAINING unfilled size. Reuses the execute effect, whose cancel-first /
  halt-on-failure contract guarantees the replacement can never be live alongside the
  original; the amend plan carries ONLY the amended order's cancel entry (attaching the
  session carryover here would cancel the run's OTHER live orders).

  Deliberately NOT gated on stale-recommendation? (mirrors Revert's reasoning): the
  order is already live — repricing or crossing its remaining size never creates
  exposure beyond what was already confirmed, and gating it would strand a working
  order behind a re-run."
  [state row-id]
  (let [modal (get-in state contracts/execution-modal-path)
        plan (:plan modal)
        ledger (last (get-in state contracts/execution-history-path))
        refusal (execution-account/send-refusal state {:plan plan :ledger ledger})]
    (cond
      (not (map? plan))
      []

      (:submitting? modal)
      []

      (not (map? ledger))
      []

      (some? refusal)
      (refuse refusal)

      :else
      (let [row (some #(when (= row-id (:row-id %)) %) (:rows ledger))
            target (when row
                     (execution-amend/amend-target
                      state
                      (get-in state [:asset-selector :market-by-key])
                      row))
            {amend-plan :plan error :error}
            (execution-amend/build-amend-plan
             {:plan plan
              :ledger ledger
              :row-id row-id
              :selections {:overrides (:overrides modal)
                           :params (:params modal)}
              :target target})]
        (if (some? error)
          (refuse (amend-refusal-message error))
          (or (agent-gate state
                          [:actions/amend-portfolio-optimizer-execution-order row-id]
                          before-updating)
              (held-back state amend-plan)
              (send-plan amend-plan)))))))

(defn resume-portfolio-optimizer-execution
  "Resumes a halted run by retrying ONLY the still-recoverable rows. Unlike a plain
  re-confirm (which replays the stale modal :plan whose rows stay :ready forever and
  would re-submit already-filled orders), this derives the retry set from the latest
  execution ledger: failed rows are re-armed, already-filled rows are demoted to
  :skipped :already-filled, and the corrected plan is executed via the existing effect
  (which appends a fresh ledger so the audit trail is preserved)."
  [state]
  (let [modal (get-in state contracts/execution-modal-path)
        plan (:plan modal)
        ledger (last (get-in state contracts/execution-history-path))
        refusal (execution-account/send-refusal state {:plan plan :ledger ledger})]
    (cond
      (not (map? plan))
      []

      (:submitting? modal)
      []

      (not (map? ledger))
      []

      (some? refusal)
      (refuse refusal)

      :else
      (let [resume-plan (execution/build-resume-plan plan ledger)
            ready-count (get-in resume-plan [:summary :ready-count])]
        (if-not (pos? (or ready-count 0))
          (refuse "No orders are eligible to resume.")
          (or (agent-gate state
                          [:actions/resume-portfolio-optimizer-execution]
                          before-executing)
              (held-back state resume-plan)
              (send-plan (with-cancels state resume-plan))))))))

(defn revert-portfolio-optimizer-execution-filled
  "Unwinds the filled orders from the latest execution attempt by submitting reversing
  (opposite-side, sized to the reported fill) market orders. Reuses the execute effect, which appends a
  fresh ledger so the revert is auditable."
  [state]
  (let [modal (get-in state contracts/execution-modal-path)
        plan (:plan modal)
        ledger (last (get-in state contracts/execution-history-path))
        refusal (execution-account/send-refusal state {:plan plan :ledger ledger})]
    (cond
      (not (map? plan))
      []

      (:submitting? modal)
      []

      (not (map? ledger))
      []

      (some? refusal)
      (refuse refusal)

      (= :revert (:kind ledger))
      (refuse "These orders were already reverted.")

      :else
      (let [revert-plan (execution/build-revert-plan plan ledger)]
        (if-not (pos? (or (get-in revert-plan [:summary :ready-count]) 0))
          (refuse "No filled orders to revert.")
          (or (agent-gate state
                          [:actions/revert-portfolio-optimizer-execution-filled]
                          before-executing)
              (held-back state revert-plan)
              (send-plan revert-plan)))))))

(defn restage-portfolio-optimizer-execution-smaller
  "Re-stages the unfilled rows at half size and returns the surface to :staged for a
  fresh arm/confirm. Pure state rewrite — no orders are sent. The prior ledger history
  is preserved so the halt remains auditable."
  [state]
  (let [modal (get-in state contracts/execution-modal-path)
        plan (:plan modal)
        ledger (last (get-in state contracts/execution-history-path))
        refusal (execution-account/send-refusal state {:plan plan :ledger ledger})]
    (cond
      (not (map? plan))
      []

      (:submitting? modal)
      []

      (some? refusal)
      (refuse refusal)

      :else
      (let [restaged (execution/build-restaged-plan plan ledger 0.5)]
        [[:effects/save (conj contracts/execution-modal-path :plan) restaged]
         [:effects/save phase-path :staged]
         [:effects/save contracts/execution-modal-error-path nil]
         [:effects/save contracts/execution-path
          (assoc (optimizer-defaults/default-execution-state)
                 :history (vec (get-in state contracts/execution-history-path)))]]))))

(defn pause-portfolio-optimizer-execution
  "Requests a pause/abort of an in-flight run. The submit loop checks this flag before
  releasing each remaining order: in-flight orders still settle, but nothing new is
  sent, and the run lands in the halted state for resume / re-stage / revert."
  [_state]
  [[:effects/save contracts/execution-abort-requested-path true]])

(defn discard-portfolio-optimizer-execution
  "Abort & discard: clears the staged plan and run state and returns to the
  Recommendation tab, where the recommendation can then be planned again. No-op while a
  run is in flight (mirrors confirm's submitting guard)."
  [state]
  (if (:submitting? (get-in state contracts/execution-modal-path))
    []
    [[:effects/save contracts/execution-modal-path
      (optimizer-defaults/default-execution-modal-state)]
     [:effects/save contracts/execution-path
      (optimizer-defaults/default-execution-state)]
     [:effects/save contracts/ui-results-tab-path :recommendation]
     [:effects/replace-shareable-route-query]
     [:effects/save contracts/execution-sent-path
      (execution-sent/forget
       state
       (get-in state (conj contracts/execution-modal-path :plan :computed-at-ms)))]]))

(defn open-portfolio-optimizer-execution-in-ticket
  "Opens the trade ticket seeded with the first ready order's market, so a trader can
  place or adjust that leg manually."
  [state]
  (let [plan (get-in state (conj contracts/execution-modal-path :plan))
        ready (first (filter #(= :ready (:status %)) (:rows plan)))
        coin (some-> ready execution/coin-for-row)]
    (if coin
      [[:actions/navigate (str "/trade?market=" coin)]]
      [])))
