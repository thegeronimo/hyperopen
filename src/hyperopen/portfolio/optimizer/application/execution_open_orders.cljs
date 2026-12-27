(ns hyperopen.portfolio.optimizer.application.execution-open-orders
  "The open orders and running TWAPs that would fill on top of a plan. What earlier runs
  left is cancelled before the plan is sent. About everything else the trader decides."
  (:require [clojure.string :as str]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.application.execution-account :as execution-account]
            [hyperopen.portfolio.optimizer.application.execution-carryover :as carryover]
            [hyperopen.portfolio.optimizer.application.execution-cloid :as cloid]
            [hyperopen.portfolio.optimizer.application.execution-holdings :as execution-holdings]
            [hyperopen.portfolio.optimizer.application.spot-token-labels :as spot-token-labels]
            [hyperopen.portfolio.optimizer.coercion :as coercion]
            [hyperopen.portfolio.optimizer.contracts :as contracts]))

(defn- distinct-entries
  [entries]
  (:out (reduce (fn [{:keys [seen] :as acc} entry]
                  (let [k (str (carryover/entry-key entry))]
                    (if (contains? seen k)
                      acc
                      (-> acc
                          (update :seen conj k)
                          (update :out conj entry)))))
                {:seen #{} :out []}
                entries)))

(defn- id-and-twap
  "One entry of a list of running TWAPs, which names the id before the TWAP or in it, as
  [id twap]."
  [entry]
  (if (map? entry)
    [(some entry [:twapId :twap-id :id])
     (if (map? (:state entry)) (:state entry) entry)]
    entry))

(defn- running-twap
  [entry]
  (let [[twap-id twap] (id-and-twap entry)]
    (when (and (some? twap-id)
               (map? twap)
               (coercion/non-blank-text (:coin twap)))
      {:twap-id twap-id
       :coin (coercion/non-blank-text (:coin twap))
       :side (:side twap)
       :sz (:sz twap)
       :executed-sz (:executedSz twap)})))

(defn- running-twaps
  "Every running TWAP of the traded account that the app knows of. The live list knows how
  much each has traded, but names only those on the main venue."
  [state]
  (let [found (get-in state contracts/execution-working-twaps-path)]
    (distinct-entries
     (keep running-twap
           (concat (get-in state [:orders :twap-states])
                   (when-not (execution-account/not-traded? state found)
                     (:twaps found)))))))

(defn- assets
  "The assets that `plan` has a say in, each under the :coin that the exchange uses for
  its market, with the :asset-id that a cancel takes, and :ready? when there is an order
  for it."
  [state plan]
  (let [market-by-key (get-in state [:asset-selector :market-by-key])]
    (into []
          (comp (remove #(= :excluded-from-optimization (:reason %)))
                (map (fn [row]
                       (let [market (execution/row-market market-by-key row)]
                         {:coin (execution/traded-coin market row)
                          :asset-id (execution/market-asset-idx market)
                          :ready? (= :ready (:status row))}))))
          (:rows plan))))

(defn- twaps-on
  "The running TWAPs on `assets`, each with the :asset-id that cancelling it takes."
  [state assets]
  (let [asset-by-coin (into {} (map (juxt :coin identity)) assets)]
    (into []
          (keep (fn [{:keys [coin] :as twap}]
                  (when-let [{:keys [asset-id]} (get asset-by-coin coin)]
                    (assoc twap :asset-id asset-id))))
          (running-twaps state))))

(defn- with-names
  "`entries`, each with the `:name` of its asset. The exchange calls most tokens by a
  number."
  [state entries]
  (let [spot-names (delay (spot-token-labels/resolver (get-in state [:spot :meta])))]
    (mapv (fn [{:keys [coin] :as entry}]
            (assoc entry :name
                   (or (when (spot-token-labels/at-reference? coin)
                         (:base (spot-token-labels/display-fields @spot-names coin nil)))
                       coin)))
          entries)))

(defn- orders-of-runs
  "The orders and TWAPs that earlier runs left working."
  [state optimizer-owned]
  (distinct-entries
   (concat (carryover/live-resting-carryover
            state
            (get-in state contracts/execution-resting-carryover-path))
           optimizer-owned)))

(defn overlap
  "{:own :others}. `:own` are the orders and TWAPs that earlier runs left, except on the
  assets that `plan` leaves alone because the run it goes on from dealt with them.
  `:others` are those that nothing shows the optimizer placed: orders on the assets that
  the plan has an order for and, because a TWAP carries no tag, TWAPs on any of its
  assets. A revert only undoes fills, so nothing that is open concerns it."
  [state plan]
  (if (= :revert (:kind plan))
    {:own [] :others []}
    (let [assets (assets state plan)
          {:keys [optimizer-owned untagged-overlap]}
          (cloid/classify-overlap (cloid/live-open-orders state) (filter :ready? assets))
          left-by-runs (orders-of-runs state optimizer-owned)
          known (into #{} (map carryover/entry-key) left-by-runs)
          kept-coins (set (:kept-coins plan))]
      {:own (filterv #(not (contains? kept-coins (execution/coin-for-row %))) left-by-runs)
       :others (->> (into (vec untagged-overlap)
                          (twaps-on state (remove (comp kept-coins :coin) assets)))
                    (remove #(contains? known (carryover/entry-key %)))
                    (with-names state))})))

(defn- entry-keys
  [entries]
  (into #{} (map carryover/entry-key) entries))

(defn with-cancels
  "`plan` with everything that must be cancelled before its orders are sent, looked up
  now, so that an order which filled in the meantime is left alone. `chosen` holds the
  keys of the orders of others that the trader picked. `:shown-orders` notes which ones
  there were to pick from."
  [state plan chosen]
  (let [{:keys [own others]} (overlap state plan)
        cancels (into own (filter #(get chosen (carryover/entry-key %))) others)]
    (cond-> (assoc plan :shown-orders (entry-keys others))
      (seq cancels) (assoc :cancel-orders cancels))))

(def ^:private working-statuses
  #{"activated" "waitingForTrigger"})

(defn- working?
  [row]
  (contains? working-statuses (get-in row [:status :status])))

(defn working-twaps
  "The TWAPs in `history` that trade or wait for their trigger, as [id twap]. `history` has
  a row for each change in the status of a TWAP, the newest first. It does not say how
  much a running one has traded."
  [history]
  (let [ended (into #{} (comp (remove working?) (map :twapId)) history)]
    (->> (reverse history)
         (filter #(and (working? %)
                       (some? (:twapId %))
                       (not (contains? ended (:twapId %)))))
         (into {} (map (juxt :twapId :state)))
         (mapv (fn [[twap-id twap]]
                 [twap-id (dissoc twap :executedSz)])))))

(defn venues
  "The venues on which open orders can add to `plan`, \"\" for the main one, which
  answers for tokens as well."
  [plan]
  (into (sorted-set "")
        (map (comp execution-holdings/venue :instrument-id))
        (:rows plan)))

(defn complete-answers?
  [plan {:keys [orders-by-venue twap-history]}]
  (and (every? #(sequential? (get orders-by-venue %)) (venues plan))
       (sequential? twap-history)))

(defn checked-against-the-book
  "`state` holds what the exchange has just said is open. `:plan` also cancels what
  earlier runs left and `plan` did not know of. `:unseen` are orders and TWAPs of others
  that would add to the plan and were not there to pick from."
  [state plan]
  (let [{:keys [own others]} (overlap state plan)
        cancelled (entry-keys (:cancel-orders plan))
        shown (into cancelled (:shown-orders plan))
        found (remove (comp cancelled carryover/entry-key) own)]
    {:plan (cond-> plan
             (seq found) (update :cancel-orders #(into (vec %) found)))
     :unseen (filterv (complement (comp shown carryover/entry-key)) others)}))

(def unknown-message
  "Your open orders could not be checked. No orders were sent. Try again in a moment.")

(defn- listed
  [words]
  (if-let [more (butlast words)]
    (str (str/join ", " more) " and " (last words))
    (first words)))

(def ^:private most-assets-named 3)

(defn unseen-message
  [unseen]
  (let [assets (distinct (map :name unseen))
        left-out (- (count assets) most-assets-named)]
    (str "You have open orders on "
         (listed (cond-> (vec (take most-assets-named assets))
                   (pos? left-out) (conj (str left-out " more"))))
         " that were not shown here before. They would add to this rebalance, so no orders"
         " were sent. Choose which to cancel, then resume.")))
