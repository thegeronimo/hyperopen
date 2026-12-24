(ns hyperopen.runtime.effect-adapters.portfolio-optimizer.execution-preflight
  "What happens before the first order of a run is sent. The exchange is asked what is
  open, orders that would fill on top of the new ones are cancelled, and the account is
  asked once more what it holds. Any doubt holds the new orders back."
  (:require [clojure.string :as str]
            [hyperopen.api.default :as api]
            [hyperopen.api.trading.cancel-request :as cancel-request]
            [hyperopen.platform.time-limit :as time-limit]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.application.execution-carryover :as carryover]
            [hyperopen.portfolio.optimizer.application.execution-holdings :as execution-holdings]
            [hyperopen.portfolio.optimizer.application.execution-workflow :as execution-workflow]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.execution-book :as book]))

(def order-gone-message
  "This order is no longer on the book. It filled or was cancelled, so no new one was sent.")

(defn submit-action!
  [submit-order! store target action]
  (apply submit-order!
         (cond-> [store (:owner-address target) action]
           (seq (:options target)) (conj (:options target)))))

(defn submit-actions!
  [submit-order! store target actions]
  (reduce
   (fn [promise action]
     (.then promise
            (fn [responses]
              (-> (submit-action! submit-order! store target action)
                  (.then (fn [resp]
                           (conj responses resp)))))))
   (js/Promise.resolve [])
   actions))

(defn- cancel-failed-message
  [n detail]
  (str "Couldn't cancel " n " resting order" (when (not= 1 n) "s")
       " — no new orders were sent"
       (when-not (str/blank? detail) (str " (" detail ")"))
       ". Cancel " (if (= 1 n) "it" "them") " from the trade ticket, then resume."))

(defn- resolve-cancel-wires
  "Turns each :cancel-orders entry into a wire cancel, split into {:cancels [{:a :o}]
  :twap-cancels [{:a :t}] :unresolved [...]}. Same-session carryover entries carry a
  frozen :asset-id (used directly, robust even if the market metadata later drops out of
  state); a running TWAP entry cancels by twapId. Live-book-recognized entries carry only
  :coin + :oid, so their asset index is resolved from state via the shared cancel-request
  builder (the same resolver manual order cancellation uses). An entry that resolves to
  none of these halts the run — submitting new orders while a stale one may still fill
  is the bug."
  [state entries]
  (reduce (fn [acc entry]
            (let [wires (carryover/carryover-cancels [entry])
                  twap (first (:twap-cancels wires))
                  resolved (or (first (:cancels wires))
                               (when (nil? (:twap-id entry))
                                 (get-in (cancel-request/build-cancel-order-request state entry)
                                         [:action :cancels 0])))]
              (cond
                twap (update acc :twap-cancels conj twap)
                resolved (update acc :cancels conj resolved)
                :else (update acc :unresolved conj entry))))
          {:cancels [] :twap-cancels [] :unresolved []}
          (or entries [])))

(defn- cancel-actions
  [cancels twap-cancels]
  (cond-> (mapv (fn [{:keys [a t]}] {:type "twapCancel" :a a :t t}) twap-cancels)
    (seq cancels) (->> (into [{:type "cancel" :cancels cancels}]))))

(defn- cancel-verdict
  "What the answers to the cancels allow. An order that had left the book already is
  harmless when an earlier run left it. One that is being replaced may have filled, so
  its replacement is held back. Every other order may still be open."
  [plan base responses]
  (let [refused-as-a-whole (some #(when-not (= "ok" (:status %)) %) responses)
        refusals (keep :error (mapcat execution/response-statuses responses))
        still-open (remove cancel-request/missing-order-text? refusals)]
    (cond
      (some? refused-as-a-whole)
      {:ok? false
       :cancellations (assoc base :status :failed)
       :message (cancel-failed-message
                 (:requested base)
                 (execution-workflow/order-error-message refused-as-a-whole))}

      (seq still-open)
      {:ok? false
       :cancellations (assoc base :status :failed)
       :message (cancel-failed-message (count still-open) (first still-open))}

      (and (= :amend (:kind plan)) (seq refusals))
      {:ok? false
       :order-gone? true
       :cancellations (assoc base :status :failed)
       :message order-gone-message}

      :else
      {:ok? true
       :cancellations (assoc base :status :ok)})))

(defn- cancel-stale-orders!
  "Cancels the plan's :cancel-orders before any new order is released, so that none of
  them can fill on top of the new run and over-allocate the account. A cancel can be
  repeated without harm. Resolves to
  {:ok? <bool> :message <halt reason> :cancellations <audit entry for the ledger>}.

  A refusal, a thrown error, or an entry we cannot build a wire cancel for (missing asset
  index / oid) halts the run: submitting anyway would recreate exactly the bug this
  cancellation prevents."
  [submit-order! store target plan]
  (let [entries (:cancel-orders plan)]
    (if-not (seq entries)
      (js/Promise.resolve {:ok? true :cancellations nil})
      (let [{:keys [cancels twap-cancels unresolved]} (resolve-cancel-wires @store entries)
            twap-ids (vec (keep :twap-id entries))
            base (cond-> {:requested (count entries) :oids (vec (keep :oid entries))}
                   (seq twap-ids) (assoc :twap-ids twap-ids))
            failed (fn [detail]
                     {:ok? false
                      :cancellations (assoc base :status :failed)
                      :message (cancel-failed-message (count entries) detail)})]
        (if (seq unresolved)
          (js/Promise.resolve (failed "couldn't resolve their market ids"))
          (-> (submit-actions! submit-order! store
                               (assoc-in target [:options :harmless-to-repeat?] true)
                               (cancel-actions cancels twap-cancels))
              (.then #(cancel-verdict plan base %))
              (.catch #(failed (execution-workflow/error-message %)))))))))

(defn request-holdings!
  "What the exchange says `address` holds right now, for the venues and tokens that
  execution-holdings/needed-reads names. Never an earlier answer."
  [address {:keys [venues spot?]}]
  (let [venues (vec venues)
        fresh (fn [& parts]
                {:cache-ttl-ms 0
                 :dedupe-key (into [:holdings-before-sending (js/Symbol)] parts)})]
    (-> (js/Promise.all
         (into-array
          (cons (if spot?
                  (api/request-spot-clearinghouse-state! address (fresh :spot))
                  (js/Promise.resolve nil))
                (map #(api/request-clearinghouse-state! address (not-empty %) (fresh %))
                     venues))))
        (.then (fn [answers]
                 {:spot-state (aget answers 0)
                  :states-by-venue (zipmap venues (rest (array-seq answers)))})))))

(defn- held-back-reason!
  "Promise of :changed or :unknown when what the account holds right now does not bear out
  the orders in `rows`, else of nil."
  [request-holdings! state account-address rows]
  (if-let [needed (execution-holdings/needed-reads rows)]
    (-> (js/Promise.resolve nil)
        (.then #(time-limit/within book/longest-read-ms
                                   "The positions could not be read."
                                   (request-holdings! account-address needed)))
        (.then (fn [answers]
                 (cond
                   (not (execution-holdings/complete-answers? needed answers))
                   :unknown

                   (seq (execution-holdings/moved-rows
                         (execution-holdings/portfolio-from-answers state answers)
                         rows))
                   :changed)))
        (.catch (constantly :unknown)))
    (js/Promise.resolve nil)))

(defn- bears-out!
  "`cleared` when the positions of the account bear out the orders in `rows`, otherwise
  why nothing is sent."
  [request-holdings! state account-address rows cleared]
  (.then (held-back-reason! request-holdings! state account-address rows)
         (fn [reason]
           (if (nil? reason)
             cleared
             (assoc cleared
                    :ok? false
                    :message (execution-holdings/held-back-message
                              reason
                              (some? (:cancellations cleared))))))))

(defn clear-the-way!
  "Resolves to {:ok? true} once the orders in `rows` may be sent, otherwise to {:ok? false
  :message why-not}. Either may carry :cancellations for the ledger. `:order-gone?` says
  that the order to be replaced had left the book. `state` is the one in which `plan` was
  confirmed for the account in `target`."
  [{:keys [submit-order! request-open-orders! request-holdings!]}
   store
   {:keys [state target plan rows started-at-ms]}]
  (let [account-address (:account-address target)]
    (-> (book/check! request-open-orders!
                     store
                     {:state state
                      :account-address account-address
                      :plan plan
                      :asked-at-ms started-at-ms})
        (.then (fn [{:keys [ok? plan] :as checked}]
                 (if ok?
                   (cancel-stale-orders! submit-order! store target plan)
                   checked)))
        (.then (fn [{:keys [ok?] :as cleared}]
                 (if ok?
                   (bears-out! request-holdings! state account-address rows cleared)
                   cleared))))))
