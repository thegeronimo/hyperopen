(ns hyperopen.startup.watchers
  (:require [hyperopen.platform :as platform]))

(def ^:private active-market-display-watch-key
  ::active-market-display-cache)

(def ^:private asset-selector-markets-watch-key
  ::asset-selector-markets-cache)

(def ^:private websocket-runtime-view-watch-key
  ::ws-runtime-view)

(defn- selector-cache-refresh?
  [old-state new-state]
  (let [old-loaded-at-ms (get-in old-state [:asset-selector :loaded-at-ms])
        new-loaded-at-ms (get-in new-state [:asset-selector :loaded-at-ms])]
    (not= old-loaded-at-ms new-loaded-at-ms)))

(defn- fuller-list-already-saved?
  "True when the startup list, which has only the default perpetuals, replaces a
   list that was read from the saved copy and has more markets."
  [old-state new-state]
  (let [market-count #(count (get-in % [:asset-selector :markets]))]
    (and (= :bootstrap (get-in new-state [:asset-selector :loaded-phase]))
         (true? (get-in old-state [:asset-selector :cache-hydrated?]))
         (< (market-count new-state) (market-count old-state)))))

(def ^:private selector-cache-write-idle-timeout-ms
  1500)

(defn install-store-cache-watchers!
  [store {:keys [persist-active-market-display!
                 persist-asset-selector-markets-cache!
                 schedule-cache-write!]
          :or {schedule-cache-write! (fn [f]
                                       (platform/schedule-idle-or-timeout!
                                        f
                                        selector-cache-write-idle-timeout-ms))}}]
  (let [pending-selector-cache-write (atom nil)
        selector-cache-write-scheduled? (atom false)
        flush-selector-cache-write!
        (fn []
          (reset! selector-cache-write-scheduled? false)
          (when-let [{:keys [markets state]} @pending-selector-cache-write]
            (reset! pending-selector-cache-write nil)
            (persist-asset-selector-markets-cache! markets state)))]
  (remove-watch store active-market-display-watch-key)
  (add-watch store active-market-display-watch-key
    (fn [_ _ old-state new-state]
      (let [old-market (:active-market old-state)
            new-market (:active-market new-state)]
        (when (not= old-market new-market)
          (persist-active-market-display! new-market)))))

  (remove-watch store asset-selector-markets-watch-key)
  (add-watch store asset-selector-markets-watch-key
    (fn [_ _ old-state new-state]
      (let [old-markets (get-in old-state [:asset-selector :markets] [])
            new-markets (get-in new-state [:asset-selector :markets] [])]
        (when (and (selector-cache-refresh? old-state new-state)
                   (seq new-markets)
                   (not (identical? old-markets new-markets))
                   (not (fuller-list-already-saved? old-state new-state)))
          (reset! pending-selector-cache-write {:markets new-markets
                                                :state new-state})
          (when-not @selector-cache-write-scheduled?
            (reset! selector-cache-write-scheduled? true)
            (schedule-cache-write!
             (fn [_]
               (flush-selector-cache-write!))))))))))

(defn- status->diagnostics-event
  [status]
  (case status
    :connected :connected
    :reconnecting :reconnecting
    :disconnected :offline
    nil))

(defn- projected-health-fingerprint
  [runtime-view]
  (get-in runtime-view [:stream :health-fingerprint]))

(defn install-websocket-watchers!
  [{:keys [store
           runtime-view
           append-diagnostics-event!
           sync-websocket-health!
           on-websocket-connected!
           on-websocket-disconnected!]}]
  (when (= :connected (get-in @runtime-view [:connection :status]))
    (on-websocket-connected!))
  (remove-watch runtime-view websocket-runtime-view-watch-key)
  (add-watch runtime-view websocket-runtime-view-watch-key
    (fn [_ _ old-view new-view]
      (let [old-connection (get old-view :connection {})
            new-connection (get new-view :connection {})
            old-status (:status old-connection)
            new-status (:status new-connection)
            status-transition? (not= old-status new-status)
            old-fingerprint (projected-health-fingerprint old-view)
            new-fingerprint (projected-health-fingerprint new-view)
            transition-event (status->diagnostics-event new-status)
            transition-at-ms (or (:now-ms new-connection) (platform/now-ms))]
        (when status-transition?
          (platform/queue-microtask!
           #(do
              (when (= :reconnecting new-status)
                (swap! store update-in [:websocket-ui :reconnect-count] (fnil inc 0)))
              (when transition-event
                (append-diagnostics-event! store transition-event transition-at-ms)))))
        (when status-transition?
          (sync-websocket-health! store :force? true))
        (when status-transition?
          (if (= new-status :connected)
            (on-websocket-connected!)
            (on-websocket-disconnected!)))
        (when (not= old-fingerprint new-fingerprint)
          (sync-websocket-health! store
                                  :projected-fingerprint new-fingerprint))))))
