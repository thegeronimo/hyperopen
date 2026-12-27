(ns hyperopen.portfolio.optimizer.application.execution-recovery
  "What a settled order response proves about a row, and how a row may be retried or
  unwound from that proof.

  - A filled row is reverted by what actually filled (statuses[0].filled.totalSz),
    never by the planned quantity.
  - A running TWAP (twapOrder status {:running {:twapId N}}) is working, not filled.
  - An order action that was handed to the venue and then failed without a refusal
    from the venue may have been accepted. Resume never re-arms such a row: the next
    staged plan is sized from live positions and cancels optimizer-tagged resting
    orders, so it accounts for the order whether or not it was placed."
  (:require [hyperopen.portfolio.optimizer.coercion :as coercion]))

(def ^:private settled-reasons
  "The status that each reason stands for, seen from the run as a whole."
  {:already-filled :submitted
   :already-resting :resting
   :outcome-unknown :failed})

(defn settled-earlier?
  "True for a row that is skipped because an earlier attempt filled its order, left it
  on the book or may have placed it."
  [{:keys [status reason]}]
  (and (= :skipped status)
       (contains? settled-reasons reason)))

(defn run-status
  "The status of `row` for its run as a whole, which may have taken several attempts. The
  row of an order that an earlier one dealt with says only that this one skipped it."
  [{:keys [status reason] :as row}]
  (if (settled-earlier? row)
    (get settled-reasons reason)
    status))

(defn response-statuses
  "Per-order status entries from an order response. Each optimizer row submits exactly one
   order, so the singular [:response :data :status] is the legacy fallback for the vector."
  [resp]
  (let [statuses (get-in resp [:response :data :statuses])
        status (get-in resp [:response :data :status])]
    (cond
      (sequential? statuses) statuses
      (some? status) [status]
      :else [])))

(defn- first-status
  [row]
  (first (response-statuses (:response row))))

(defn filled-size
  "Quantity the venue reports as filled for a settled row, or nil when the response
  carries no positive filled size."
  [row]
  (let [size (some-> (get-in (first-status row) [:filled :totalSz])
                     coercion/parse-float-number)]
    (when (coercion/positive-number? size)
      size)))

(defn running-twap-id
  "twapId of a row whose twapOrder response reports the TWAP as running, or nil."
  [row]
  (when (= :resting (run-status row))
    (get-in (first-status row) [:running :twapId])))

(defn request-cloid
  "Client order id the row's order request carries, or nil (TWAP orders have none)."
  [row]
  (coercion/non-blank-text (get-in row [:request :action :orders 0 :c])))

(def ^:private duplicate-cloid-re
  #"(?i)duplicate.{0,40}cloid|cloid.{0,40}(duplicate|already)")

(defn duplicate-cloid-response?
  "True when the venue refused the order because its cloid was already used, which
  means an earlier attempt with the same cloid was placed."
  [resp]
  (boolean
   (some #(re-find duplicate-cloid-re (str %))
         (concat (when (string? (:response resp)) [(:response resp)])
                 (keep #(when (map? %) (:error %)) (response-statuses resp))))))

(defn- explicitly-rejected?
  "True when the venue refused the order, or the whole action that carried it."
  [resp]
  (case (:status resp)
    "err" true
    "ok" (boolean (some #(and (map? %) (contains? % :error))
                        (response-statuses resp)))
    false))

(defn sent-order-failure
  "Failed row for an order action that was handed to the venue. `resp` is the venue
  response, or nil when the request failed in transport. A refusal proves nothing was
  placed, unless it refuses the cloid as already used, which means an earlier attempt
  was placed; that and any other failure leave the outcome :unknown. The sent cloid is
  kept on the row whenever the outcome is unknown or the row was already retrying under
  that cloid, so a later Resume can only reuse it."
  [row resp message]
  (let [outcome (if (and (explicitly-rejected? resp)
                         (not (duplicate-cloid-response? resp)))
                  :rejected
                  :unknown)
        cloid (request-cloid row)
        keep-cloid? (and cloid (or (= :unknown outcome) (some? (:cloid row))))]
    (cond-> (-> row
                (dissoc :cloid)
                (assoc :status :failed
                       :submit-outcome outcome
                       :error {:message message}))
      (some? resp) (assoc :response resp)
      keep-cloid? (assoc :cloid cloid))))

(defn not-sent
  "Failed row for an order that never left, because of `message`."
  [row message]
  (assoc row
         :status :failed
         :submit-outcome :not-sent
         :error {:message message}))

(defn never-sent?
  "True for a failed row whose order never left."
  [{:keys [status submit-outcome]}]
  (and (= :failed status)
       (= :not-sent submit-outcome)))

(defn filled?
  "True for a row whose order was filled in this attempt or an earlier one."
  [row]
  (= :submitted (run-status row)))

(defn unconfirmed?
  "True for a row whose order may have been placed, in this attempt or an earlier one."
  [{:keys [reason submit-outcome] :as row}]
  (and (= :failed (run-status row))
       (or (= :unknown submit-outcome)
           (= :outcome-unknown reason))))

(defn fill-counts
  "How the orders of a run ended, whichever attempt dealt with them, so that every summary
  agrees and a resting (open) order is never reported as filled. :total is the run
  denominator — queued/working + accepted (filled or resting) + failed + held back by a
  pause — i.e. every row that belongs to the run. :failed includes the :unconfirmed and
  the :not-sent ones."
  [rows]
  (let [by (frequencies (map run-status rows))
        filled (get by :submitted 0)
        resting (get by :resting 0)
        failed (get by :failed 0)
        ready (+ (get by :ready 0) (get by :working 0))
        paused (count (filter #(= :aborted (:reason %)) rows))]
    {:paused paused
     :filled filled
     :resting resting
     :failed failed
     :unconfirmed (count (filter unconfirmed? rows))
     :not-sent (count (filter never-sent? rows))
     :blocked (get by :blocked 0)
     :ready ready
     :total (+ ready filled resting failed paused)}))

(defn recover-failed-row
  "Resume mapping for a :failed ledger row. A row whose order may have been placed is
  skipped (:outcome-unknown). Every other failed row is re-armed :ready without its
  settled artifacts."
  [row]
  (if (= :unknown (:submit-outcome row))
    (-> row
        (assoc :status :skipped :reason :outcome-unknown)
        (dissoc :intent :request :response :pre-action-responses :submit-outcome))
    (-> row
        (assoc :status :ready)
        (dissoc :request :response :error :pre-action-responses :submit-outcome))))

(defn revert-reduce-only?
  "A revert may be reduce-only only when the original leg provably increased a perp
  position, so undoing it can only shrink that position."
  [row]
  (and (= :perp (:instrument-type row))
       (= :increase (:position-effect row))))
