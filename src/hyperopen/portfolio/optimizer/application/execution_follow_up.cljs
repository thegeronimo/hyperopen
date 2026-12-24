(ns hyperopen.portfolio.optimizer.application.execution-follow-up
  "The plans that go on from a finished run: Resume, Revert and Re-stage smaller. Each
  takes its orders from the ledger of that run, so what the run dealt with is not sent
  again."
  (:require [hyperopen.portfolio.optimizer.application.execution-holdings :as execution-holdings]
            [hyperopen.portfolio.optimizer.application.execution-recovery :as execution-recovery]
            [hyperopen.portfolio.optimizer.application.execution-sizing :as execution-sizing]
            [hyperopen.portfolio.optimizer.coercion :as coercion]
            [hyperopen.portfolio.optimizer.ids :as ids]))

(defn plan-status
  [ready-count blocked-count]
  (cond
    (and (pos? ready-count)
         (pos? blocked-count)) :partially-blocked
    (pos? ready-count) :ready
    (pos? blocked-count) :blocked
    :else :no-op))

(defn- gross-notional-usd
  [rows]
  (reduce + 0 (map #(js/Math.abs (or (:delta-notional-usd %) 0)) rows)))

(defn- with-rows
  "`plan` with `rows` in place of its own, counted and summed up again."
  [plan rows]
  (let [{:keys [ready blocked skipped]} (group-by :status rows)]
    (assoc plan
           :status (plan-status (count ready) (count blocked))
           :summary (assoc (:summary plan)
                           :ready-count (count ready)
                           :blocked-count (count blocked)
                           :skipped-count (count skipped)
                           :gross-ready-notional-usd (gross-notional-usd ready))
           :rows rows)))

(defn- recoverable-row
  "Maps one ledger-attempt row into a fresh row for a Resume attempt. Failed rows go
  through execution-recovery/recover-failed-row (re-armed, or skipped when the order
  may have been placed). Already-submitted rows become :skipped :already-filled and
  already-resting rows become :skipped :already-resting — both already live on the
  exchange, so they can NEVER be re-submitted. The first keep the response that says how
  much filled, for a later Revert, and the second everything that is needed to follow,
  update and cancel their orders. Rows a pause held back (:skipped :aborted) were never
  sent and are re-armed :ready; everything else passes through unchanged."
  [row]
  (case (:status row)
    :failed (execution-recovery/recover-failed-row row)
    :skipped (if (= :aborted (:reason row))
               (-> row (assoc :status :ready) (dissoc :reason :request :response :error :pre-action-responses))
               row)
    :submitted (-> row
                   (assoc :status :skipped :reason :already-filled)
                   (dissoc :intent :request :error :pre-action-responses))
    :resting (assoc row :status :skipped :reason :already-resting)
    row))

(defn- going-on-from
  "`plan` as one that goes on from the run in `ledger`. It stays a revert after a revert.
  It leaves the open orders alone on every asset that the run dealt with, because it
  does not send anything for them again."
  [plan ledger]
  (let [dealt-with (filter execution-recovery/settled-earlier?
                           (map recoverable-row (:rows ledger)))]
    (cond-> (assoc (dissoc plan :kind)
                   :kept-coins (vec (sort (into (set (:kept-coins ledger))
                                                (keep ids/exchange-coin)
                                                dealt-with))))
      (= :revert (:kind ledger)) (assoc :kind :revert))))

(defn build-resume-plan
  "Builds a retry plan from the original plan + the latest execution ledger. Only
  still-recoverable rows (previously :failed, or held back by a pause) are armed :ready; already-:submitted rows
  are demoted to :skipped :already-filled so a Resume can never double-submit a filled
  order. Summary counts and gross-ready notional are recomputed from the recovered set."
  [plan ledger]
  (with-rows (going-on-from plan ledger)
             (mapv recoverable-row (:rows ledger))))

(defn- opposite-side
  [side]
  (case side :buy :sell :sell :buy side))

(defn- reversing-row
  "Turns one filled ledger row into a fresh :ready row that unwinds it:
  opposite side, sized to what actually filled (notional scaled to match), reduce-only
  only when the original leg provably increased a perp position. Reverts always cross
  immediately (:market)."
  [row filled]
  (let [side (opposite-side (:side row))
        perp? (= :perp (:instrument-type row))
        planned (:quantity row)
        fill-ratio (if (coercion/positive-number? planned) (/ filled planned) 1)
        held-size (execution-holdings/after-fill row filled)]
    (cond-> (assoc (select-keys row [:row-id :instrument-id :instrument-type :coin :price])
                   :side side
                   :quantity filled
                   :delta-notional-usd (- (* fill-ratio (or (:delta-notional-usd row) 0)))
                   :status :ready
                   :order-type :market
                   :intent {:kind (if perp? :perp-order :spot-order)
                            :instrument-id (:instrument-id row)
                            :side side
                            :quantity filled
                            :order-type :market
                            :reduce-only? (execution-recovery/revert-reduce-only? row)})
      (some? held-size) (assoc :held-size held-size))))

(defn build-revert-plan
  "Builds a plan that unwinds every filled order from the latest ledger by the size the
  venue reports as filled, reusing the same execute path. That includes what the attempts
  before a Resume filled. A filled row with no reported fill size is left alone. The
  ledger is tagged :kind :revert so the persisted scenario history is distinguishable
  from a normal run."
  [plan ledger]
  (with-rows (assoc plan :kind :revert)
             (->> (:rows ledger)
                  (filter execution-recovery/filled?)
                  (keep #(when-let [filled (execution-recovery/filled-size %)]
                           (reversing-row % filled)))
                  vec)))

(defn- scale-row
  [factor row]
  (if (= :ready (:status row))
    (let [scaled (-> row
                     (update :quantity #(when (number? %) (* % factor)))
                     (update :delta-notional-usd #(when (number? %) (* % factor)))
                     (update :cost #(some-> % (execution-sizing/scale-cost factor)))
                     (update :intent (fn [intent]
                                       (some-> intent
                                               (update :quantity #(when (number? %) (* % factor)))))))]
      (if (< (js/Math.abs (or (:delta-notional-usd scaled) 0))
             execution-sizing/min-order-notional-usd)
        (-> scaled
            (assoc :status :blocked :reason :below-min-notional)
            (dissoc :intent))
        scaled))
    row))

(defn- unsent-row
  "What is left to send of one ledger row, or nil when the run dealt with it. A row the
  run could not make an order of is taken from the plan again."
  [planned-row ledger-row]
  (let [row (recoverable-row ledger-row)]
    (cond
      (execution-recovery/settled-earlier? row) nil
      (= :blocked (:status row)) (or planned-row row)
      :else (merge planned-row row))))

(defn build-restaged-plan
  "Rebuilds the staged plan at a smaller clip from what the latest run left unsent: the
  rows Resume would send, each scaled by `factor` (e.g. 0.5). Rows that filled, rest on
  the book or may have been placed are dropped, because re-staging one would send it
  twice. Summary counts are recomputed; the result replaces the modal plan and the
  surface returns to :staged for re-review."
  [plan ledger factor]
  (let [planned (into {} (map (juxt :row-id identity)) (:rows plan))
        rows (into []
                   (comp (keep #(unsent-row (get planned (:row-id %)) %))
                         (map #(scale-row factor %)))
                   (:rows ledger))
        ready-rows (filter #(= :ready (:status %)) rows)]
    (update (with-rows (going-on-from plan ledger) rows)
            :summary assoc
            :estimated-fees-usd (execution-sizing/cost-total ready-rows :estimated-fee-usd)
            :estimated-slippage-usd (execution-sizing/cost-total ready-rows :estimated-slippage-usd))))
