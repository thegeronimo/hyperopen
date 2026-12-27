(ns hyperopen.order.submit-answer
  "Reads the exchange's answer to orders."
  (:require [clojure.string :as str]
            [hyperopen.order.exchange-errors :as exchange-errors]))

(defn- status-entries
  [resp]
  (let [statuses (get-in resp [:response :data :statuses])
        status (get-in resp [:response :data :status])]
    (cond
      (sequential? statuses) (vec statuses)
      (some? status) [status]
      :else [])))

(defn- status-error
  [idx status-entry]
  (let [error-value (when (map? status-entry)
                      (:error status-entry))]
    (when (some? error-value)
      (let [message (cond
                      (string? error-value) error-value
                      (map? error-value) (or (:message error-value)
                                             (pr-str error-value))
                      :else (str error-value))
            trimmed (str/trim (or message ""))]
        (when (seq trimmed)
          (str "Order " (inc idx) ": " trimmed))))))

(defn- placed?
  "The take profit and the stop loss of an order that was refused wait for nothing."
  [request accepted]
  (if (= "normalTpsl" (get-in request [:action :grouping]))
    (contains? accepted 0)
    (boolean (seq accepted))))

(defn outcome
  "What became of the orders of `request`: `:ok?` when none was refused, otherwise
  `:error-text`, `:toast-message` and the places of those that were not, `:accepted`.
  `:placed?` tells whether at least one is with the exchange now."
  [exchange-response-error request resp]
  (let [statuses (status-entries resp)
        status-errors (vec (keep-indexed status-error statuses))
        success-count (- (count statuses) (count status-errors))]
    (cond
      (not= "ok" (:status resp))
      {:ok? false
       :placed? false
       :success-count 0
       :error-text (str (exchange-response-error resp))
       :toast-message (exchange-errors/submit-error-toast-payload
                       (exchange-response-error resp))}

      (seq status-errors)
      (let [error-detail (str/join "; " status-errors)
            accepted (into #{}
                           (keep-indexed #(when-not (status-error %1 %2) %1))
                           statuses)
            some-placed? (placed? request accepted)]
        {:ok? false
         :placed? some-placed?
         :success-count success-count
         :accepted accepted
         :error-text error-detail
         :toast-message (exchange-errors/submit-error-toast-payload
                         error-detail
                         {:partial? some-placed?})})

      :else
      {:ok? true
       :placed? true
       :success-count success-count})))
