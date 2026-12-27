(ns hyperopen.margin-rec.batch-plan
  "The one-action batch top-up plan, shared by the batch panel's coverage
  preview and the apply action, so the panel never promises a top-up the
  apply would skip."
  (:require [hyperopen.account.history.position-margin :as position-margin]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.margin-rec.sent-topups :as sent-topups]
            [hyperopen.margin-rec.state :as margin-rec-state]))

(defn topup-request
  "The updateIsolatedMargin request that adds `amount` to the position, built
  through the position-margin modal machinery (validation and asset-id
  resolution); nil when that machinery rejects it."
  [state position-data amount]
  (let [modal (position-margin/from-position-row
               state
               (assoc position-data
                      :prefill-margin-mode :add
                      :prefill-margin-amount amount))
        result (position-margin/prepare-submit state modal)]
    (when (:ok? result)
      (:request result))))

(defn under-way?
  "True while another margin request for the same position has no answer yet."
  [state request]
  (account-requests/under-way? state :margin (get-in request [:action :asset])))

(defn note-sent
  "The state after the margin `request` has left. A position that it adds margin to is
  held back like one that was topped up from here."
  [state {:keys [action position]} now-ms]
  (let [market (juxt :coin (comp not-empty :dex))
        topped-up (when (pos? (:ntli action))
                    (filter #(= (market position) (market %))
                            (margin-rec-state/isolated-positions state)))]
    (cond-> state
      (seq topped-up)
      (assoc-in sent-topups/path (sent-topups/note state topped-up now-ms)))))

(defn selected-candidates
  [state]
  (let [deselected (set (:deselected (margin-rec-state/batch-ui state)))]
    (->> (margin-rec-state/batch-candidates state (margin-rec-state/risk-mode state))
         (remove (comp deselected :position-key))
         vec)))

(defn plan
  "Selected candidates drain the collateral pool they draw on
  most-severe-first. Returns {:submits [{:candidate :amount :request}]
                              :skipped [{:candidate :skip-reason}]}."
  [state]
  (let [candidates (selected-candidates state)]
    (loop [candidates candidates
           pools (margin-rec-state/batch-available-pools state candidates)
           submits []
           skipped []]
      (if-let [{:keys [pool-key additional position-data] :as candidate} (first candidates)]
        (let [available (get pools pool-key 0)
              amount (min additional available)
              request (when (>= amount margin-rec-state/intent-min-topup-usd)
                        (topup-request state position-data amount))
              skip-reason (cond
                            (< amount margin-rec-state/intent-min-topup-usd) :insufficient-available
                            (nil? request) :request-invalid
                            (under-way? state request) :under-way)]
          (if skip-reason
            (recur (rest candidates) pools submits
                   (conj skipped {:candidate candidate :skip-reason skip-reason}))
            (recur (rest candidates)
                   (assoc pools pool-key (- available amount))
                   (conj submits {:candidate candidate :amount amount :request request})
                   skipped)))
        {:submits submits :skipped skipped}))))

(defn coverage
  "What the apply would submit for the selected candidates:
  {:total :covered :fundable-count :skipped-count :unsubmittable-count}."
  [{:keys [submits skipped]}]
  {:total (+ (reduce + 0 (map (comp :additional :candidate) submits))
             (reduce + 0 (map (comp :additional :candidate) skipped)))
   :covered (reduce + 0 (map :amount submits))
   :fundable-count (count submits)
   :skipped-count (count skipped)
   :unsubmittable-count (count (filter (comp #{:request-invalid :under-way} :skip-reason)
                                       skipped))})

(defn ui-slice
  "The margin-rec ui-slice plus, while the batch panel is open, the coverage
  the apply would submit."
  [state]
  (let [slice (margin-rec-state/ui-slice state)]
    (cond-> slice
      (get-in slice [:batch :open?]) (assoc :batch-coverage (coverage (plan state))))))
