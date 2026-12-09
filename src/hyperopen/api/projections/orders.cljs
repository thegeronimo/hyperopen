(ns hyperopen.api.projections.orders
  (:require [hyperopen.account.chart-fill-history :as chart-fill-history]
            [hyperopen.account.context :as account-context]
            [hyperopen.account.rest-fill-aggregates :as rest-fill-aggregates]
            [hyperopen.api.errors :as api-errors]
            [hyperopen.order.cancel-guard :as cancel-guard]))

(defn- normalized-error
  [err]
  (api-errors/normalize-error err))

(def open-orders-snapshot-requested-at-path
  [:orders :open-orders-snapshot-requested-at-ms-by-dex])

(defn- stamp-dex-snapshot-request
  [state dex requested-at-ms]
  (cond
    (number? requested-at-ms)
    (assoc-in state (conj open-orders-snapshot-requested-at-path dex) requested-at-ms)

    (contains? (get-in state open-orders-snapshot-requested-at-path) dex)
    (update-in state open-orders-snapshot-requested-at-path dissoc dex)

    :else state))

(defn apply-open-orders-success
  "Stores an open-orders snapshot. `requested-at-ms` is when the request for a named-dex
   snapshot was sent; a snapshot stored without it carries no request time."
  ([state dex rows]
   (apply-open-orders-success state dex rows nil))
  ([state dex rows requested-at-ms]
   (let [rows* (cancel-guard/prune-open-order-payload
                rows
                (cancel-guard/state-guard-entries state))
         state* (assoc-in state [:orders :open-orders-hydrated?] true)]
     (if (and dex (not= dex ""))
       (-> state*
           (assoc-in [:orders :open-orders-snapshot-by-dex dex] rows*)
           (stamp-dex-snapshot-request dex requested-at-ms))
       (assoc-in state* [:orders :open-orders-snapshot] rows*)))))

(defn apply-open-orders-error
  [state err]
  (let [{:keys [message category]} (normalized-error err)]
    (-> state
        (assoc-in [:orders :open-error] message)
        (assoc-in [:orders :open-error-category] category))))

(defn apply-user-fills-success
  "With `requested-address`, also seeds the chart's own uncapped fill history
  (see chart-fill-history) — but only when the request was for the account
  that is effective now: that history is a union of pages, so a late response
  for a previous account would otherwise stay mixed in for the session."
  ([state rows]
   (assoc-in state [:orders :fills] (rest-fill-aggregates/mark-rest-rows rows)))
  ([state requested-address rows]
   (let [effective (account-context/effective-account-address state)]
     (cond-> (assoc-in state [:orders :fills] (rest-fill-aggregates/mark-rest-rows rows))
       (and (some? (chart-fill-history/normalize-address requested-address))
            (= (chart-fill-history/normalize-address requested-address)
               (chart-fill-history/normalize-address effective)))
       (chart-fill-history/apply-snapshot effective rows {:rest-page? true})))))

(defn apply-user-fills-error
  [state err]
  (let [{:keys [message category]} (normalized-error err)]
    (-> state
        (assoc-in [:orders :fills-error] message)
        (assoc-in [:orders :fills-error-category] category))))
