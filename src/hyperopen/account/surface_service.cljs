(ns hyperopen.account.surface-service
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.account.surface-arrival :as surface-arrival]
            [hyperopen.account.surface-policy :as surface-policy]
            [hyperopen.platform :as platform]
            [hyperopen.portfolio.actions :as portfolio-actions]
            [hyperopen.portfolio.routes :as portfolio-routes]
            [hyperopen.staking.actions :as staking-actions]
            [hyperopen.websocket.migration-flags :as migration-flags]))

(def ^:private default-startup-stream-backfill-delay-ms
  450)

(def ^:private default-non-visible-account-bootstrap-delay-ms
  1200)

(defn portfolio-page?
  "True on the Portfolio page with any of its tabs, but not in its optimizer."
  [state]
  (let [path (get-in state [:router :path])]
    (and (portfolio-routes/portfolio-route? path)
         (not (portfolio-routes/portfolio-optimize-route? path)))))

(defn portfolio-performance-metrics-route?
  [state]
  (and (portfolio-page? state)
       (= :performance-metrics
          (portfolio-actions/normalize-portfolio-account-info-tab
           (get-in state [:portfolio-ui :account-info-tab])))))

(defn- current-address
  [state resolve-current-address]
  ((or resolve-current-address
       account-context/effective-account-address)
   state))

(defn- active-address?
  [store address resolve-current-address]
  (= address
     (current-address @store resolve-current-address)))

(defn- call-when-fn!
  [f & args]
  (when (fn? f)
    (apply f args)))

(defn- call-and-consume-rejection!
  [f & args]
  (when (fn? f)
    (when-let [request (apply f args)]
      (when (instance? js/Promise request)
        (.catch request (fn [_] nil))))))

(defn- ask-until-answered!
  "Calls `ask!`. Each time its request fails, tells `on-surface-failed` and has
   `schedule-surface-retry!` ask again later, for as long as `address` is shown
   and the state is not `answered?` otherwise, as by a stream."
  ([deps surface answered? ask!]
   (ask-until-answered! deps surface answered? ask! 1))
  ([{:keys [store address resolve-current-address on-surface-failed schedule-surface-retry!]
     :as deps}
    surface answered? ask! attempt]
   (let [request (ask!)]
     (when (instance? js/Promise request)
       (.catch request
               (fn [_]
                 (call-when-fn! on-surface-failed surface)
                 (when (active-address? store address resolve-current-address)
                   (call-when-fn! schedule-surface-retry!
                                  surface
                                  attempt
                                  (fn []
                                    (when (and (active-address? store address resolve-current-address)
                                               (not (answered? @store)))
                                      (ask-until-answered! deps surface answered? ask! (inc attempt))))))))))))

(defn- refresh-dex-open-orders?
  [open-orders-live? refresh-dex-open-orders-when-stream-live?]
  (or (not open-orders-live?)
      (true? refresh-dex-open-orders-when-stream-live?)))

(defn- open-orders-surface-hydrated?
  [state]
  (or (true? (get-in state [:orders :open-orders-hydrated?]))
      (seq (get-in state [:orders :open-orders]))
      (seq (get-in state [:orders :open-orders-snapshot]))
      (some seq (vals (get-in state [:orders :open-orders-snapshot-by-dex] {})))))

(defn- streamed?
  [{:keys [address topic surface-hydrated?]} state]
  (and (surface-policy/topic-usable-for-address? state topic address)
       (or (not (fn? surface-hydrated?))
           (surface-hydrated? state))))

(defn- ask-for-streamed-surface!
  [{:keys [store address topic opts fetch-fn] :as deps}]
  (when (fn? fetch-fn)
    (ask-until-answered! deps
                         topic
                         #(streamed? deps %)
                         #(fetch-fn store address (or opts {})))))

(defn schedule-stream-backed-fallback!
  "Has `fetch-fn` ask for what the stream `topic` has not brought by the end of
   the delay."
  [{:keys [store
           address
           topic
           fetch-fn
           startup-stream-backfill-delay-ms
           set-timeout-fn
           resolve-current-address]
    :as deps}]
  (let [set-timeout-fn (or set-timeout-fn platform/set-timeout!)
        delay-ms (max 0 (or startup-stream-backfill-delay-ms
                            default-startup-stream-backfill-delay-ms))]
    (when (and (some? store)
               (seq address)
               (string? topic)
               (fn? fetch-fn)
               (not (streamed? deps @store)))
      (set-timeout-fn
       (fn []
         (when (and (active-address? store address resolve-current-address)
                    (not (streamed? deps @store)))
           (ask-for-streamed-surface! deps)))
       delay-ms))))

(defn- bootstrap-streamed-surface!
  "Asks for the surface at once, unless its stream can be expected to bring it."
  [{:keys [store] :as deps}]
  (if (migration-flags/startup-bootstrap-ws-first-enabled? @store)
    (schedule-stream-backed-fallback! deps)
    (ask-for-streamed-surface! deps)))

(defn stage-b-account-bootstrap!
  [{:keys [store
           address
           dexs
           per-dex-stagger-ms
           sync-perp-dex-clearinghouse-subscriptions!
           fetch-frontend-open-orders!
           fetch-clearinghouse-state!
           set-timeout-fn
           resolve-current-address]
    :or {set-timeout-fn platform/set-timeout!}
    :as deps}]
  (let [dex-names (surface-policy/normalize-dex-names dexs)
        stagger-ms (max 0 (or per-dex-stagger-ms 0))
        ws-first-enabled? #(migration-flags/startup-bootstrap-ws-first-enabled? %)
        open-orders-streamed? #(and (ws-first-enabled? %)
                                    (surface-policy/topic-usable-for-address?
                                     % "openOrders" address))]
    (when (account-context/user-stream-subscriptions-enabled? @store)
      (call-when-fn! sync-perp-dex-clearinghouse-subscriptions! address dex-names))
    (doseq [[idx dex] (map-indexed vector dex-names)]
      (set-timeout-fn
       (fn []
         (when (active-address? store address resolve-current-address)
           (let [state @store
                 venue (surface-arrival/venue-surface dex)]
             (when (and (fn? fetch-frontend-open-orders!)
                        (not (open-orders-streamed? state)))
               (ask-until-answered! deps
                                    [:open-orders dex]
                                    open-orders-streamed?
                                    #(fetch-frontend-open-orders! store address {:dex dex
                                                                                 :priority :low})))
             (when (and (fn? fetch-clearinghouse-state!)
                        (not (and (ws-first-enabled? state)
                                  (surface-policy/topic-usable-for-address-and-dex?
                                   state "clearinghouseState" address dex))))
               (ask-until-answered! deps
                                    venue
                                    (fn [state] (surface-arrival/answered? state venue))
                                    #(fetch-clearinghouse-state! store address dex {:priority :low}))))))
       (* stagger-ms (inc idx))))))

(defn- funding-opts-with-priority
  [opts priority]
  (if (= :high priority)
    opts
    (assoc (or opts {}) :priority priority)))

(def ^:private visible-surface-order
  [:spot :clearinghouse :abstraction :portfolio :fees :vault-equities :staking :lending])

(def ^:private portfolio-page-surface-order
  "The chart, then the parts of Total Equity, then the rest."
  [:portfolio :spot :clearinghouse :abstraction :vault-equities :lending :fees :staking])

(def visible-surfaces
  (set visible-surface-order))

(defn- request-visible-account-surface!
  [{:keys [store
           address
           fetch-spot-clearinghouse-state!
           fetch-default-clearinghouse-state!
           fetch-user-abstraction!
           fetch-portfolio!
           fetch-user-fees!
           fetch-user-vault-equities!
           start-user-vault-equity-poller!
           fetch-staking-delegator-summary!
           fetch-borrow-lend-state!]}
   surface]
  (let [opts {:priority :high}]
    (case surface
      :spot (call-when-fn! fetch-spot-clearinghouse-state! store address opts)
      :clearinghouse (call-when-fn! fetch-default-clearinghouse-state! store address opts)
      :abstraction (call-when-fn! fetch-user-abstraction! store address opts)
      :portfolio (call-when-fn! fetch-portfolio! store address opts)
      :fees (call-when-fn! fetch-user-fees! store address opts)
      :vault-equities (let [request (call-when-fn! fetch-user-vault-equities! store address opts)]
                        (call-when-fn! start-user-vault-equity-poller! store address)
                        request)
      :staking (call-when-fn! fetch-staking-delegator-summary! store address opts)
      :lending (call-when-fn! fetch-borrow-lend-state! store address opts))))

(defn- repeat-unneeded?
  "The Staking page asks for the staking summary itself, for the wallet's own
   account. A repeat for a selected subaccount would replace it."
  [state surface]
  (or (surface-arrival/answered? state surface)
      (and (= :staking surface)
           (staking-actions/staking-route? (get-in state [:router :path])))))

(defn bootstrap-visible-account-surfaces!
  "Requests what the open page shows about `address`, leaving out the
   `requested-surfaces`. None of it needs the WebSocket. `on-surface-failed` is
   called with each surface whose request fails."
  [{:keys [store requested-surfaces] :as deps}]
  (doseq [surface (remove (set requested-surfaces)
                          (if (portfolio-page? @store)
                            portfolio-page-surface-order
                            visible-surface-order))]
    (ask-until-answered! deps
                         surface
                         (fn [state] (repeat-unneeded? state surface))
                         #(request-visible-account-surface! deps surface))))

(defn- bootstrap-open-orders-and-fills!
  [{:keys [fetch-frontend-open-orders!
           fetch-user-fills!]
    :as deps}
   priority]
  (let [opts {:priority priority}]
    (bootstrap-streamed-surface!
     (assoc deps
            :topic "openOrders"
            :fetch-fn fetch-frontend-open-orders!
            :opts opts
            :surface-hydrated? open-orders-surface-hydrated?))
    (bootstrap-streamed-surface!
     (assoc deps
            :topic "userFills"
            :fetch-fn fetch-user-fills!
            :opts opts))))

(defn- bootstrap-funding-history-and-stage-b!
  [{:keys [store
           address
           fetch-and-merge-funding-history!
           ensure-perp-dexs!
           startup-funding-request-opts
           resolve-current-address
           log-fn]
    :or {log-fn (fn [& _] nil)}
    :as deps}
   priority]
  (let [funding-opts (funding-opts-with-priority startup-funding-request-opts priority)
        run-stage-b! (or (:stage-b-account-bootstrap! deps)
                         (fn [stage-b-address dex-names]
                           (stage-b-account-bootstrap!
                            (assoc deps
                                   :address stage-b-address
                                   :dexs dex-names))))]
    (bootstrap-streamed-surface!
     (assoc deps
            :topic "userFundings"
            :fetch-fn fetch-and-merge-funding-history!
            :opts funding-opts))
    (when (fn? ensure-perp-dexs!)
      (ask-until-answered!
       deps
       :venue-list
       (constantly false)
       (fn []
         (let [request (ensure-perp-dexs! store {:priority :low})]
           (-> request
               (.then (fn [dexs]
                        (when (active-address? store address resolve-current-address)
                          (run-stage-b! address
                                        (surface-policy/normalize-dex-names dexs)))))
               (.catch (fn [err]
                         (log-fn "Error bootstrapping per-dex account data:" err))))
           request))))))

(defn- bootstrap-non-visible-account-surfaces!
  [deps priority]
  (bootstrap-open-orders-and-fills! deps priority)
  (bootstrap-funding-history-and-stage-b! deps priority))

(defn- schedule-non-visible-account-surfaces!
  [{:keys [store
           address
           non-visible-account-bootstrap-delay-ms
           set-timeout-fn
           resolve-current-address]
    :as deps}]
  (let [delay-ms (max 0 (or non-visible-account-bootstrap-delay-ms
                            default-non-visible-account-bootstrap-delay-ms))
        set-timeout-fn* (or set-timeout-fn platform/set-timeout!)]
    (set-timeout-fn*
     (fn []
       (when (active-address? store address resolve-current-address)
         (bootstrap-non-visible-account-surfaces! deps :low)))
     delay-ms)))

(defn bootstrap-account-surfaces!
  [{:keys [store
           address
           defer-non-visible-account-surfaces?]
    :as deps}]
  (when address
    (if defer-non-visible-account-surfaces?
      (do
        (bootstrap-visible-account-surfaces! deps)
        (schedule-non-visible-account-surfaces! deps))
      (do
        (bootstrap-open-orders-and-fills! deps :high)
        (bootstrap-visible-account-surfaces! deps)
        (bootstrap-funding-history-and-stage-b! deps :high)))))

(defn- run-post-event-refresh!
  [{:keys [store
           address
           ensure-perp-dexs!
           sync-perp-dex-clearinghouse-subscriptions!
           refresh-open-orders!
           refresh-default-clearinghouse!
           refresh-spot-clearinghouse!
           refresh-perp-dex-clearinghouse!
           fetch-user-vault-equities!
           resolve-current-address
           refresh-spot?
           force-base-open-orders-refresh?
           force-open-orders-request?
           refresh-dex-open-orders-when-stream-live?
           gate-perp-dex-by-stream?
           skip-perp-dex-when-subscribed-and-ready?
           require-perp-dex-snapshot-ready-when-stream-usable?
           perp-dex-snapshot-ready?
           log-fn
           error-prefix]
    :or {log-fn (fn [& _] nil)
         error-prefix "Error refreshing per-dex account surfaces:"}}]
  (when address
    (let [state @store
          ws-first-enabled? (migration-flags/order-fill-ws-first-enabled? state)
          open-orders-live? (and ws-first-enabled?
                                 (surface-policy/topic-usable-for-address? state
                                                                           "openOrders"
                                                                           address))
          base-clearinghouse-live? (and ws-first-enabled?
                                        (surface-policy/topic-usable-for-address-and-dex?
                                         state
                                         "clearinghouseState"
                                         address
                                         ""))]
      (when (or force-base-open-orders-refresh?
                (not open-orders-live?))
        (call-when-fn! refresh-open-orders! store address nil
                       {:priority :high
                        :force-refresh? (true? force-open-orders-request?)}))
      (when refresh-spot?
        (call-when-fn! refresh-spot-clearinghouse!
                       store
                       address
                       {:priority :high
                        :force-refresh? true}))
      (call-and-consume-rejection! fetch-user-vault-equities! store address {:priority :high})
      (when-not base-clearinghouse-live?
        (call-when-fn! refresh-default-clearinghouse! store address {:priority :high}))
      (when (fn? ensure-perp-dexs!)
        (-> (ensure-perp-dexs! store {:priority :low})
            (.then (fn [dex-names]
                     (when (active-address? store address resolve-current-address)
                       (let [dex-names* (surface-policy/normalize-dex-names dex-names)]
                         (when (account-context/user-stream-subscriptions-enabled? @store)
                           (call-when-fn! sync-perp-dex-clearinghouse-subscriptions!
                                          address
                                          dex-names*))
                         (doseq [dex dex-names*]
                           (let [state* @store
                                 perp-dex-stream-usable?
                                 (and ws-first-enabled?
                                      gate-perp-dex-by-stream?
                                      (surface-policy/topic-usable-for-address-and-dex?
                                       state*
                                       "clearinghouseState"
                                       address
                                       dex))
                                 perp-dex-stream-subscribed?
                                 (and ws-first-enabled?
                                      gate-perp-dex-by-stream?
                                      (surface-policy/topic-subscribed-for-address-and-dex?
                                       state*
                                       "clearinghouseState"
                                       address
                                       dex))
                                 perp-dex-snapshot-ready?
                                 (when (fn? perp-dex-snapshot-ready?)
                                   (perp-dex-snapshot-ready? state* dex))
                                 skip-perp-dex-rest-refresh?
                                 (or (and perp-dex-stream-usable?
                                          (or (not require-perp-dex-snapshot-ready-when-stream-usable?)
                                              perp-dex-snapshot-ready?))
                                     (and skip-perp-dex-when-subscribed-and-ready?
                                          perp-dex-stream-subscribed?
                                          perp-dex-snapshot-ready?))]
                             (when (refresh-dex-open-orders?
                                    open-orders-live?
                                    refresh-dex-open-orders-when-stream-live?)
                               (call-when-fn! refresh-open-orders!
                                              store
                                              address
                                              dex
                                              {:priority :low
                                               :force-refresh? (true? force-open-orders-request?)}))
                             (when (or (not gate-perp-dex-by-stream?)
                                       (not skip-perp-dex-rest-refresh?))
                               (call-when-fn! refresh-perp-dex-clearinghouse!
                                              store
                                              address
                                              dex
                                              {:priority :low}))))))))
            (.catch (fn [err]
                      (log-fn error-prefix err))))))))

(defn refresh-after-user-fill!
  [{:keys [store] :as deps}]
  (run-post-event-refresh!
   (assoc deps
          :refresh-spot? true
          :force-base-open-orders-refresh? (not (false? (:force-base-open-orders-refresh? deps)))
          :force-open-orders-request? false
          :gate-perp-dex-by-stream? true
          :skip-perp-dex-when-subscribed-and-ready? true
          :require-perp-dex-snapshot-ready-when-stream-usable? false
          :perp-dex-snapshot-ready? (fn [state dex]
                                      (some? (get-in state [:perp-dex-clearinghouse dex])))
          :error-prefix "Error refreshing per-dex account surfaces after user fill:")))

(defn refresh-after-order-mutation!
  [{:keys [refresh-spot?] :as deps}]
   (run-post-event-refresh!
   (assoc deps
          :refresh-spot? (true? refresh-spot?)
          :force-open-orders-request? true
          :refresh-dex-open-orders-when-stream-live? true
          :gate-perp-dex-by-stream? true
          :skip-perp-dex-when-subscribed-and-ready? true
          :require-perp-dex-snapshot-ready-when-stream-usable? true
          :perp-dex-snapshot-ready? (fn [state dex]
                                      (some? (get-in state [:perp-dex-clearinghouse dex])))
          :error-prefix "Error refreshing per-dex account surfaces after order mutation:")))
