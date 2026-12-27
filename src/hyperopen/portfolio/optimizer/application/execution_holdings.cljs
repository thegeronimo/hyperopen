(ns hyperopen.portfolio.optimizer.application.execution-holdings
  "Ties each order to the size that was held when its quantity was worked out. The order
  is right only as long as that size is held. Once it has filled, or the position moved
  for any other reason, sending it would trade too much."
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.portfolio.optimizer.application.current-portfolio :as current-portfolio]
            [hyperopen.portfolio.optimizer.application.holdings-readiness :as holdings-readiness]
            [hyperopen.portfolio.optimizer.coercion :as coercion]))

(def positions-changed-message
  "Your positions changed since these orders were worked out. Run the optimizer again.")

(defn held-back-message
  "What to say when the check right before sending stopped the orders. `reason` is
  :changed or :unknown. `cancelled?` says that earlier orders were cancelled before it."
  [reason cancelled?]
  (str (if (= :changed reason)
         "Your positions changed since these orders were worked out."
         "Your positions could not be checked.")
       (if cancelled?
         " The earlier orders were cancelled and no new ones were sent."
         " No orders were sent.")
       (if (= :changed reason)
         " Run the optimizer again."
         " Try again in a moment.")))

(def ^:private tolerated-share
  0.01)

(defn- signed-sizes
  [portfolio]
  (into {}
        (map (juxt :instrument-id :signed-size))
        (:exposures portfolio)))

(defn- held-size
  "Zero for an asset the account does not hold, nil when its size is not known."
  [sizes instrument-id]
  (if (contains? sizes instrument-id)
    (coercion/parse-float-number (get sizes instrument-id))
    0))

(defn- ready?
  [row]
  (= :ready (:status row)))

(defn- checkable?
  [row]
  (and (ready? row)
       (number? (:held-size row))))

(defn with-held-sizes
  "Notes on each order of `plan` the size that `portfolio` holds of its asset."
  [plan portfolio]
  (if-not (map? portfolio)
    plan
    (let [sizes (signed-sizes portfolio)]
      (update plan :rows
              (partial mapv (fn [row]
                              (let [held (held-size sizes (:instrument-id row))]
                                (cond-> row
                                  (and (ready? row) (some? held))
                                  (assoc :held-size held)))))))))

(defn after-fill
  "The size held of the asset of `row` once `filled` of its order has traded, or nil
  when it was not noted."
  [{:keys [held-size side]} filled]
  (when (and (number? held-size) (number? filled))
    (if (= :sell side)
      (- held-size filled)
      (+ held-size filled))))

(defn- moved?
  [sizes {:keys [held-size instrument-id quantity]}]
  (> (js/Math.abs (- (or (coercion/parse-float-number (get sizes instrument-id)) 0)
                     held-size))
     (* tolerated-share (js/Math.abs (or quantity 0)))))

(defn moved-rows
  "The orders whose position in `portfolio` is not the one they were worked out for."
  [portfolio rows]
  (let [sizes (signed-sizes portfolio)]
    (filterv #(and (checkable? %) (moved? sizes %)) rows)))

(defn changed-refusal
  "Why the orders of `plan` are out of date going by the account data at hand, or nil.
  Data that has not arrived proves nothing, and neither does being signed out."
  [state plan]
  (let [rows (filterv checkable? (:rows plan))]
    (when (and (seq rows)
               (some? (account-context/effective-account-address state))
               (not (holdings-readiness/positions-missing? state rows))
               (seq (moved-rows (current-portfolio/current-portfolio-snapshot state) rows)))
      positions-changed-message)))

(defn venue
  "The perp venue of an asset, \"\" for the main one and for everything that is no perp."
  [instrument-id]
  (or (second (re-matches #"perp:([^:]+):.+" (str instrument-id)))
      ""))

(defn- token?
  [row]
  (= :spot (:instrument-type row)))

(defn needed-reads
  "The parts of an account that show what it holds of the assets in `rows`, or nil when
  no order needs the check: {:venues perp venues, \"\" for the main one, :spot? true
  for tokens}."
  [rows]
  (when-let [checked (seq (filter checkable? rows))]
    {:venues (into (sorted-set)
                   (comp (remove token?) (map (comp venue :instrument-id)))
                   checked)
     :spot? (boolean (some token? checked))}))

(defn complete-answers?
  [{:keys [venues spot?]} {:keys [states-by-venue spot-state]}]
  (and (every? #(sequential? (:assetPositions (get states-by-venue %))) venues)
       (or (not spot?)
           (sequential? (:balances spot-state)))))

(defn portfolio-from-answers
  "The holdings that fresh answers of the exchange show, named the way `state` names
  its assets."
  [state {:keys [states-by-venue spot-state]}]
  (current-portfolio/current-portfolio-snapshot
   (-> state
       (assoc-in [:webdata2 :clearinghouseState] (get states-by-venue ""))
       (assoc :perp-dex-clearinghouse (dissoc states-by-venue ""))
       (assoc-in [:spot :clearinghouse-state] spot-state))))
