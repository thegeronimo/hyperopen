(ns hyperopen.runtime.effect-adapters.portfolio-optimizer.execution-book
  "Asks the exchange what is open on an account. After a reload the app may not have read
  that yet, and it is never told of the TWAPs that run on the named venues."
  (:require [hyperopen.api.default :as api]
            [hyperopen.api.default.state :as api-state]
            [hyperopen.api.gateway.orders :as order-gateway]
            [hyperopen.api.projections.orders :as order-projections]
            [hyperopen.platform.time-limit :as time-limit]
            [hyperopen.portfolio.optimizer.application.execution-account :as execution-account]
            [hyperopen.portfolio.optimizer.application.execution-open-orders :as open-orders]
            [hyperopen.portfolio.optimizer.contracts :as contracts]))

(def longest-read-ms 20000)

(defn- never-an-earlier-answer
  [& parts]
  {:cache-ttl-ms 0
   :dedupe-key (into [:open-orders-before-sending (js/Symbol)] parts)})

(defn request-twap-history!
  [address]
  (order-gateway/request-twap-history! {:post-info! api-state/post-info!}
                                       address
                                       (never-an-earlier-answer :twaps)))

(defn request-open-orders!
  "Promise of {:orders-by-venue {venue orders} :twap-history rows}, what the exchange says
  right now about `address`."
  [address venues]
  (let [venues (vec venues)]
    (-> (js/Promise.all
         (into-array
          (cons (request-twap-history! address)
                (map #(api/request-frontend-open-orders!
                       address
                       (assoc (never-an-earlier-answer %) :dex %))
                     venues))))
        (.then (fn [answers]
                 {:twap-history (aget answers 0)
                  :orders-by-venue (zipmap venues (rest (array-seq answers)))})))))

(defn- with-twaps
  [state account-address twap-history]
  (assoc-in state contracts/execution-working-twaps-path
            {:account-address account-address
             :twaps (open-orders/working-twaps twap-history)}))

(defn- with-answers
  [state account-address asked-at-ms {:keys [orders-by-venue twap-history]}]
  (reduce-kv #(order-projections/apply-open-orders-success %1 %2 %3 asked-at-ms)
             (with-twaps state account-address twap-history)
             orders-by-venue))

(defn- without-orders
  [state]
  (-> state
      (update :orders dissoc
              :open-orders :open-orders-snapshot :open-orders-snapshot-by-dex :twap-states)
      (update :webdata2 dissoc :openOrders)))

(defn- shown?
  [state account-address]
  (not (execution-account/not-shown? state {:account-address account-address})))

(defn- compared
  [store {:keys [state account-address plan asked-at-ms]} answers]
  (let [note #(with-answers % account-address asked-at-ms answers)
        {:keys [unseen plan]} (open-orders/checked-against-the-book
                               (note (without-orders state))
                               plan)]
    (swap! store #(cond-> % (shown? % account-address) note))
    (if (seq unseen)
      {:ok? false :message (open-orders/unseen-message unseen)}
      {:ok? true :plan plan})))

(defn check!
  "Looks at everything that is open on `account-address` before `plan` is sent. Resolves
  to {:ok? true :plan plan}, where the plan also cancels what the app did not know that
  earlier runs had left, or to {:ok? false :message why-not}. `state` is the one in which
  the plan was confirmed."
  [request-open-orders! store {:keys [account-address plan] :as run}]
  (if (contains? #{:amend :revert} (:kind plan))
    (js/Promise.resolve {:ok? true :plan plan})
    (-> (js/Promise.resolve nil)
        (.then #(time-limit/within longest-read-ms
                                   open-orders/unknown-message
                                   (request-open-orders! account-address
                                                         (open-orders/venues plan))))
        (.then (fn [answers]
                 (if (open-orders/complete-answers? plan answers)
                   (compared store run answers)
                   {:ok? false :message open-orders/unknown-message})))
        (.catch (constantly {:ok? false :message open-orders/unknown-message})))))

(defn note-working-twaps!
  "Reads which TWAPs of `account-address` are running, for the list that the trader picks
  from. Without an answer the list stays as it is."
  [request-twap-history! store account-address]
  (-> (request-twap-history! account-address)
      (.then (fn [twap-history]
               (when (sequential? twap-history)
                 (swap! store #(cond-> %
                                 (shown? % account-address)
                                 (with-twaps account-address twap-history))))))
      (.catch (constantly nil))))
