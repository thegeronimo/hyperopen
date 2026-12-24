(ns hyperopen.order.effects.cancel
  "Cancels resting orders and running TWAPs, and shows what became of them."
  (:require [clojure.string :as str]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.api.trading.cancel-request :as cancel-request]
            [hyperopen.order.cancel-guard :as cancel-guard]
            [hyperopen.order.toast-payloads :as toast-payloads]
            [hyperopen.platform :as platform]))

(def longest-hidden-ms
  "An order that is being cancelled is hidden at once. Without an answer by then it is
  shown again, because it may still be on the book."
  2500)

(def ^:private pending-path
  [:orders :pending-cancel-oids])

(defn- hide
  [state oids]
  (cond-> state
    (seq oids) (update-in pending-path #(into (set %) oids))))

(defn- show-again
  [state oids]
  (cond-> state
    (seq oids) (update-in pending-path #(not-empty (reduce disj (set %) oids)))))

(def ^:private missing-status
  {:error "Missing exchange cancel status."})

(defn- status-entries
  "One entry for each of `cancels`."
  [cancels resp]
  (let [{:keys [statuses status]} (get-in resp [:response :data])
        padded #(vec (take (count cancels) (concat % (repeat missing-status))))]
    (cond
      (sequential? statuses) (padded statuses)
      (some? status) (padded [status])
      :else (vec (repeat (count cancels) "success")))))

(defn- error-value
  [entry]
  (cond
    (and (map? entry) (contains? entry :error))
    (:error entry)

    (and (string? entry)
         (not= "success" (str/lower-case (str/trim entry))))
    entry))

(defn- error-text
  "What the exchange has against a cancel, or nil."
  [entry]
  (let [error (error-value entry)]
    (some-> (cond
              (map? error) (or (:message error) (pr-str error))
              (some? error) (str error))
            str/trim
            not-empty)))

(defn- answered?
  [resp]
  (= "ok" (:status resp)))

(defn- refused
  [what error]
  {:error error
   :toast [:error (str what " failed: " error)]})

(defn- orders-outcome
  [exchange-response-error {:keys [action]} resp]
  (let [cancels (vec (:cancels action))
        errors (mapv error-text (status-entries cancels resp))
        refusals (keep-indexed (fn [idx error]
                                 (when (and error (not (cancel-request/missing-order-text? error)))
                                   (str "Order " (inc idx) ": " error)))
                               errors)
        off-the-book (keep-indexed (fn [idx error]
                                     (when (or (nil? error) (cancel-request/missing-order-text? error))
                                       (nth cancels idx)))
                                   errors)
        canceled-count (count (remove some? errors))]
    (cond
      (not (answered? resp))
      (refused "Order cancellation" (str (exchange-response-error resp)))

      (seq refusals)
      (assoc (refused (if (seq off-the-book)
                        "Order cancellation partially"
                        "Order cancellation")
                      (str/join "; " refusals))
             :off-the-book (vec off-the-book))

      :else
      {:off-the-book (vec off-the-book)
       :toast (toast-payloads/cancel-toast canceled-count
                                           (- (count cancels) canceled-count))})))

(defn- twap-outcome
  [exchange-response-error resp]
  (let [{:keys [statuses status]} (get-in resp [:response :data])
        error (some error-text (if (sequential? statuses) statuses [status]))
        still-runs #(assoc (refused "TWAP termination" %) :try-again? true)]
    (cond
      (not (answered? resp))
      (still-runs (str (exchange-response-error resp)))

      (cancel-request/missing-order-text? error)
      {:changed? true :toast [:info toast-payloads/twap-gone-toast-payload]}

      error
      (still-runs error)

      :else
      {:changed? true :toast [:success (toast-payloads/twap-cancel-success-toast-payload)]})))

(defn- show-outcome!
  [{:keys [store request prune show-toast! refresh!]} oids resp
   {:keys [error toast off-the-book changed? try-again?]}]
  (swap! store
         (fn [state]
           (cond-> (-> state
                       (assoc-in [:orders :cancel-error] error)
                       (show-again oids))
             (answered? resp)
             (assoc-in [:orders :cancel-response] resp)

             try-again?
             (cancel-guard/forget-press request)

             (seq off-the-book)
             (-> (cancel-guard/record-canceled-oids off-the-book)
                 (prune {:action (assoc (:action request) :cancels off-the-book)})))))
  (apply show-toast! store toast)
  (when (or changed? (seq off-the-book))
    (refresh!)))

(defn- show-failure!
  [{:keys [store show-toast! refresh! runtime-error-message]} oids what err]
  (let [text (runtime-error-message err)]
    (swap! store #(-> %
                      (assoc-in [:orders :cancel-error] text)
                      (show-again oids)))
    (show-toast! store :error
                 (account-requests/failure-notice
                  what
                  (account-requests/failure-text (str what " failed: ") text err)
                  err))
    (when (account-requests/outcome-unknown? err)
      (refresh!))))

(defn cancel!
  "Sends `request` with `send!`. An order that is gone already counts as cancelled, but is
  not called so: it may have been filled."
  [{:keys [store request send! show-toast! exchange-response-error] :as deps}]
  (let [twap? (= "twapCancel" (get-in request [:action :type]))
        oids (cancel-guard/cancel-request-oids request)
        slow (platform/set-timeout! (fn []
                                      (swap! store show-again oids)
                                      (show-toast! store :info toast-payloads/still-canceling-toast-payload))
                                    longest-hidden-ms)]
    (swap! store #(-> %
                      (cancel-guard/note-press request (platform/now-ms))
                      (hide oids)))
    (-> (send!)
        (.then (fn [resp]
                 (platform/clear-timeout! slow)
                 (show-outcome! deps oids resp
                                (if twap?
                                  (twap-outcome exchange-response-error resp)
                                  (orders-outcome exchange-response-error request resp)))))
        (.catch (fn [err]
                  (platform/clear-timeout! slow)
                  (show-failure! deps oids
                                 (if twap? "TWAP termination" "Order cancellation")
                                 err))))))
