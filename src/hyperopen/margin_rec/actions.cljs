(ns hyperopen.margin-rec.actions
  "Pure actions for the isolated-margin recommendation feature.

  Effect-order discipline: every action that emits heavy IO emits at least one
  projection (:effects/save) first — see the policies registered for
  :actions/margin-rec-sync and :actions/margin-rec-process-intents in
  hyperopen.runtime.effect-order-contract."
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.account.history.position-margin :as position-margin]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.margin-rec.batch-plan :as batch-plan]
            [hyperopen.margin-rec.sent-topups :as sent-topups]
            [hyperopen.margin-rec.state :as margin-rec-state]
            [hyperopen.trading-settings :as trading-settings]))

(defn- effective-address
  [state]
  (account-context/effective-account-address state))

(def ^:private anchor-keys
  [:left :right :top :bottom :width :height :viewport-width :viewport-height])

(defn- anchor-number
  [value]
  (let [n (cond
            (number? value) value
            (string? value) (js/parseFloat value)
            :else js/NaN)]
    (when (and (number? n) (js/isFinite n))
      n)))

(defn- normalize-anchor
  "Keep only the numeric geometry keys from a trigger's bounds, so the popover
  can be positioned against it. Returns nil when no usable geometry is present."
  [anchor]
  (let [anchor* (cond
                  (map? anchor) anchor
                  (some? anchor) (js->clj anchor :keywordize-keys true)
                  :else nil)]
    (when (map? anchor*)
      (let [normalized (reduce (fn [acc k]
                                 (if-let [num (anchor-number (get anchor* k))]
                                   (assoc acc k num)
                                   acc))
                               {}
                               anchor-keys)]
        (when (seq normalized)
          normalized)))))

(defn margin-rec-sync
  "Diff desired background work against state and emit the (idle/low-priority)
  fetch and compute effects. Dispatched by the store watcher, debounced."
  [state now-ms]
  (let [address (effective-address state)
        {:keys [prune-keys candle-coins fills-address job]}
        (margin-rec-state/plan-work state address now-ms)
        prune-saves (when (seq prune-keys)
                      [[:effects/save
                        margin-rec-state/recs-path
                        (apply dissoc
                               (get-in state margin-rec-state/recs-path)
                               prune-keys)]])
        candle-stamp-saves (when (seq candle-coins)
                             [[:effects/save
                               margin-rec-state/candle-requests-path
                               (reduce (fn [stamps coin] (assoc stamps coin now-ms))
                                       (get-in state margin-rec-state/candle-requests-path)
                                       candle-coins)]])
        fills-saves (when fills-address
                      [[:effects/save
                        margin-rec-state/fills-path
                        (assoc (get-in state margin-rec-state/fills-path)
                               :status :loading
                               :address fills-address)]])
        job-saves (when job
                    [[:effects/save
                      margin-rec-state/computing-path
                      {:key (:key job) :started-at now-ms}]])
        candle-fetches (map (fn [coin]
                              [:effects/fetch-candle-snapshot
                               :coin coin
                               :interval margin-rec-state/candle-interval
                               :bars margin-rec-state/candle-fetch-bars
                               :priority :low])
                            candle-coins)
        fills-fetches (when fills-address
                        [[:effects/margin-rec-fetch-fills fills-address]])
        job-effects (when job
                      [[:effects/margin-rec-compute job]])]
    (vec (concat prune-saves
                 candle-stamp-saves
                 fills-saves
                 job-saves
                 candle-fetches
                 fills-fetches
                 job-effects))))

(defn toggle-margin-rec-panel
  ([state position-key]
   (toggle-margin-rec-panel state position-key nil))
  ([state position-key anchor]
   (let [current (get-in state margin-rec-state/panel-path)
         opening? (and (some? position-key)
                       (not= current position-key))
         next-key (when opening? position-key)]
     [[:effects/save margin-rec-state/panel-path next-key]
      [:effects/save margin-rec-state/panel-anchor-path
       (when opening? (normalize-anchor anchor))]])))

(defn close-margin-rec-panel
  [_state]
  [[:effects/save margin-rec-state/panel-path nil]
   [:effects/save margin-rec-state/panel-anchor-path nil]])

(defn handle-margin-rec-panel-keydown
  [state key]
  (if (= key "Escape")
    (close-margin-rec-panel state)
    []))

(def ^:private closed-batch
  {:open? false :anchor nil :deselected #{}})

(defn toggle-margin-rec-batch-panel
  ([state]
   (toggle-margin-rec-batch-panel state nil))
  ([state anchor]
   [[:effects/save margin-rec-state/batch-path
     (if (:open? (margin-rec-state/batch-ui state))
       closed-batch
       (account-requests/for-this-account
        state
        {:open? true
         :anchor (normalize-anchor anchor)
         :deselected #{}}))]]))

(defn close-margin-rec-batch-panel
  [_state]
  [[:effects/save margin-rec-state/batch-path closed-batch]])

(defn handle-margin-rec-batch-keydown
  [state key]
  (if (= key "Escape")
    (close-margin-rec-batch-panel state)
    []))

(defn toggle-margin-rec-batch-selection
  [state position-key]
  (let [batch (margin-rec-state/batch-ui state)
        deselected (set (:deselected batch))
        next-deselected (if (contains? deselected position-key)
                          (disj deselected position-key)
                          (conj deselected position-key))]
    [[:effects/save margin-rec-state/batch-path
      (assoc batch :deselected next-deselected)]]))

(defn margin-rec-batch-plan
  "Plan the one-action batch top-up over the current at-risk candidates:
  selected candidates drain the collateral pool they draw on
  most-severe-first. Returns {:submits [{:candidate :amount :request}]
                              :skipped [{:candidate :skip-reason}]}."
  [state]
  (batch-plan/plan state))

(defn apply-margin-rec-batch
  "Submit the recommended top-up for every selected at-risk position in one
  action.

  Trading must be ready before any margin request is sent — mirror manual
  order entry (order/actions.cljs submit-order) and optimizer execution
  (confirm-portfolio-optimizer-execution), which route every non-ready agent
  status instead of submitting. Without this the per-position
  `:effects/api-submit-position-margin` effects each dead-end on a
  \"Unlock trading…\" rejection with an error toast per position — the
  anti-pattern this branch replaces.

  A locked agent prompts the passkey unlock and replays THIS action on
  success. An action can only EMIT effects (`effects/*`) — it cannot return
  `[:actions/...]` (that fails the effect-id schema) — so we inline what
  `:actions/unlock-agent-trading` itself emits: flip the status to
  `:unlocking` (so a second click can't double-prompt the passkey) and run
  the unlock effect with this action queued as the replay. The panel is left
  open on the locked pass so the replay re-plans from intact selections; it
  closes only on the ready pass that actually submits.

  Nothing happens without the open panel of this account, whose selections
  say what may be topped up. The effect holds the positions back that it tops
  up, see hyperopen.margin-rec.sent-topups."
  [state]
  (let [{:keys [submits]} (margin-rec-batch-plan state)
        agent-status (get-in state [:wallet :agent :status])]
    (cond
      (not (and (:open? (margin-rec-state/batch-ui state))
                (account-context/mutations-allowed? state)))
      []

      (empty? submits)
      (close-margin-rec-batch-panel state)

      (= :ready agent-status)
      (vec (concat (close-margin-rec-batch-panel state)
                   (map (fn [{:keys [request]}]
                          [:effects/api-submit-position-margin request])
                        submits)))

      (= :locked agent-status)
      [[:effects/save-many [[[:wallet :agent :status] :unlocking]
                            [[:wallet :agent :error] nil]]]
       [:effects/unlock-agent-trading
        {:after-success-actions [[:actions/apply-margin-rec-batch]]}]]

      (= :unlocking agent-status)
      []

      :else
      [[:effects/save [:wallet :agent :recovery-modal-open?] true]])))

(defn- persist-trading-settings
  [state updates]
  (let [next-state (trading-settings/normalize-state
                    (merge (or (:trading-settings state)
                               trading-settings/default-state)
                           updates))]
    [[:effects/save [:trading-settings] next-state]
     [:effects/local-storage-set-json trading-settings/storage-key next-state]]))

(defn set-margin-rec-risk-mode
  [state mode]
  (persist-trading-settings
   state
   {:margin-rec-risk-mode (trading-settings/normalize-margin-rec-risk-mode mode)}))

(defn- without-pending-intents
  [state]
  (let [intents (get-in state margin-rec-state/intents-path)
        settled (into {} (remove (comp #{:pending} :status val)) intents)]
    (when (not= settled (or intents {}))
      [[:effects/save margin-rec-state/intents-path settled]])))

(defn set-margin-rec-auto-topup
  "Switching it off also ends what is still to be topped up for orders sent before."
  [state enabled?]
  (into (vec (when-not enabled? (without-pending-intents state)))
        (persist-trading-settings state {:margin-rec-auto-topup? (boolean enabled?)})))

(defn- submit-for-intent
  [state entry amount]
  (batch-plan/topup-request state (:position-data entry) amount))

(defn- pool-available
  [state pools pool-key entry]
  (if (contains? pools pool-key)
    (get pools pool-key)
    (or (:available-to-add (position-margin/from-position-row state (:position-data entry))) 0)))

(defn- intent-outcome
  "Decide what a pending intent should do against current positions. `pools`
  holds what earlier intents in this pass left of each collateral pool. An
  intent waits while another account is looked at, until its order has made the
  position larger, and while another top-up of the position may be missing in
  the account data; it is dropped once another account is selected.
  Returns {:intent updated-intent :request request-or-nil :pools pools}."
  [state entries-by-key now-ms pools intent]
  (let [entry (get entries-by-key (:position-key intent))
        expired? (>= now-ms (:expires-at intent))
        target (or (:target-equity intent)
                   (when entry
                     (margin-rec-state/ready-recommended-equity
                      state
                      (:position-key intent)
                      entry)))]
    (cond
      expired?
      {:intent (assoc intent :status :expired :resolved-at now-ms)}

      (not (account-context/mutations-allowed? state))
      {:intent intent}

      (account-requests/account-changed? state intent)
      {:intent (assoc intent
                      :status :skipped
                      :skip-reason :account-changed
                      :resolved-at now-ms)}

      (or (nil? entry)
          (nil? (:charged-account intent))
          (not (margin-rec-state/intent-matches-position? intent entry))
          (not (margin-rec-state/grown-since-order? intent entry))
          (sent-topups/held? state entry)
          (nil? target))
      {:intent intent}

      :else
      (let [needed (- target (:equity entry))
            capped (cond-> needed
                     (number? (:max-add intent)) (min (:max-add intent)))
            pool-key (margin-rec-state/collateral-pool-key state (:dex entry) (:position-data entry))
            available (pool-available state pools pool-key entry)
            amount (min capped available)]
        (if (< amount margin-rec-state/intent-min-topup-usd)
          {:intent (assoc intent
                          :status :skipped
                          :skip-reason (if (< needed margin-rec-state/intent-min-topup-usd)
                                         :already-funded
                                         :insufficient-available)
                          :resolved-at now-ms)}
          (let [request (submit-for-intent state entry amount)]
            (cond
              (nil? request)
              {:intent (assoc intent
                              :status :skipped
                              :skip-reason :request-invalid
                              :resolved-at now-ms)}

              (batch-plan/under-way? state request)
              {:intent intent}

              :else
              {:intent (assoc intent
                              :status :submitted
                              :submitted-amount amount
                              :resolved-at now-ms)
               :request request
               :pools (assoc pools pool-key (- available amount))})))))))

(defn margin-rec-process-intents
  "One-shot post-fill top-ups. Each pending intent fires at most once, only
  while fresh, only for the account its order was sent for, only when the
  observed position has grown to the expected post-fill size, and only up to
  the available collateral."
  [state now-ms]
  (let [intents (get-in state margin-rec-state/intents-path)
        pending (filter (comp #{:pending} :status val) intents)]
    (if (empty? pending)
      []
      (let [entries-by-key (into {}
                                 (map (juxt :position-key identity))
                                 (margin-rec-state/isolated-positions state))
            outcomes (:outcomes
                      (reduce (fn [{:keys [pools] :as acc} [k intent]]
                                (let [outcome (intent-outcome state entries-by-key now-ms pools
                                                              (margin-rec-state/stamp-intent intent now-ms))]
                                  {:pools (or (:pools outcome) pools)
                                   :outcomes (conj (:outcomes acc) [k outcome])}))
                              {:pools {} :outcomes []}
                              pending))
            changed (filter (fn [[k {:keys [intent]}]]
                              (not= intent (get intents k)))
                            outcomes)
            next-intents (reduce (fn [acc [k {:keys [intent]}]]
                                   (assoc acc k intent))
                                 intents
                                 changed)
            topups (filter (comp :request second) outcomes)]
        (if (empty? changed)
          []
          (vec (concat [[:effects/save margin-rec-state/intents-path next-intents]]
                       (map (fn [[_ {:keys [request]}]]
                              [:effects/api-submit-position-margin request])
                            topups))))))))
