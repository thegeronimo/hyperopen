(ns hyperopen.portfolio.optimizer.infrastructure.draft-autosave
  "Store watchers for the optimizer's opinionated default path.

  Autosave: every draft change persists (debounced) to the per-wallet
  `draft::<address>` IndexedDB record, so edits — including a deliberately cleared
  universe — survive reloads and wallet switches. The write is skipped for
  untouched/default drafts, when the effective address changed between the edit
  and the flush (a wallet switch must never cross-key a draft), and when the draft
  equals the value already persisted (a fresh restore does not re-write itself).

  Holdings arrival: on a cold page-load the /optimize/new route event fires before
  the holdings are there, so the route-time preseed no-ops. This watcher observes
  their arrival and re-dispatches the restore-or-preseed funnel (IndexedDB still
  wins over the machine preseed).

  Market list: an account with spot tokens has no known value without the full
  market list, so a list that failed is asked for again."
  (:require [nexus.registry :as nxr]
            [hyperopen.account.context :as account-context]
            [hyperopen.account.surface-arrival :as surface-arrival]
            [hyperopen.account.surface-retry :as surface-retry]
            [hyperopen.platform :as platform]
            [hyperopen.portfolio.optimizer.actions.draft-persistence :as draft-persistence]
            [hyperopen.portfolio.optimizer.application.history-cache :as history-cache]
            [hyperopen.portfolio.optimizer.application.holdings-readiness :as holdings-readiness]
            [hyperopen.portfolio.optimizer.application.scenario-workflow :as scenario-workflow]
            [hyperopen.portfolio.optimizer.application.view-library :as view-library]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.defaults :as optimizer-defaults]
            [hyperopen.portfolio.optimizer.infrastructure.persistence :as persistence]
            [hyperopen.portfolio.routes :as portfolio-routes]
            [hyperopen.subaccounts.saved-selection :as saved-selection]))

(def ^:private autosave-watch-key ::draft-autosave)
(def ^:private history-cache-watch-key ::history-cache-autosave)
(def ^:private preseed-watch-key ::holdings-preseed)
(def ^:private market-list-watch-key ::market-list-retry)
(def ^:private identity-restore-watch-key ::identity-restore)
(def ^:private assumption-hydrate-watch-key ::assumption-library-hydrate)
(def ^:private view-library-hydrate-watch-key ::view-library-hydrate)

(def default-debounce-ms
  "One draft edit rarely comes alone (drags, typed digits); a sub-second debounce
  batches a burst into one IndexedDB write without risking a visible loss window."
  800)

(defonce ^:private last-persisted
  (atom nil))

(defn note-persisted!
  "Record `draft` as the value already sitting in IndexedDB, for `address` if that
  is given, so the autosave watcher does not immediately re-write it. Called by
  the flush itself and by the restore effect right before it hydrates a loaded
  record into the store."
  ([draft]
   (note-persisted! draft nil))
  ([draft address]
   (reset! last-persisted {:draft draft :address address})))

(defn- complete-draft
  "Persist a spec-complete draft even when the in-store value is a legacy partial
  one (sessions seeded before the holdings seed materialized the full default):
  layer it over a fresh default so the restore-side ::draft validation accepts it."
  [draft]
  (let [default (optimizer-defaults/default-draft)]
    (-> (merge default draft)
        (assoc :metadata (merge (:metadata default) (:metadata draft))))))

(defn- watch-store!
  "Install `on-change` as the store watch under `watch-key`. Given the
  `baseline-state` the bootstrap recorded before the lazily loaded optimizer
  module carrying this watcher arrived, replay the change from that baseline
  to the current store value once, so a late install misses no transition."
  [store watch-key baseline-state on-change]
  (remove-watch store watch-key)
  (add-watch store watch-key on-change)
  (when (some? baseline-state)
    (on-change watch-key store baseline-state @store)))

(defn install-draft-autosave-watcher!
  [{:keys [store save-draft! now-ms-fn set-timeout-fn clear-timeout-fn debounce-ms
           baseline-state]
    :or {save-draft! persistence/save-draft!
         now-ms-fn platform/now-ms
         set-timeout-fn platform/set-timeout!
         clear-timeout-fn platform/clear-timeout!
         debounce-ms default-debounce-ms}}]
  (let [pending (atom nil)
        flush! (fn [address]
                 (let [state @store
                       draft (get-in state contracts/draft-path)]
                   (when (and (seq (or address ""))
                              (= address (account-context/effective-account-address state))
                              (not (optimizer-defaults/untouched-draft? draft))
                              (not= draft (:draft @last-persisted)))
                     (let [saved-at-ms (now-ms-fn)]
                       (-> (save-draft! address
                                        {:version draft-persistence/draft-record-version
                                         :address address
                                         :draft (complete-draft draft)
                                         :saved-at-ms saved-at-ms})
                           (.then (fn [persisted?]
                                    (when persisted?
                                      (note-persisted! draft address)
                                      (swap! store
                                             assoc-in
                                             contracts/draft-persist-path
                                             {:status :saved
                                              :at-ms saved-at-ms}))))
                           (.catch (fn [_err] nil)))))))
        schedule! (fn [address]
                    (when-let [{:keys [timer]} @pending]
                      (clear-timeout-fn timer))
                    (reset! pending
                            {:address address
                             :timer (set-timeout-fn
                                     (fn []
                                       (let [{:keys [address]} @pending]
                                         (reset! pending nil)
                                         (flush! address)))
                                     debounce-ms)}))]
    (watch-store! store autosave-watch-key baseline-state
                  (fn [_ _ old-state new-state]
                    (let [old-draft (get-in old-state contracts/draft-path)
                          new-draft (get-in new-state contracts/draft-path)]
                      (when (and (not= old-draft new-draft)
                                 (not (optimizer-defaults/untouched-draft? new-draft))
                                 (not= new-draft (:draft @last-persisted)))
                        (when-let [address (account-context/effective-account-address new-state)]
                          (schedule! address))))))
    store))

(def history-cache-debounce-ms
  "A load completion can be followed by a prefetch-merge moments later (the
  delta path); a short debounce folds the burst into one multi-MB IndexedDB
  write."
  1500)

(defn install-history-cache-watcher!
  "Persist the last successful history bundle per wallet
  (`history-bundle::<address>`) so the restore funnel can hydrate it on the
  next visit (stale-while-revalidate — see application.history-cache). Watches
  only the bundle's :loaded-at-ms transition, so the comparison stays O(1) on
  every store swap; the record itself is built at flush time from current
  state."
  [{:keys [store save-history-cache! now-ms-fn set-timeout-fn clear-timeout-fn
           history-cache-debounce-ms* baseline-state]
    :or {save-history-cache! persistence/save-history-cache!
         now-ms-fn platform/now-ms
         set-timeout-fn platform/set-timeout!
         clear-timeout-fn platform/clear-timeout!
         history-cache-debounce-ms* history-cache-debounce-ms}}]
  (let [pending (atom nil)
        last-persisted-at (atom nil)
        flush! (fn []
                 (let [state @store
                       address (account-context/effective-account-address state)
                       history-data (get-in state contracts/history-data-path)
                       loaded-at-ms (:loaded-at-ms history-data)]
                   (when (and address
                              loaded-at-ms
                              (not (:restored-from-cache? history-data))
                              (not= loaded-at-ms @last-persisted-at))
                     (when-let [record (history-cache/history-cache-record
                                        state address (now-ms-fn))]
                       (reset! last-persisted-at loaded-at-ms)
                       (-> (save-history-cache! address record)
                           (.catch (fn [_err] nil)))))))
        schedule! (fn []
                    (when-let [timer @pending]
                      (clear-timeout-fn timer))
                    (reset! pending
                            (set-timeout-fn
                             (fn []
                               (reset! pending nil)
                               (flush!))
                             history-cache-debounce-ms*)))]
    (watch-store! store history-cache-watch-key baseline-state
                  (fn [_ _ old-state new-state]
                    (let [path (conj contracts/history-data-path :loaded-at-ms)
                          old-loaded (get-in old-state path)
                          new-loaded (get-in new-state path)]
                      (when (and new-loaded (not= old-loaded new-loaded))
                        (schedule!)))))
    store))

(defn- preseed-inputs
  [state]
  (into [(get-in state [:router :path])
         (get-in state contracts/draft-path)]
        (holdings-readiness/inputs state)))

(defn- preseed-inputs-unchanged?
  [old-state new-state]
  (every? true? (map identical?
                     (preseed-inputs old-state)
                     (preseed-inputs new-state))))

(defn- new-draft-untouched?
  [state]
  (and (= :optimize-new
          (:kind (portfolio-routes/parse-portfolio-route
                  (get-in state [:router :path]))))
       (optimizer-defaults/untouched-draft?
        (get-in state contracts/draft-path))))

(defn- holdings-arrived-before?
  [old-state new-state]
  (and (= (account-context/effective-account-address old-state)
          (account-context/effective-account-address new-state))
       (holdings-readiness/arrived? old-state)))

(defn install-holdings-preseed-watcher!
  [{:keys [store dispatch! route-baseline-state set-timeout-fn holdings-wait-ms]
    :or {dispatch! nxr/dispatch
         set-timeout-fn platform/set-timeout!
         holdings-wait-ms holdings-readiness/wait-limit-ms}}]
  (let [waited-for (atom nil)
        limit-wait! (fn [account]
                      (when-not (identical? account @waited-for)
                        (reset! waited-for account)
                        (set-timeout-fn
                         (fn []
                           (when (identical? account @waited-for)
                             (reset! waited-for nil)
                             (when (and (identical? account (:account @store))
                                        (holdings-readiness/waiting? @store))
                               (swap! store holdings-readiness/end-wait))))
                         holdings-wait-ms)))
        fill-in-or-wait! (fn [old-state new-state]
                           (when (new-draft-untouched? new-state)
                             (cond
                               (holdings-readiness/arrived? new-state)
                               (when-not (holdings-arrived-before? old-state new-state)
                                 (dispatch! store
                                            nil
                                            [[:actions/restore-or-preseed-portfolio-optimizer-draft
                                              (get-in new-state [:router :path])]]))

                               (and (holdings-readiness/waiting? new-state)
                                    (surface-arrival/account-answered? new-state))
                               (limit-wait! (:account new-state)))))]
    (watch-store! store preseed-watch-key nil
                  (fn [_ _ old-state new-state]
                    (when-not (preseed-inputs-unchanged? old-state new-state)
                      (fill-in-or-wait! old-state new-state))))
    (fill-in-or-wait! route-baseline-state @store))
  store)

(defn- market-list-failed?
  [state]
  (let [{:keys [error phase]} (:asset-selector state)]
    (and (some? error)
         (not= :full phase)
         (portfolio-routes/portfolio-optimize-route? (get-in state [:router :path])))))

(defn install-market-list-retry-watcher!
  "Asks for the full market list again, later each time, when a request for it
  failed and an optimizer page is still open by then."
  [{:keys [store dispatch! schedule-retry!]
    :or {dispatch! nxr/dispatch
         schedule-retry! surface-retry/schedule!}}]
  (let [failures (atom 0)
        ask-again! (fn []
                     (when (market-list-failed? @store)
                       (dispatch! store
                                  nil
                                  [[:effects/fetch-asset-selector-markets {:phase :full}]])))
        ask-later! (fn []
                     (schedule-retry! :market-list (swap! failures inc) ask-again!))]
    (watch-store! store market-list-watch-key nil
                  (fn [_ _ old-state new-state]
                    (when (and (market-list-failed? new-state)
                               (not (market-list-failed? old-state)))
                      (ask-later!))))
    (when (market-list-failed? @store)
      (ask-later!)))
  store)

(defn- put-away-saved-draft!
  "Has the page start over, as for a new scenario, if the draft in view is the one
  saved for `address`, as it is."
  [store address]
  (let [draft (get-in @store contracts/draft-path)]
    (when (and (some? draft)
               (= {:draft draft :address address} @last-persisted))
      (swap! store scenario-workflow/reset-workspace-state))))

(defn- account-to-restore?
  "True when another account is shown than before, or the same one no longer waits
  for a saved subaccount."
  [old-state new-state]
  (let [old-address (account-context/effective-account-address old-state)
        new-address (account-context/effective-account-address new-state)]
    (and (some? new-address)
         (or (not= old-address new-address)
             (and (saved-selection/awaited? old-state)
                  (not (saved-selection/awaited? new-state)))))))

(defn install-identity-restore-watcher!
  "Re-dispatch the restore-or-preseed funnel when the EFFECTIVE ACCOUNT IDENTITY
  resolves or changes while the user sits on /optimize/new with an untouched
  draft. The restore effect silently no-ops when the effective address is still
  nil (e.g. a full page reload under spectate mode resolves identity AFTER the
  optimizer route loads), and the holdings watcher only fires on holdings-arrival
  transitions — so without this watcher a reload loses a draft the UI claimed was
  saved, and a late-connecting account never auto-seeds. The untouched-draft gate
  keeps repeat dispatches idempotent, exactly like the holdings watcher.

  The restore effect passes over a wallet's own account while a saved subaccount
  may still replace it, so the watcher also re-dispatches once that is settled.
  When the subaccounts could be loaded only after the wallet's own draft was back,
  that draft makes way for the one of the saved subaccount, on every page but the
  one that shows a scenario or a result."
  [{:keys [store dispatch! route-baseline-state]
    :or {dispatch! nxr/dispatch}}]
  (watch-store! store identity-restore-watch-key route-baseline-state
                (fn [_ _ old-state new-state]
                  (let [path (get-in new-state [:router :path])
                        on-page? #(= % (:kind (portfolio-routes/parse-portfolio-route path)))]
                    (when (and (saved-selection/replaced-late? old-state new-state)
                               (not (on-page? :optimize-scenario)))
                      (put-away-saved-draft! store (account-context/owner-address new-state)))
                    (when (and (account-to-restore? old-state new-state)
                               (on-page? :optimize-new)
                               (optimizer-defaults/untouched-draft?
                                (get-in @store contracts/draft-path)))
                      (dispatch! store
                                 nil
                                 [[:actions/restore-or-preseed-portfolio-optimizer-draft
                                   path]])))))
  store)

(defn- assumption-library-gap?
  "True when some universe instrument has NO draft assumption entry but the
  wallet's assumption library remembers one — the state the hydrate action
  gap-fills."
  [state]
  (let [entries (get-in state contracts/assumption-library-path)]
    (and (map? entries)
         (seq entries)
         (let [assumptions (or (get-in state contracts/draft-history-assumptions-path)
                               {})]
           (boolean (some (fn [instrument]
                            (let [id (:instrument-id instrument)]
                              (and id
                                   (not (contains? assumptions id))
                                   (contains? entries id))))
                          (get-in state contracts/draft-universe-path)))))))

(defn- assumption-hydrate-inputs
  [state]
  [(get-in state contracts/draft-universe-path)
   (get-in state contracts/draft-history-assumptions-path)
   (get-in state contracts/assumption-library-path)])

(defn install-assumption-library-hydrate-watcher!
  "Gap-fill remembered history assumptions whenever a universe instrument
  lacks a draft entry the library remembers. One watcher covers every path
  that can open a gap — universe add, draft restore, holdings preseed, the
  library mirror arriving from IndexedDB — regardless of ordering. The
  hydrate action is a pure gap-fill (existing draft entries always win), so
  repeat dispatches are idempotent; each fill closes the gap, so the watcher
  quiesces. Clear never resurrects: the library remove hits the state mirror
  before the draft write (see the actions-side ordering note)."
  [{:keys [store dispatch! baseline-state]
    :or {dispatch! nxr/dispatch}}]
  (watch-store! store assumption-hydrate-watch-key baseline-state
                (fn [_ _ old-state new-state]
                  (when (and (not= (assumption-hydrate-inputs old-state)
                                   (assumption-hydrate-inputs new-state))
                             (assumption-library-gap? new-state))
                    (dispatch! store
                               nil
                               [[:actions/hydrate-portfolio-optimizer-history-assumption-library]]))))
  store)

(defn- view-library-gap?
  "True when some universe instrument has NO authored absolute view but the
  wallet's view library remembers one — the state the hydrate action
  gap-fills. Only under the views-aware return model: other estimators ignore
  views, and the preset/model-switch actions hydrate on entry."
  [state]
  (let [entries (get-in state contracts/view-library-path)]
    (and (map? entries)
         (seq entries)
         (= :black-litterman
            (get-in state (conj contracts/draft-return-model-path :kind)))
         (view-library/hydration-gap?
          (get-in state contracts/draft-return-model-views-path)
          entries
          (get-in state contracts/draft-universe-path)))))

(defn- view-library-hydrate-inputs
  [state]
  [(get-in state contracts/draft-universe-path)
   (get-in state contracts/draft-return-model-path)
   (get-in state contracts/view-library-path)])

(defn install-view-library-hydrate-watcher!
  "Gap-fill remembered return views whenever a universe instrument lacks an
  authored view the library remembers — universe add, draft restore, the
  library mirror arriving from IndexedDB — regardless of ordering. The hydrate
  action is a pure gap-fill (existing draft views always win), so repeat
  dispatches are idempotent; each fill closes the gap, so the watcher
  quiesces. Clearing a view never resurrects it: the library remove hits the
  state mirror BEFORE the draft write (see the view-row actions' ordering
  note), so by the time this watcher sees the view disappear the library
  entry is already gone."
  [{:keys [store dispatch! baseline-state]
    :or {dispatch! nxr/dispatch}}]
  (watch-store! store view-library-hydrate-watch-key baseline-state
                (fn [_ _ old-state new-state]
                  (when (and (not= (view-library-hydrate-inputs old-state)
                                   (view-library-hydrate-inputs new-state))
                             (view-library-gap? new-state))
                    (dispatch! store
                               nil
                               [[:actions/hydrate-portfolio-optimizer-view-library]]))))
  store)

(defn install-optimizer-draft-watchers!
  [deps]
  (install-draft-autosave-watcher! deps)
  (install-history-cache-watcher! deps)
  (install-holdings-preseed-watcher! deps)
  (install-market-list-retry-watcher! deps)
  (install-identity-restore-watcher! deps)
  (install-assumption-library-hydrate-watcher! deps)
  (install-view-library-hydrate-watcher! deps))
