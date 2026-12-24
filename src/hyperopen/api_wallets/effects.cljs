(ns hyperopen.api-wallets.effects
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.api.promise-effects :as promise-effects]
            [hyperopen.api.projections :as api-projections]
            [hyperopen.api-wallets.actions :as api-wallets-actions]
            [hyperopen.api-wallets.application.form-policy :as form-policy]
            [hyperopen.api-wallets.application.ui-state :as ui-state]
            [hyperopen.api-wallets.domain.policy :as policy]
            [hyperopen.wallet.agent-lockbox :as agent-lockbox]
            [hyperopen.wallet.agent-runtime.state-projection :as agent-state]
            [hyperopen.wallet.agent-session :as agent-session]))

(defn- parse-ms
  [value]
  (let [parsed (cond
                 (integer? value) value
                 (and (number? value)
                      (not (js/isNaN value))) value
                 (string? value) (js/parseInt (str/trim value) 10)
                 :else js/NaN)]
    (when (and (number? parsed)
               (not (js/isNaN parsed)))
      (js/Math.floor parsed))))

(defn- load-route-active?
  [store]
  (api-wallets-actions/api-wallet-route?
   (get-in @store [:router :path] "")))

(defn- same-address?
  [left right]
  (= (agent-session/normalize-wallet-address left)
     (agent-session/normalize-wallet-address right)))

(defn- owner-webdata2-from-store
  [state owner-address]
  (let [effective-address (account-context/effective-account-address state)
        snapshot (:webdata2 state)
        server-time-ms (some parse-ms
                             [(:serverTime snapshot)
                              (:server-time snapshot)])]
    (when (and (seq owner-address)
               (same-address? owner-address effective-address)
               (map? snapshot)
               (number? server-time-ms))
      snapshot)))

(defn- refresh-request-opts
  [owner-address now-ms-fn request-kind]
  (let [token (now-ms-fn)]
    {:priority :high
     :cache-ttl-ms 1
     :dedupe-key [request-kind owner-address token]
     :cache-key [request-kind owner-address token]}))

(defn- set-form-error!
  [store message]
  (swap! store assoc-in [:api-wallets-ui :form-error] message))

(defn- dialog
  [state]
  (get-in state [:api-wallets-ui :modal]))

(defn- answer-in-dialog!
  "Changes the state with `f` and `args` while the dialog that asked is still the one on
  screen. One that was closed, or opened for something else since, is left alone."
  [store asked-by f & args]
  (swap! store
         (fn [state]
           (if (identical? asked-by (dialog state))
             (apply f state args)
             state))))

(defn- with-dialog-error
  [state message]
  (-> state
      (assoc-in [:api-wallets-ui :modal :submitting?] false)
      (assoc-in [:api-wallets-ui :modal :error] message)))

(defn- with-dialog-closed
  [state]
  (-> state
      (assoc-in [:api-wallets-ui :modal]
                (ui-state/default-modal-state))
      (assoc-in [:api-wallets-ui :generated]
                (ui-state/default-generated-state))
      (assoc-in [:api-wallets-ui :form :days-valid] "")
      (assoc-in [:api-wallets-ui :form-error] nil)))

(defn- after-authorizing
  [state]
  (-> (with-dialog-closed state)
      (assoc-in [:api-wallets-ui :form]
                (ui-state/default-form))))

(defn- clear-default-agent-session!
  [{:keys [store owner-address clear-agent-session-by-mode! default-agent-state]}]
  (when (seq owner-address)
    (clear-agent-session-by-mode! owner-address :local)
    (clear-agent-session-by-mode! owner-address :session)
    (agent-session/clear-passkey-session-metadata! owner-address)
    (agent-lockbox/delete-locked-session! owner-address)
    (agent-lockbox/clear-unlocked-session! owner-address)
    (when (= owner-address (account-context/owner-address @store))
      (swap! store update-in [:wallet :agent]
             (fn [{:keys [storage-mode local-protection-mode passkey-supported?] :as agent-state}]
               (-> (default-agent-state :storage-mode storage-mode
                                        :local-protection-mode local-protection-mode
                                        :passkey-supported? (true? passkey-supported?))
                   (assoc :error nil)
                   (agent-state/in-place-of agent-state)))))))

(defn load-api-wallets!
  [{:keys [store
           request-extra-agents!
           request-user-webdata2!
           apply-api-wallets-extra-agents-success
           apply-api-wallets-extra-agents-error
           apply-api-wallets-default-agent-success
           apply-api-wallets-default-agent-error
           clear-api-wallets-errors
           reset-api-wallets
           now-ms-fn
           force-refresh?]
    :or {clear-api-wallets-errors api-projections/clear-api-wallets-errors
         reset-api-wallets api-projections/reset-api-wallets}}]
  (if-not (load-route-active? store)
    (js/Promise.resolve nil)
    (let [state @store
          owner-address (account-context/owner-address state)]
      (if-not (seq owner-address)
        (do
          (swap! store reset-api-wallets)
          (js/Promise.resolve nil))
        (let [extra-agent-opts (if force-refresh?
                                 (refresh-request-opts owner-address now-ms-fn :extra-agents)
                                 {:priority :high})
              user-webdata2-opts (if force-refresh?
                                   (refresh-request-opts owner-address now-ms-fn :user-webdata2)
                                   {:priority :high})
              local-webdata2 (owner-webdata2-from-store state owner-address)
              extra-agents-promise
              (-> (request-extra-agents! owner-address extra-agent-opts)
                  (.then (promise-effects/apply-success-and-return
                          store
                          apply-api-wallets-extra-agents-success))
                  (.catch (promise-effects/apply-error-and-reject
                           store
                           apply-api-wallets-extra-agents-error)))
              default-agent-promise
              (if local-webdata2
                (do
                  (swap! store apply-api-wallets-default-agent-success owner-address local-webdata2)
                  (js/Promise.resolve local-webdata2))
                (-> (request-user-webdata2! owner-address user-webdata2-opts)
                    (.then (promise-effects/apply-success-and-return
                            store
                            apply-api-wallets-default-agent-success
                            owner-address))
                    (.catch (promise-effects/apply-error-and-reject
                             store
                             apply-api-wallets-default-agent-error
                             owner-address))))]
          (swap! store clear-api-wallets-errors)
          (-> (js/Promise.allSettled
               #js [extra-agents-promise
                    default-agent-promise])
              (.then (fn [_results]
                       nil))))))))

(defn api-load-api-wallets!
  [deps]
  (load-api-wallets! (merge {:force-refresh? false} deps)))

(defn generate-api-wallet!
  [{:keys [store
           create-agent-credentials!
           runtime-error-message]}]
  (try
    (let [{:keys [private-key agent-address]} (create-agent-credentials!)]
      (swap! store
             (fn [state]
               (-> state
                   (assoc-in [:api-wallets-ui :form :address] agent-address)
                   (assoc-in [:api-wallets-ui :generated]
                             {:address agent-address
                              :private-key private-key})
                   (assoc-in [:api-wallets-ui :form-error] nil))))
      nil)
    (catch :default err
      (set-form-error! store (runtime-error-message err)))))

(defn api-authorize-api-wallet!
  [{:keys [store
           approve-agent-request!
           load-api-wallets!
           runtime-error-message]
    :as deps}]
  (let [state @store
        asked-by (dialog state)
        owner-address (account-context/owner-address state)
        form (get-in state [:api-wallets-ui :form])
        {:keys [name address days-valid]} form
        validation-error (form-policy/first-form-error form)
        generated-private-key (form-policy/generated-private-key
                               (get-in state [:api-wallets-ui :generated])
                               address)
        server-time-ms (get-in state [:api-wallets :server-time-ms])]
    (if (seq validation-error)
      (answer-in-dialog! store asked-by with-dialog-error validation-error)
      (-> (approve-agent-request!
           (merge deps
                  {:store store
                   :owner-address owner-address
                   :agent-address address
                   :private-key generated-private-key
                   :agent-name name
                   :days-valid days-valid
                   :server-time-ms server-time-ms
                   :persist-session? false
                   :missing-owner-error "Connect your wallet before authorizing an API wallet."}))
          (.then
           (fn [_result]
             (answer-in-dialog! store asked-by after-authorizing)
             (load-api-wallets! (assoc deps :force-refresh? true))))
          (.catch
           (fn [err]
             (answer-in-dialog! store asked-by with-dialog-error (runtime-error-message err))))))))

(defn api-remove-api-wallet!
  [{:keys [store
           approve-agent-request!
           load-api-wallets!
           clear-agent-session-by-mode!
           default-agent-state
           runtime-error-message]
    :as deps}]
  (let [state @store
        {:keys [row] :as asked-by} (dialog state)
        owner-address (account-context/owner-address state)
        default-row? (= :default (:row-kind row))
        approval-name (policy/approval-name-for-row row)]
    (if-not (map? row)
      (answer-in-dialog! store asked-by with-dialog-error "Select an API wallet row to remove.")
      (-> (approve-agent-request!
           (merge deps
                  {:store store
                   :owner-address owner-address
                   :agent-address agent-session/zero-address
                   :agent-name approval-name
                   :persist-session? false
                   :missing-owner-error "Connect your wallet before removing an API wallet."}))
          (.then
           (fn [_result]
             (when default-row?
               (clear-default-agent-session!
                {:store store
                 :owner-address owner-address
                 :clear-agent-session-by-mode! clear-agent-session-by-mode!
                 :default-agent-state default-agent-state}))
             (answer-in-dialog! store asked-by with-dialog-closed)
             (load-api-wallets! (assoc deps :force-refresh? true))))
          (.catch
           (fn [err]
             (answer-in-dialog! store asked-by with-dialog-error (runtime-error-message err))))))))
