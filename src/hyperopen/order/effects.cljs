(ns hyperopen.order.effects
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.account.surface-service :as account-surface-service]
            [hyperopen.api.default :as api]
            [hyperopen.api.market-metadata.facade :as market-metadata]
            [hyperopen.api.promise-effects :as promise-effects]
            [hyperopen.api.projections :as api-projections]
            [hyperopen.telemetry :as telemetry]
            [hyperopen.order.effects.cancel :as cancel]
            [hyperopen.order.effects.position-requests :as position-requests]
            [hyperopen.order.effects.spot-refresh :as spot-refresh]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.order.cancel-guard :as cancel-guard]
            [hyperopen.order.submit-answer :as submit-answer]
            [hyperopen.order.toast-payloads :as toast-payloads]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.platform.time-limit :as time-limit]))

(defn prune-canceled-open-orders
  [state request]
  (let [cancel-entries (cancel-guard/cancel-request-guard-entries request)]
    (cancel-guard/prune-open-order-sources state cancel-entries)))

(defn- current-order-account-address
  [state]
  (or (account-context/effective-account-address state)
      (get-in state [:wallet :address])))

(defn- active-wallet-address?
  [state address]
  (let [wallet-address (current-order-account-address state)
        address* (account-context/normalize-address address)
        wallet-address* (account-context/normalize-address wallet-address)]
    (if (and address* wallet-address*)
      (= address* wallet-address*)
      (= address wallet-address))))

(defn- for-active-address
  "`apply-fn`, changing nothing once `address` is no longer active."
  [address apply-fn]
  (fn [state & args]
    (if (active-wallet-address? state address)
      (apply apply-fn state args)
      state)))

(defn- apply-open-orders-success-for-active-address
  [store address dex requested-at-ms]
  (fn [payload]
    (swap! store
           (for-active-address address api-projections/apply-open-orders-success)
           dex payload requested-at-ms)
    payload))

(defn- apply-open-orders-error-for-active-address
  [store address]
  (promise-effects/apply-error-and-reject
   store
   (for-active-address address api-projections/apply-open-orders-error)))

(defn- refresh-open-orders-snapshot!
  [store address dex opts]
  (let [requested-at-ms (.now js/Date)]
    (-> (api/request-frontend-open-orders! address
                                           (cond-> (or opts {})
                                             (and dex (not= dex "")) (assoc :dex dex)))
        (.then (apply-open-orders-success-for-active-address
                store address dex requested-at-ms))
        (.catch (apply-open-orders-error-for-active-address store address)))))

(defn- refresh-default-clearinghouse-snapshot!
  [store address opts]
  (-> (api/request-clearinghouse-state! address nil opts)
      (.then (fn [data]
               (swap! store
                      (fn [state]
                        (if (= address (current-order-account-address state))
                          (assoc-in state [:webdata2 :clearinghouseState] data)
                          state)))))
      (.catch (fn [err]
                (telemetry/log! "Error refreshing default clearinghouse state after order mutation:" err)))))

(defn- refresh-perp-dex-clearinghouse-snapshot!
  [store address dex opts]
  (-> (api/request-clearinghouse-state! address dex opts)
      (.then (promise-effects/apply-success-and-return
              store
              (for-active-address address api-projections/apply-perp-dex-clearinghouse-success)
              dex))
      (.catch (promise-effects/apply-error-and-reject
               store
               (for-active-address address api-projections/apply-perp-dex-clearinghouse-error)))))

(defn- ensure-perp-dex-metadata!
  [store opts]
  (market-metadata/ensure-and-apply-perp-dex-metadata!
   {:store store
    :ensure-perp-dexs-data! api/ensure-perp-dexs-data!
    :apply-perp-dexs-success api-projections/apply-perp-dexs-success
    :apply-perp-dexs-error api-projections/apply-perp-dexs-error}
   opts))

(defn refresh-account-surfaces-after-order-mutation!
  [store address & [{:keys [refresh-spot?]}]]
  (account-surface-service/refresh-after-order-mutation!
   {:store store
    :address address
    :ensure-perp-dexs! ensure-perp-dex-metadata!
    :refresh-open-orders! refresh-open-orders-snapshot!
    :refresh-default-clearinghouse! refresh-default-clearinghouse-snapshot!
    :refresh-spot-clearinghouse! spot-refresh/refresh-spot-clearinghouse-snapshot!
    :refresh-perp-dex-clearinghouse! refresh-perp-dex-clearinghouse-snapshot!
    :refresh-spot? refresh-spot?
    :resolve-current-address current-order-account-address
    :log-fn telemetry/log!}))

(defn- margin-mode-sync-error-message
  [error-text]
  (str "Margin mode update failed: " error-text))

(defn- pre-submit-outcome
  [exchange-response-error resp]
  (if (= "ok" (:status resp))
    {:ok? true}
    (let [error-text (str (exchange-response-error resp))]
      {:ok? false
       :error-text error-text
       :toast-message (margin-mode-sync-error-message error-text)})))

(defn- spectate-mode-precondition-error
  [state]
  (account-context/mutations-blocked-message state))

(defn- update-order-submit-runtime
  [state error-text]
  (-> state
      (assoc-in [:order-form-runtime :submitting?] false)
      (assoc-in [:order-form-runtime :error] error-text)))

(defn- ticket-of
  "The market and the account that the order ticket is for."
  [state]
  (account-requests/for-this-account state {:market (:active-asset state)}))

(def ^:private close-popover-error-path
  [:positions-ui :reduce-popover :error])

(defn- settle-ticket!
  "Shows how an order ended in the ticket that it came from. A ticket that is for
  another market or account by now only becomes free again."
  [store ticket error-text]
  (swap! store
         (fn [state]
           (cond-> (assoc-in state [:order-form-runtime :submitting?] false)
             (= ticket (ticket-of state))
             (assoc-in [:order-form-runtime :error] error-text)

             (= account-requests/under-way-message (get-in state close-popover-error-path))
             (assoc-in close-popover-error-path nil)))))

(defn- open-enable-trading-recovery
  ([state]
   (-> state
       (update-order-submit-runtime nil)
       (assoc-in [:wallet :agent :recovery-modal-open?] true)))
  ([state error-text]
   (cond-> (open-enable-trading-recovery state)
     (seq error-text) (assoc-in [:wallet :agent :error] error-text))))

(defn- dispatch-unlock-agent-trading!
  [dispatch! store replay-action request]
  (when (fn? dispatch!)
    (case replay-action
      :actions/submit-unlocked-order-request
      (swap! store update-order-submit-runtime nil)

      :actions/submit-unlocked-cancel-request
      (swap! store assoc-in [:orders :cancel-error] nil)

      nil)
    (dispatch! store nil [[:actions/unlock-agent-trading
                           {:after-success-actions [[replay-action request]]}]])
    true))

(defn- trading-readiness-message
  [agent-status base-message unlock-message waiting-message]
  (case agent-status
    :locked unlock-message
    :unlocking waiting-message
    base-message))

(defn- order-mutation-target
  [state]
  (let [owner-address (or (account-context/owner-address state)
                          (get-in state [:wallet :address]))
        account-address (or (account-context/active-trading-account-address state)
                            owner-address)
        vault-address (account-context/exchange-vault-address state)]
    {:owner-address owner-address
     :account-address account-address
     :vault-address vault-address
     :options (cond-> {}
                vault-address (assoc :vault-address vault-address))}))

(defn- send-for-target!
  [send! store address action options]
  (apply send!
         (cond-> [store address action]
           (seq options) (conj options))))

(defn- refresh-order-surfaces-after-submit!
  [store dispatch! address & [refresh-opts]]
  (refresh-account-surfaces-after-order-mutation! store address refresh-opts)
  (dispatch! store nil [[:actions/refresh-order-history]]))

(def ^:private leverage-not-confirmed-message
  "The exchange did not confirm the leverage and margin mode. The order was not sent, so you can send it again.")

(defn- run-pre-submit-actions!
  [send! request exchange-response-error runtime-error-message]
  (let [pre-actions (->> (:pre-actions request)
                         (filter map?)
                         vec)]
    (letfn [(submit-next! [remaining]
              (if (empty? remaining)
                (js/Promise.resolve {:ok? true})
                (-> (send! (first remaining))
                    (.then (fn [resp]
                             (let [result (pre-submit-outcome exchange-response-error resp)]
                               (if (:ok? result)
                                 (submit-next! (rest remaining))
                                 result))))
                    (.catch (fn [err]
                              (if (account-requests/outcome-unknown? err)
                                {:ok? false
                                 :error-text leverage-not-confirmed-message
                                 :toast-message (account-requests/lasting-notice
                                                 "Order not sent"
                                                 leverage-not-confirmed-message)}
                                (let [error-text (runtime-error-message err)]
                                  {:ok? false
                                   :error-text error-text
                                   :toast-message (margin-mode-sync-error-message error-text)})))))))]
      (submit-next! pre-actions))))

(defn- refuse-order!
  [store show-toast! message]
  (swap! store assoc-in [:order-form-runtime :error] message)
  (show-toast! store :error message)
  nil)

(defn- refuse-order-without-agent!
  [{:keys [dispatch! show-toast!]} store request agent-status]
  (let [message (trading-readiness-message
                 agent-status
                 "Enable trading before submitting orders."
                 "Unlock trading before submitting orders."
                 "Awaiting passkey before submitting orders.")]
    (case agent-status
      :locked
      (when-not (dispatch-unlock-agent-trading!
                 dispatch!
                 store
                 :actions/submit-unlocked-order-request
                 request)
        (refuse-order! store show-toast! message))

      :unlocking
      (refuse-order! store show-toast! message)

      (swap! store open-enable-trading-recovery message))
    nil))

(defn- show-order-answer!
  [{:keys [show-toast!]} store ticket refresh!
   {:keys [ok? placed? success-count error-text toast-message]}]
  (cond
    ok?
    (do
      (settle-ticket! store ticket nil)
      (show-toast! store :success {:toast-surface :order-submitted
                                   :headline "Order submitted"
                                   :subline "Awaiting fill confirmation"
                                   :message "Order submitted."})
      (refresh!))

    (trading-api/enable-trading-recovery-error? error-text)
    (do
      (settle-ticket! store ticket nil)
      (when-not (account-requests/account-changed? @store ticket)
        (swap! store open-enable-trading-recovery)))

    :else
    (do
      (settle-ticket! store ticket error-text)
      (show-toast! store :error toast-message)
      (when (pos? success-count)
        (refresh!))))
  (when placed?
    account-requests/carried-out))

(defn- show-pre-submit-failure!
  [{:keys [show-toast!]} store ticket {:keys [error-text toast-message]}]
  (settle-ticket! store ticket error-text)
  (show-toast! store :error toast-message)
  nil)

(defn- show-order-error!
  [{:keys [runtime-error-message show-toast!]} store ticket refresh! err]
  (let [error-text (runtime-error-message err)]
    (settle-ticket! store ticket error-text)
    (show-toast! store :error
                 (account-requests/failure-notice
                  "Order"
                  (account-requests/failure-text "Order placement failed: " error-text err)
                  err))
    (when (account-requests/outcome-unknown? err)
      (refresh!)
      account-requests/unconfirmed)))

(defn- send-order!
  "Resolves only after the outcome has been shown. An error while showing it is not
  taken for a failed order."
  [{:keys [dispatch! exchange-response-error runtime-error-message show-toast!] :as deps}
   store request {:keys [owner-address account-address options]}]
  (let [ticket (ticket-of @store)
        submit! (time-limit/in-one-go trading-api/submit-order!)
        send! #(send-for-target! submit! store owner-address % options)
        refresh-opts (spot-refresh/order-mutation-refresh-opts request)
        refresh! #(refresh-order-surfaces-after-submit! store dispatch! account-address refresh-opts)]
    (swap! store assoc-in [:order-form-runtime :submitting?] true)
    (-> (run-pre-submit-actions! send! request exchange-response-error runtime-error-message)
        (.then (fn [pre-submit-result]
                 (if (:ok? pre-submit-result)
                   (.then (send! (:action request))
                          (fn [resp]
                            #(show-order-answer! deps store ticket refresh!
                                                 (submit-answer/outcome exchange-response-error request resp))))
                   #(show-pre-submit-failure! deps store ticket pre-submit-result))))
        (.catch (fn [err]
                  #(show-order-error! deps store ticket refresh! err)))
        (.then (fn [show-outcome!]
                 (show-outcome!))))))

(defn api-submit-order
  [{:keys [show-toast!] :as deps} _ store request]
  (let [state @store
        spectate-mode-message (spectate-mode-precondition-error state)
        {:keys [owner-address] :as target} (order-mutation-target state)
        agent-status (get-in state [:wallet :agent :status])]
    (cond
      (seq spectate-mode-message)
      (refuse-order! store show-toast! spectate-mode-message)

      (nil? owner-address)
      (refuse-order! store show-toast! "Connect your wallet before submitting.")

      (not= :ready agent-status)
      (refuse-order-without-agent! deps store request agent-status)

      :else
      (send-order! deps store request target))))

(defn- position-submit-refusal
  [state address {:keys [connect enable unlock waiting]}]
  (let [spectate-mode-message (spectate-mode-precondition-error state)
        agent-status (get-in state [:wallet :agent :status])]
    (cond
      (seq spectate-mode-message) spectate-mode-message
      (nil? address) connect
      (not= :ready agent-status) (trading-readiness-message agent-status enable unlock waiting))))

(defn- position-request-deps
  [{:keys [dispatch!] :as deps} store request refusals]
  (let [state @store
        {:keys [owner-address account-address options]} (order-mutation-target state)]
    (assoc deps
           :store store
           :request request
           :refusal (position-submit-refusal state owner-address refusals)
           :send! #(send-for-target! trading-api/submit-order! store owner-address (:action %) options)
           :refresh! #(refresh-order-surfaces-after-submit! store dispatch! account-address))))

(defn api-submit-position-tpsl
  [{:keys [exchange-response-error] :as deps} _ store request]
  (position-requests/submit-tpsl!
   (assoc (position-request-deps deps store request
                                 {:connect "Connect your wallet before submitting."
                                  :enable "Enable trading before submitting orders."
                                  :unlock "Unlock trading before submitting orders."
                                  :waiting "Awaiting passkey before submitting orders."})
          :outcome-of (partial submit-answer/outcome exchange-response-error request))))

(defn api-submit-position-margin
  [deps _ store request]
  (position-requests/submit-margin!
   (position-request-deps deps store request
                          {:connect "Connect your wallet before updating margin."
                           :enable "Enable trading before updating margin."
                           :unlock "Unlock trading before updating margin."
                           :waiting "Awaiting passkey before updating margin."})))

(def ^:private cancel-refusals
  {:connect "Connect your wallet before cancelling."
   :enable "Enable trading before cancelling orders."
   :unlock "Unlock trading before cancelling orders."
   :waiting "Awaiting passkey before cancelling orders."})

(defn api-cancel-order
  [{:keys [dispatch! prune-canceled-open-orders-fn show-toast!] :as deps} _ store request]
  (let [state @store
        {:keys [owner-address account-address options]} (order-mutation-target state)
        refusal (position-submit-refusal state owner-address cancel-refusals)]
    (cond
      (nil? refusal)
      (cancel/cancel!
       (assoc deps
              :store store
              :request request
              :prune (or prune-canceled-open-orders-fn prune-canceled-open-orders)
              :send! #(send-for-target! trading-api/cancel-order! store owner-address (:action request) options)
              :refresh! #(refresh-order-surfaces-after-submit!
                          store dispatch! account-address
                          (spot-refresh/order-mutation-refresh-opts request))))

      (and (= (:unlock cancel-refusals) refusal)
           (dispatch-unlock-agent-trading! dispatch! store
                                           :actions/submit-unlocked-cancel-request
                                           request))
      nil

      :else
      (do
        (swap! store assoc-in [:orders :cancel-error] refusal)
        (show-toast! store :error refusal)))))
