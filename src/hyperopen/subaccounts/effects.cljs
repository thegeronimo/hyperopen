(ns hyperopen.subaccounts.effects
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.platform :as platform]
            [hyperopen.subaccounts.actions :as actions]
            [hyperopen.subaccounts.management-effects :as management-effects]
            [hyperopen.subaccounts.saved-selection :as saved-selection]))

(defn- subaccount-row-address
  [row]
  (account-context/normalize-address
   (or (:sub-account-user row)
       (:subAccountUser row)
       (get row "subAccountUser")
       (get row "sub-account-user"))))

(defn- subaccount-row-master
  [row]
  (account-context/normalize-address
   (or (:master row)
       (get row "master"))))

(defn- normalize-subaccount-row
  [row]
  (when-let [address (subaccount-row-address row)]
    (cond-> (assoc row :sub-account-user address)
      (subaccount-row-master row) (assoc :master (subaccount-row-master row)))))

(defn- owned-subaccount-address?
  [owner-address rows address]
  (boolean
   (some (fn [row]
           (and (= address (subaccount-row-address row))
                (= owner-address (subaccount-row-master row))))
         rows)))

(defn- request-opts
  [owner-address force-refresh? now-ms-fn]
  (if force-refresh?
    (let [token (now-ms-fn)]
      {:priority :high
       :cache-ttl-ms 1
       :dedupe-key [:sub-accounts owner-address token]
       :cache-key [:sub-accounts owner-address token]})
    {:priority :high}))

(defn- error-message
  [err]
  (or (some-> err .-message str/trim not-empty)
      (some-> err str str/trim not-empty)
      "Failed to load subaccounts."))

(defn- reset-subaccounts!
  [store]
  (swap! store assoc-in [:account-context :subaccounts]
         {:status :idle
          :loaded-for-owner nil
          :owner-mode nil
          :owner-snapshot nil
          :rows []
          :error nil
          :refreshing? false
          :selected-address nil
          :selection-loaded? false
          :create-name ""
          :create-popover-open? false
          :rename-name ""
          :transfer-amount ""
          :transfer-direction :deposit
          :transfer-account :trading
          :transfer-account-menu-open? false
          :transfer-token "USDC"
          :transfer-token-menu-open? false
          :creating? false
          :renaming-address nil
          :transferring-address nil}))

(defn- next-selected-address
  [state owner-address rows local-storage-get]
  (let [current-selected (account-context/normalize-address
                          (get-in state [:account-context :subaccounts :selected-address]))
        stored-selected (saved-selection/saved-address owner-address local-storage-get)]
    (cond
      (owned-subaccount-address? owner-address rows current-selected)
      current-selected

      (owned-subaccount-address? owner-address rows stored-selected)
      stored-selected

      :else
      nil)))

(defn- owner-mode-record
  [owner-address mode]
  {:owner owner-address
   :mode mode})

(defn- owner-snapshot-record
  [owner-address clearinghouse-state spot-state loading? error]
  {:owner owner-address
   :clearinghouse-state clearinghouse-state
   :spot-state spot-state
   :loading? (boolean loading?)
   :error error})

(defn- prepare-owner-mode!
  [store owner-address]
  (swap! store
         update-in
         [:account-context :subaccounts :owner-mode]
         (fn [current]
           (if (and (map? current)
                    (= owner-address
                       (account-context/normalize-address (:owner current))))
             (owner-mode-record owner-address (:mode current))
             (owner-mode-record owner-address nil)))))

(defn- prepare-owner-snapshot!
  [store owner-address]
  (swap! store
         update-in
         [:account-context :subaccounts :owner-snapshot]
         (fn [current]
           (if (and (map? current)
                    (= owner-address
                       (account-context/normalize-address (:owner current))))
             (assoc current
                    :owner owner-address
                    :loading? true
                    :error nil)
             (owner-snapshot-record owner-address nil nil true nil)))))

(defn- apply-owner-mode!
  [store owner-address mode]
  (when mode
    (swap! store
           (fn [state]
             (if (= owner-address (actions/viewed-master-address state))
               (assoc-in state
                         [:account-context :subaccounts :owner-mode]
                         (owner-mode-record owner-address mode))
               state)))))

(defn- apply-owner-snapshot!
  [store owner-address clearinghouse-state spot-state]
  (swap! store
         (fn [state]
           (if (= owner-address (actions/viewed-master-address state))
             (assoc-in state
                       [:account-context :subaccounts :owner-snapshot]
                       (owner-snapshot-record owner-address
                                              clearinghouse-state
                                              spot-state
                                              false
                                              nil))
             state))))

(defn- apply-owner-snapshot-error!
  [store owner-address err]
  (swap! store
         (fn [state]
           (if (= owner-address (actions/viewed-master-address state))
             (update-in state
                        [:account-context :subaccounts :owner-snapshot]
                        (fn [current]
                          (let [current* (if (and (map? current)
                                                  (= owner-address
                                                     (account-context/normalize-address
                                                      (:owner current))))
                                           current
                                           (owner-snapshot-record owner-address nil nil true nil))]
                            (assoc current*
                                   :owner owner-address
                                   :loading? false
                                   :error (error-message err)))))
             state))))

(defn- load-owner-mode!
  "Fetches the master/owner account abstraction mode so the Sub-Accounts page
   can decide whether to use unified (`sendAsset`) transfers based on the
   master — not the active trading account, which may be a classic
   sub-account. Best-effort: failures never reject the subaccounts load."
  [{:keys [store request-owner-mode! force-refresh?]} owner-address]
  (when (fn? request-owner-mode!)
    (-> (js/Promise.resolve (request-owner-mode! owner-address (boolean force-refresh?)))
        (.then (fn [mode]
                 (apply-owner-mode! store owner-address mode)
                 nil))
        (.catch (fn [_] nil)))))

(defn- owner-snapshot-request-opts
  [owner-address request-kind force-refresh? now-ms-fn]
  (if force-refresh?
    (let [token (now-ms-fn)]
      {:priority :high
       :cache-ttl-ms 1
       :force-refresh? true
       :dedupe-key [:subaccounts-owner-snapshot owner-address request-kind token]
       :cache-key [:subaccounts-owner-snapshot owner-address request-kind token]})
    {:priority :high}))

(defn- load-owner-snapshot!
  [{:keys [store
           request-owner-clearinghouse-state!
           request-owner-spot-state!
           force-refresh?
           now-ms-fn]
    :or {now-ms-fn platform/now-ms}}
   owner-address]
  (if (and (fn? request-owner-clearinghouse-state!)
           (fn? request-owner-spot-state!))
    (let [clearinghouse-promise
          (js/Promise.resolve
           (request-owner-clearinghouse-state!
            owner-address
            (owner-snapshot-request-opts owner-address
                                         :clearinghouse
                                         force-refresh?
                                         now-ms-fn)))
          spot-promise
          (js/Promise.resolve
           (request-owner-spot-state!
            owner-address
            (owner-snapshot-request-opts owner-address
                                         :spot
                                         force-refresh?
                                         now-ms-fn)))]
      (-> (js/Promise.all #js [clearinghouse-promise spot-promise])
          (.then (fn [results]
                   (apply-owner-snapshot! store
                                          owner-address
                                          (aget results 0)
                                          (aget results 1))
                   nil))
          (.catch (fn [err]
                    (apply-owner-snapshot-error! store owner-address err)
                    nil))))
    (js/Promise.resolve nil)))

(defn- drop-answer
  "Leaves nothing loading for an owner whose answer comes to nothing."
  [{:keys [status loaded-for-owner] :as subaccounts} owner-address]
  (cond-> subaccounts
    (and (= :loading status)
         (= owner-address loaded-for-owner))
    (assoc :status :idle)))

(defn- settle-subaccounts!
  [store owner-address outcome]
  (swap! store
         (fn [state]
           (update-in state [:account-context :subaccounts]
                      (fn [subaccounts]
                        (if (= owner-address (actions/viewed-master-address state))
                          (merge subaccounts outcome
                                 {:loaded-for-owner owner-address
                                  :selection-loaded? true})
                          (drop-answer subaccounts owner-address))))))
  nil)

(defn load-subaccounts!
  [{:keys [store
           request-sub-accounts!
           local-storage-get
           now-ms-fn
           force-refresh?]
    :or {local-storage-get platform/local-storage-get
         now-ms-fn platform/now-ms}
    :as deps}]
  (let [owner-address (actions/viewed-master-address @store)]
    (if-not (seq owner-address)
      (do
        (reset-subaccounts! store)
        (js/Promise.resolve nil))
      (do
        (prepare-owner-mode! store owner-address)
        (prepare-owner-snapshot! store owner-address)
        (let [owner-mode-promise (or (load-owner-mode! deps owner-address)
                                     (js/Promise.resolve nil))
              owner-snapshot-promise (load-owner-snapshot! deps owner-address)
              rows-promise (-> (request-sub-accounts! owner-address
                                                       (request-opts owner-address
                                                                     force-refresh?
                                                                     now-ms-fn))
                               (.then (fn [rows]
                                        (let [rows* (->> (or rows [])
                                                         (keep normalize-subaccount-row)
                                                         vec)
                                              selected (next-selected-address @store
                                                                              owner-address
                                                                              rows*
                                                                              local-storage-get)]
                                          (settle-subaccounts! store owner-address
                                                               {:status :loaded
                                                                :rows rows*
                                                                :error nil
                                                                :selected-address selected}))))
                               (.catch (fn [err]
                                         (settle-subaccounts! store owner-address
                                                              {:status :error
                                                               :error (error-message err)}))))]
          (-> (js/Promise.all #js [rows-promise owner-mode-promise owner-snapshot-promise])
              (.then (fn [_] nil))))))))

(defn api-load-subaccounts!
  [deps]
  (load-subaccounts! (merge {:force-refresh? false} deps)))

(defn api-refresh-subaccounts!
  "Force-refresh load for the Sub-Accounts page Refresh button. Uses the
   tokenized force path (unique dedupe/cache key) so it bypasses any stale or
   stuck single-flight entry, and always clears the `:refreshing?` flag once
   the load settles."
  [deps]
  (-> (load-subaccounts! (assoc deps :force-refresh? true))
      (.finally
       (fn []
         (when-let [store (:store deps)]
           (swap! store assoc-in
                  [:account-context :subaccounts :refreshing?] false))))))

(defn- with-loader
  [deps]
  (update deps :load-subaccounts! #(or % load-subaccounts!)))

(defn create-subaccount!
  [deps]
  (management-effects/create-subaccount! (with-loader deps)))

(defn rename-subaccount!
  [deps]
  (management-effects/rename-subaccount! (with-loader deps)))

(defn transfer-subaccount!
  [deps]
  (management-effects/transfer-subaccount! (with-loader deps)))
