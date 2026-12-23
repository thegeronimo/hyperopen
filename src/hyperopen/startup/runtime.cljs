(ns hyperopen.startup.runtime
  (:require [clojure.string :as str]
            [goog.object :as gobj]
            [hyperopen.account.surface-service :as account-surface-service]
            [hyperopen.account.context :as account-context]
            [hyperopen.api.info-client :as info-client]
            [hyperopen.platform :as platform]
            [hyperopen.startup.runtime.account-bootstrap :as account-bootstrap]
            [hyperopen.startup.runtime.support :as support]
            [hyperopen.startup.route-refresh :as route-refresh]
            [hyperopen.subaccounts.saved-selection :as saved-selection]
            [hyperopen.wallet.address-watcher :as address-watcher]))
(defn default-startup-runtime-state
  []
  {:deferred-scheduled? false
   :bootstrapped-address nil
   :early-account nil
   :summary-logged? false})
(def default-address-handler-name
  "startup-account-bootstrap-handler")
(def ^:private default-user-handler-name
  "user-ws-subscription-handler")
(def ^:private default-webdata2-handler-name
  "webdata2-subscription-handler")
(def clear-disconnected-account-state! account-bootstrap/clear-disconnected-account-state!)
(def stage-b-account-bootstrap! account-bootstrap/stage-b-account-bootstrap!)
(def start-visible-account-surfaces! account-bootstrap/start-visible-account-surfaces!)
(def bootstrap-account-data! account-bootstrap/bootstrap-account-data!)

(defn mark-performance!
  [mark-name]
  (when (and (exists? js/performance)
             (some? (.-mark js/performance)))
    (try
      (.mark js/performance mark-name)
      (catch :default _
        nil))))

(defn schedule-idle-or-timeout!
  [delay-ms f]
  (if (and (exists? js/window)
           (some? (.-requestIdleCallback js/window)))
    (.requestIdleCallback js/window
                          (fn [_]
                            (f))
                          #js {:timeout delay-ms})
    (platform/set-timeout! f delay-ms)))

(defn schedule-post-render-startup!
  [f]
  (platform/set-timeout! f 0))

(defn yield-to-main!
  []
  (let [scheduler-object (some-> (when (exists? js/globalThis) js/globalThis)
                                 (.-scheduler))
        yield-fn (some-> scheduler-object (gobj/get "yield"))
        timeout-fallback (fn []
                           (js/Promise.
                            (fn [resolve _reject]
                              (platform/set-timeout!
                               (fn []
                                 (resolve nil))
                               0))))]
    (if (fn? yield-fn)
      (try
        (.call yield-fn scheduler-object)
        (catch :default _
          (timeout-fallback)))
      (timeout-fallback))))

(defn reify-address-handler
  ([on-address-changed-fn handler-name]
   (reify address-watcher/IAddressChangeHandler
     (on-address-changed [_ _ new-address]
       (on-address-changed-fn new-address))
     (get-handler-name [_]
       handler-name)))
  ([on-address-changed-fn handler-name on-early-address-changed-fn]
   (reify
     address-watcher/IAddressChangeHandler
     (on-address-changed [_ _ new-address]
       (on-address-changed-fn new-address))
     (get-handler-name [_]
       handler-name)

     address-watcher/IEarlyAddressHandler
     (on-early-address-changed [_ new-address]
       (on-early-address-changed-fn new-address)))))

(defn schedule-startup-summary-log!
  [{:keys [store get-request-stats delay-ms log-fn] :as deps}]
  (when-not (:summary-logged? (support/startup-state deps))
    (support/swap-startup-state! deps assoc :summary-logged? true)
    (platform/set-timeout!
     (fn []
       (let [stats (get-request-stats)
             hotspots (info-client/top-request-hotspots stats {:limit 5})
             ws-status (get-in @store [:websocket :health :transport :state])
             selector (select-keys (get @store :asset-selector)
                                   [:loading? :phase :loaded-at-ms])]
         (log-fn "Startup summary (+5s):"
                 (clj->js {:request-stats stats
                           :request-hotspots hotspots
                           :websocket-status ws-status
                           :asset-selector selector}))))
     delay-ms)))

(defn register-icon-service-worker!
  [{:keys [icon-service-worker-path log-fn]}]
  (let [navigator-object (when (exists? js/globalThis)
                           (.-navigator js/globalThis))
        service-worker (some-> navigator-object (.-serviceWorker))
        register-fn (some-> service-worker (.-register))]
    (when (fn? register-fn)
      (-> (.register service-worker icon-service-worker-path)
          (.then (fn [_registration]
                   (log-fn "Registered icon cache service worker.")))
          (.catch (fn [err]
                    (log-fn "Service worker registration failed:" err)))))))

(defonce ^:private asset-selector-shortcuts-cleanup
  (atom nil))

(defonce ^:private position-tpsl-clickaway-cleanup
  (atom nil))

(defn- editable-shortcut-target?
  [event]
  (let [target (some-> event .-target)
        tag-token (some-> target .-tagName str str/lower-case)
        input-like? (contains? #{"input" "textarea" "select"} tag-token)
        content-editable? (true? (some-> target .-isContentEditable))
        within-content-editable? (boolean
                                  (and (fn? (some-> target .-closest))
                                       (.closest target "[contenteditable='true']")))]
    (or input-like?
        content-editable?
        within-content-editable?)))

(defn install-asset-selector-shortcuts!
  [{:keys [store dispatch!]}]
  (let [window-object (when (exists? js/window) js/window)
        add-event-listener (some-> window-object (.-addEventListener))
        remove-event-listener (some-> window-object (.-removeEventListener))]
    (when (and (fn? add-event-listener)
               (fn? remove-event-listener)
               (some? store)
               (fn? dispatch!))
      (when-let [cleanup @asset-selector-shortcuts-cleanup]
        (cleanup)
        (reset! asset-selector-shortcuts-cleanup nil))
      (let [handler (fn [event]
                      (let [key (some-> event .-key)
                            meta-key? (true? (some-> event .-metaKey))
                            ctrl-key? (true? (some-> event .-ctrlKey))
                            shift-key? (true? (some-> event .-shiftKey))
                            key-token (some-> key str str/lower-case)
                            open-shortcut? (and (or meta-key? ctrl-key?)
                                                (= key-token "k"))
                            stop-shortcut? (and (or meta-key? ctrl-key?)
                                                shift-key?
                                                (= key-token "x"))
                            spectate-mode-active? (account-context/spectate-mode-active? @store)
                            editable-target? (editable-shortcut-target? event)
                            stop-spectate-shortcut? (and stop-shortcut?
                                                      spectate-mode-active?
                                                      (not editable-target?))
                            selector-visible? (= :asset-selector
                                                 (get-in @store [:asset-selector :visible-dropdown]))]
                        (when (or open-shortcut?
                                  stop-spectate-shortcut?
                                  (and selector-visible?
                                       (= key "Escape")))
                          (when (or open-shortcut?
                                    stop-spectate-shortcut?)
                            (.preventDefault event))
                          (cond
                            stop-spectate-shortcut?
                            (dispatch! store nil [[:actions/stop-spectate-mode]])

                            :else
                            (dispatch! store nil [[:actions/handle-asset-selector-shortcut
                                                   key
                                                   meta-key?
                                                   ctrl-key?
                                                   nil]])))))]
        (.addEventListener window-object "keydown" handler)
        (reset! asset-selector-shortcuts-cleanup
                (fn []
                  (.removeEventListener window-object "keydown" handler)))))))

(defn- event-target-with-closest
  [event]
  (let [target (some-> event .-target)]
    (cond
      (fn? (some-> target .-closest)) target
      (fn? (some-> target .-parentElement .-closest)) (.-parentElement target)
      :else nil)))

(def ^:private clickaway-surface-selectors
  ["[data-position-tpsl-surface='true']" "[data-position-tpsl-trigger='true']"
   "[data-position-reduce-surface='true']" "[data-position-reduce-trigger='true']"
   "[data-position-margin-surface='true']" "[data-position-margin-trigger='true']"
   "[data-spectate-mode-surface='true']" "[data-spectate-mode-trigger='true']"
   "[data-trade-blotter-surface='true']"])

(defn- within-position-overlay-surface? [target]
  (boolean (some #(some-> target (.closest %)) clickaway-surface-selectors)))

(defn- expanded-trade-blotter-toast-id
  [state]
  (some (fn [{:keys [expanded? id toast-surface]}]
          (when (and id (true? expanded?) (= :trade-confirmation toast-surface))
            id))
        (get-in state [:ui :toasts])))

(defn install-position-tpsl-clickaway!
  [{:keys [store dispatch!]}]
  (let [window-object (when (exists? js/window) js/window)
        add-event-listener (some-> window-object (.-addEventListener))
        remove-event-listener (some-> window-object (.-removeEventListener))]
    (when (and (fn? add-event-listener)
               (fn? remove-event-listener)
               (some? store)
               (fn? dispatch!))
      (when-let [cleanup @position-tpsl-clickaway-cleanup]
        (cleanup)
        (reset! position-tpsl-clickaway-cleanup nil))
      (let [handler (fn [event]
                      (let [tpsl-open? (true? (get-in @store [:positions-ui :tpsl-modal :open?]))
                            reduce-open? (true? (get-in @store [:positions-ui :reduce-popover :open?]))
                            margin-open? (true? (get-in @store [:positions-ui :margin-modal :open?]))
                            spectate-mode-open? (true? (get-in @store [:account-context :spectate-ui :modal-open?]))
                            trade-blotter-id (expanded-trade-blotter-toast-id @store)
                            any-open? (or tpsl-open? reduce-open? margin-open? spectate-mode-open? trade-blotter-id)]
                        (when any-open?
                          (let [target (event-target-with-closest event)]
                            (when-not (within-position-overlay-surface? target)
                              (let [close-actions (cond-> []
                                                    tpsl-open? (conj [:actions/close-position-tpsl-modal])
                                                    reduce-open? (conj [:actions/close-position-reduce-popover])
                                                    margin-open? (conj [:actions/close-position-margin-modal])
                                                    spectate-mode-open? (conj [:actions/close-spectate-mode-modal])
                                                    trade-blotter-id (conj [:actions/dismiss-order-feedback-toast trade-blotter-id]))]
                                (when (seq close-actions)
                                  (dispatch! store nil close-actions))))))))]
        (.addEventListener window-object "mousedown" handler)
        (reset! position-tpsl-clickaway-cleanup
                (fn []
                  (.removeEventListener window-object "mousedown" handler)))))))

(defn- refresh-current-route!
  [store dispatch! new-address]
  (when (fn? dispatch!)
    (when-let [effects (seq (route-refresh/current-route-refresh-effects
                             @store
                             new-address))]
      (dispatch! store nil effects))))

(defn- request-saved-subaccount!
  "Has the wallet's subaccounts loaded before the WebSocket first connects when
   one of them is about to replace the shown account."
  [{:keys [store dispatch! local-storage-get]
    :or {local-storage-get platform/local-storage-get}}
   address]
  (when (and (fn? dispatch!)
             (saved-selection/pending? @store address local-storage-get))
    (dispatch! store nil [[:effects/api-load-subaccounts]])))

(defn install-address-handlers!
  [{:keys [store
           bootstrap-account-data!
           start-visible-account-surfaces!
           dispatch!
           add-handler!
           remove-handler!
           sync-current-address!
           stop-watching!
           start-watching!
           create-user-handler
           subscribe-user!
           unsubscribe-user!
           address-handler-reify
           sync-current-address-on-install?
           address-handler-name]
    :or {address-handler-reify reify-address-handler
         sync-current-address-on-install? true
         address-handler-name default-address-handler-name}
    :as deps}]
  (when (fn? stop-watching!)
    (stop-watching! store))
  (when (fn? remove-handler!)
    (doseq [handler-name [default-webdata2-handler-name
                          default-user-handler-name
                          address-handler-name]]
      (remove-handler! handler-name)))
  (when (fn? start-watching!)
    (start-watching! store))
  (add-handler! (create-user-handler subscribe-user! unsubscribe-user!))
  (let [on-address-changed (fn [new-address]
                             (account-bootstrap/forget-bootstrapped-account! deps)
                             (if new-address
                               (bootstrap-account-data! new-address)
                               (clear-disconnected-account-state! deps))
                             (refresh-current-route! store dispatch! new-address))]
    (add-handler!
     (if (fn? start-visible-account-surfaces!)
       (address-handler-reify on-address-changed
                              address-handler-name
                              (fn [address]
                                (start-visible-account-surfaces! address)
                                (request-saved-subaccount! deps address)))
       (address-handler-reify on-address-changed address-handler-name))))
  (when sync-current-address-on-install?
    (sync-current-address! store)))

(defn reload-address-handlers!
  [deps]
  (install-address-handlers!
   (assoc deps :sync-current-address-on-install? false)))

(defn start-critical-bootstrap!
  [{:keys [store
           fetch-asset-contexts!
           fetch-asset-selector-markets!
           mark-performance!]}]
  (let [fetch-full-list! #(fetch-asset-selector-markets! store {:phase :full})]
    (-> (if (account-surface-service/portfolio-performance-metrics-route? @store)
          (js/Promise.resolve nil)
          (let [requests (clj->js [(fetch-asset-contexts! store {:priority :high})
                                   (fetch-asset-selector-markets! store {:phase :bootstrap})])]
            (.then
             (js/Promise.all requests)
             (fn [results]
               (let [state @store]
                 (when (or (and (some? (:active-asset state))
                                (nil? (:active-market state)))
                           (route-refresh/current-page-needs-spot-catalog? state))
                   (fetch-full-list!)))
               results)
             (fn [error]
               (.then (js/Promise.allSettled requests)
                      (fn [_]
                        (when (route-refresh/current-page-needs-spot-catalog? @store)
                          (fetch-full-list!))
                        (js/Promise.reject error)))))))
        (.finally
         (fn []
           (mark-performance! "app:critical-data:ready"))))))

(defn run-deferred-bootstrap!
  [{:keys [mark-performance!]}]
  (let [bootstrap-promise
        (js/Promise.resolve nil)]
    (-> bootstrap-promise
        (.finally
         (fn []
           (mark-performance! "app:full-bootstrap:ready"))))))

(defn schedule-deferred-bootstrap!
  [{:keys [store
           schedule-idle-or-timeout!
           run-deferred-bootstrap!
           deferred-bootstrap-delay-ms]
    :as deps}]
  (when-not (:deferred-scheduled? (support/startup-state deps))
    (support/swap-startup-state! deps assoc :deferred-scheduled? true)
    (if (and store
             (account-surface-service/portfolio-performance-metrics-route? @store))
      (platform/set-timeout! run-deferred-bootstrap!
                             (support/route-aware-delay-ms deferred-bootstrap-delay-ms))
      (schedule-idle-or-timeout! run-deferred-bootstrap!))))

(defn initialize-remote-data-streams!
  [{:keys [store
           ws-url
           log-fn
           init-connection!
           init-active-ctx!
           init-candles!
           init-orderbook!
           init-trades!
           init-user-ws!
           init-webdata2!
           init-subscription-errors!
           dispatch!
           install-address-handlers!
           start-critical-bootstrap!
           schedule-deferred-bootstrap!]}]
  (log-fn "Initializing remote data streams...")
  (init-connection! ws-url)
  (init-active-ctx! store)
  (init-candles! store)
  (init-orderbook! store)
  (init-trades! store)
  (init-user-ws! store)
  (init-webdata2! store)
  (when (fn? init-subscription-errors!)
    (init-subscription-errors!))
  (install-address-handlers!)
  (when-let [asset (:active-asset @store)]
    (dispatch! store nil [[:actions/subscribe-to-asset asset]]))
  (refresh-current-route! store dispatch! nil)
  (start-critical-bootstrap!)
  (when (fn? schedule-deferred-bootstrap!)
    (schedule-deferred-bootstrap!)))
