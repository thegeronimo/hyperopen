(ns hyperopen.portfolio.optimizer.application.execution-recovery
  "What a settled order response proves about a row, and how a row may be retried or
  unwound from that proof.

  - A filled row is reverted by what actually filled (statuses[0].filled.totalSz),
    never by the planned quantity.
  - A running TWAP (twapOrder status {:running {:twapId N}}) is working, not filled.
  - An order action that was handed to the venue and then failed without an explicit
    per-order rejection may have been accepted. Resume never re-arms such a row: the
    next staged plan is sized from live positions and cancels optimizer-tagged resting
    orders, so it accounts for the order whether or not it was placed."
  (:require [hyperopen.portfolio.optimizer.coercion :as coercion]))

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
  (when (= :resting (:status row))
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
  [resp]
  (and (= "ok" (:status resp))
       (boolean (some #(and (map? %) (contains? % :error))
                      (response-statuses resp)))))

(defn already-placed-row
  "Row whose resubmission the venue refused as a duplicate cloid: the earlier attempt
  was placed. Its fill size is unknown, so a revert leaves it alone."
  [row resp]
  (-> row
      (dissoc :error :submit-outcome)
      (assoc :status :submitted
             :reason :already-placed
             :response resp)))

(defn sent-order-failure
  "Failed row for an order action that was handed to the venue. `resp` is the venue
  response, or nil when the request failed in transport. An explicit per-order
  rejection proves nothing was placed; any other failure leaves the outcome
  :unknown. The sent cloid is kept on the row whenever the outcome is unknown or the
  row was already retrying under that cloid, so a later Resume can only reuse it."
  [row resp message]
  (let [outcome (if (explicitly-rejected? resp) :rejected :unknown)
        cloid (request-cloid row)
        keep-cloid? (and cloid (or (= :unknown outcome) (some? (:cloid row))))]
    (cond-> (-> row
                (dissoc :cloid)
                (assoc :status :failed
                       :submit-outcome outcome
                       :error {:message message}))
      (some? resp) (assoc :response resp)
      keep-cloid? (assoc :cloid cloid))))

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
