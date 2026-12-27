(ns hyperopen.startup.runtime.account-bootstrap
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.account.surface-service :as account-surface-service]
            [hyperopen.platform :as platform]
            [hyperopen.startup.runtime.account-state :as account-state]
            [hyperopen.startup.runtime.support :as support]
            [hyperopen.subaccounts.saved-selection :as saved-selection]))

(defn- next-order-history-request-id
  [state]
  (inc (get-in state [:account-info :order-history :request-id] 0)))

(defn- invalidate-order-history-request
  [state]
  (-> state
      (assoc-in [:account-info :order-history :request-id]
                (next-order-history-request-id state))
      (assoc-in [:account-info :order-history :loading?] false)
      (assoc-in [:account-info :order-history :error] nil)
      (assoc-in [:account-info :order-history :loaded-at-ms] nil)
      (assoc-in [:account-info :order-history :loaded-for-address] nil)
      (assoc-in [:orders :order-history] [])))

(defn- prefetch-order-history!
  [{:keys [store fetch-historical-orders!]}]
  (when (fn? fetch-historical-orders!)
    (let [request-id (next-order-history-request-id @store)]
      (swap! store
             (fn [state]
               (-> state
                   (assoc-in [:account-info :order-history :request-id] request-id)
                   (assoc-in [:account-info :order-history :loading?] true)
                   (assoc-in [:account-info :order-history :error] nil)
                   (assoc-in [:account-info :order-history :loaded-at-ms] nil)
                   (assoc-in [:account-info :order-history :loaded-for-address] nil))))
      (fetch-historical-orders! store request-id {:priority :low}))))

(def ^:private default-startup-funding-history-lookback-ms
  (* 7 24 60 60 1000))

(defn- normalize-startup-funding-history-lookback-ms
  [value]
  (if (number? value)
    (max 0 (js/Math.floor value))
    default-startup-funding-history-lookback-ms))

(defn- startup-funding-history-request-opts
  [startup-funding-history-lookback-ms]
  (let [end-time-ms (platform/now-ms)
        lookback-ms (normalize-startup-funding-history-lookback-ms
                     startup-funding-history-lookback-ms)]
    {:priority :high
     :start-time-ms (max 0 (- end-time-ms lookback-ms))
     :end-time-ms end-time-ms}))

(def ^:private left-early-account
  {:address nil})

(defn- cancel-surface-retries!
  [{:keys [cancel-surface-retries!]}]
  (when (fn? cancel-surface-retries!)
    (cancel-surface-retries!)))

(defn clear-disconnected-account-state!
  [{:keys [store
           address
           unsubscribe-user!
           stop-user-vault-equity-poller!]
    :as deps}]
  (when address
    (when (fn? unsubscribe-user!)
      (unsubscribe-user! address)))
  (when (fn? stop-user-vault-equity-poller!)
    (stop-user-vault-equity-poller!))
  (cancel-surface-retries! deps)
  (support/swap-startup-state! deps
                               (fn [startup-state]
                                 (cond-> (assoc startup-state :bootstrapped-address nil)
                                   (:early-account startup-state)
                                   (assoc :early-account left-early-account))))
  (swap! store
         (fn [state]
           (-> state
               account-state/reset-account-surface-state
               invalidate-order-history-request))))

(defn stage-b-account-bootstrap!
  [deps]
  (account-surface-service/stage-b-account-bootstrap!
   (assoc deps :resolve-current-address account-context/effective-account-address)))

(defn- drop-previous-account!
  "Clears the account data and notes that those to come are for `address`."
  [{:keys [store address stop-user-vault-equity-poller!] :as deps}]
  (when (fn? stop-user-vault-equity-poller!)
    (stop-user-vault-equity-poller!))
  (cancel-surface-retries! deps)
  (swap! store #(assoc (account-state/reset-account-surface-state %)
                       :account-data-for address)))

(defn- note-failed-early-surface!
  [deps address surface]
  (support/swap-startup-state! deps update :early-account
                               (fn [early-account]
                                 (cond-> early-account
                                   (= address (:address early-account))
                                   (update :requested disj surface)))))

(defn start-visible-account-surfaces!
  "Requests what the Portfolio page shows about `address` before the WebSocket
   first connects. `bootstrap-account-data!` then adds the rest and repeats what
   failed. From the first such start until then, every change of account clears
   the account data, on every page."
  [{:keys [store address local-storage-get]
    :or {local-storage-get platform/local-storage-get}
    :as deps}]
  (let [state @store
        start? (and (some? address)
                    (account-surface-service/portfolio-page? state)
                    (not (saved-selection/pending? state address local-storage-get)))]
    (when (or start? (:early-account (support/startup-state deps)))
      (support/swap-startup-state! deps assoc :early-account
                                   (if start?
                                     {:address address
                                      :requested account-surface-service/visible-surfaces}
                                     left-early-account))
      (drop-previous-account! deps)
      (when start?
        (account-surface-service/bootstrap-visible-account-surfaces!
         (assoc deps :on-surface-failed #(note-failed-early-surface! deps address %)))))))

(defn forget-bootstrapped-account!
  "Has the next `bootstrap-account-data!` start over, for the same account too:
   answers that arrived while another account was shown are lost."
  [deps]
  (support/swap-startup-state! deps assoc :bootstrapped-address nil))

(defn bootstrap-account-data!
  [{:keys [store address fetch-historical-orders!
           startup-funding-history-lookback-ms
           non-visible-account-bootstrap-delay-ms]
    :as deps}]
  (when address
    (when-not (= address (:bootstrapped-address (support/startup-state deps)))
      (let [funding-request-opts
            (startup-funding-history-request-opts
             startup-funding-history-lookback-ms)
            portfolio-performance-route?
            (account-surface-service/portfolio-performance-metrics-route? @store)
            early-account (:early-account (support/startup-state deps))
            started-early? (= address (:address early-account))]
        (support/swap-startup-state! deps assoc
                                     :bootstrapped-address address
                                     :early-account nil)
        (if started-early?
          (cancel-surface-retries! deps)
          (drop-previous-account! deps))
        (when-not portfolio-performance-route?
          (prefetch-order-history! {:store store
                                    :fetch-historical-orders! fetch-historical-orders!}))
        (account-surface-service/bootstrap-account-surfaces!
         (cond-> (assoc deps
                        :startup-funding-request-opts funding-request-opts
                        :resolve-current-address account-context/effective-account-address)
           started-early?
           (assoc :requested-surfaces (:requested early-account))

           portfolio-performance-route?
           (assoc :defer-non-visible-account-surfaces? true
                  :non-visible-account-bootstrap-delay-ms
                  (support/route-aware-delay-ms non-visible-account-bootstrap-delay-ms)
                  :set-timeout-fn
                  (fn [f delay-ms]
                    (platform/set-timeout! f delay-ms)))))))))
