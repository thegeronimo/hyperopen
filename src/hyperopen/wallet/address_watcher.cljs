(ns hyperopen.wallet.address-watcher
  "Watches wallet address changes and manages associated subscriptions.
   
   This module follows SOLID principles:
   - Single Responsibility: Only handles address change reactions
   - Open/Closed: Extensible via subscription handlers
   - Liskov Substitution: All handlers follow the same protocol
   - Interface Segregation: Minimal, focused handler interface
   - Dependency Inversion: Depends on abstractions, not concrete implementations"
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.account.surface-arrival :as surface-arrival]
            [hyperopen.telemetry :as telemetry]))

(defprotocol IAddressChangeHandler
  "Protocol for handling wallet address changes"
  (on-address-changed [this old-address new-address]
    "Called when wallet address changes. Both addresses can be nil.")
  (get-handler-name [this]
    "Returns a unique name for this handler for logging/debugging"))

(defprotocol IWatchedValueHandler
  "Optional protocol for handlers that need to react to a state-derived value
   other than the plain effective account address."
  (watched-value [this state]
    "Returns the comparable watched value for the given state. State can be nil."))

(defprotocol IEarlyAddressHandler
  "Optional protocol for handlers that have work for a new address which does
   not need the WebSocket. `on-address-changed` still follows once it connects."
  (on-early-address-changed [this new-address]
    "Called when the address changes before the WebSocket has connected for the
     first time. The address can be nil."))

(defonce ^:private address-watcher-state
  (atom {:handlers []
         :current-address nil
         :watching? false
         :pending-subscription nil
         :ws-connected? false
         :ws-connected-before? false}))

(def ^:private address-watcher-key
  :hyperopen.wallet.address-watcher/address-watcher)

(defn- default-watch-value
  [state]
  (account-context/effective-account-address state))

(defn- handler-watch-value
  [handler state]
  (if (satisfies? IWatchedValueHandler handler)
    (watched-value handler state)
    (default-watch-value state)))

(defn- handler-change-events
  [handlers old-state new-state]
  (reduce (fn [acc handler]
            (let [old-value (handler-watch-value handler old-state)
                  new-value (handler-watch-value handler new-state)]
              (if (not= old-value new-value)
                (conj acc {:handler handler
                           :old-value old-value
                           :new-value new-value})
                acc)))
          []
          handlers))

(defn- pending-events
  "For each of the `handlers` one change that stands for all it has not been told
   about: from the value it was last told, which can be the new one again, to the
   latest."
  [handlers {:keys [old-state new-state earlier-events]}]
  (let [last-events (handler-change-events handlers old-state new-state)
        event-by-name (reduce (fn [acc {:keys [handler] :as event}]
                                (update acc
                                        (get-handler-name handler)
                                        #(merge event (select-keys % [:old-value]))))
                              {}
                              (concat earlier-events last-events))]
    (into []
          (keep (fn [handler]
                  (some-> (get event-by-name (get-handler-name handler))
                          (assoc :handler handler))))
          handlers)))

(defn add-handler!
  "Add a handler for address changes. Handler must implement IAddressChangeHandler"
  [handler]
  {:pre [(satisfies? IAddressChangeHandler handler)]}
  (swap! address-watcher-state update :handlers conj handler)
  (telemetry/log! (str "Added address change handler: " (get-handler-name handler))))

(defn remove-handler!
  "Remove a handler by name"
  [handler-name]
  (swap! address-watcher-state 
         update :handlers 
         (fn [handlers]
           (filterv #(not= (get-handler-name %) handler-name) handlers)))
  (telemetry/log! (str "Removed address change handler: " handler-name)))

(defn- notify-early-handlers!
  [events]
  (doseq [{:keys [handler new-value]} events
          :when (satisfies? IEarlyAddressHandler handler)]
    (try
      (on-early-address-changed handler new-value)
      (catch js/Error e
        (telemetry/log! (str "Error in early address change handler "
                             (get-handler-name handler) ": "
                             (.-message e)))))))

(defn- pending-change
  "The change from `old-state` to `new-state`, with what the handlers have not
   been told of the `previous` pending one."
  [handlers previous old-state new-state]
  (let [earlier-events (when previous
                         (pending-events handlers previous))]
    (cond-> {:old-state old-state
             :new-state new-state
             :old-address (default-watch-value old-state)
             :new-address (default-watch-value new-state)}
      (seq earlier-events) (assoc :earlier-events earlier-events))))

(defn- notify-handlers!
  "Notify all registered handlers of address change"
  [old-state new-state]
  (let [{:keys [handlers ws-connected? ws-connected-before?]} @address-watcher-state
        events (handler-change-events handlers old-state new-state)
        new-address (default-watch-value new-state)]
    (when (seq events)
      (if ws-connected?
        (doseq [{:keys [handler old-value new-value]} events]
          (try
            (on-address-changed handler old-value new-value)
            (catch js/Error e
              (telemetry/log! (str "Error in address change handler "
                                   (get-handler-name handler) ": "
                                   (.-message e))))))
        (do
          (telemetry/log! "WebSocket not connected, storing pending subscription for address:" new-address)
          (swap! address-watcher-state update :pending-subscription
                 #(pending-change handlers % old-state new-state))
          (when-not ws-connected-before?
            (notify-early-handlers! events)))))))

(defn- outage?
  "True while a WebSocket that has been connected is down."
  [{:keys [ws-connected? ws-connected-before?]}]
  (and ws-connected-before? (not ws-connected?)))

(defn- address-change-listener
  "Watch function that detects address changes"
  [_ store old-state new-state]
  (let [old-address (default-watch-value old-state)
        new-address (default-watch-value new-state)
        handlers (get @address-watcher-state :handlers)
        events (handler-change-events handlers old-state new-state)]
    
    (when (and (get @address-watcher-state :watching?)
               (seq events))
      (when (not= old-address new-address)
        (telemetry/log! (str "Wallet address changed: " old-address " -> " new-address))
        (when (outage? @address-watcher-state)
          (swap! store surface-arrival/forget-owner)))

      (swap! address-watcher-state assoc :current-address new-address)
      
      (notify-handlers! old-state new-state))))

(defn- process-pending-subscription!
  "Process any pending subscription when WebSocket connects"
  []
  (when-let [pending (get @address-watcher-state :pending-subscription)]
    (let [handlers (get @address-watcher-state :handlers)
          events (pending-events handlers pending)]
      (telemetry/log! "Processing pending subscription for address:" (:new-address pending))
      (doseq [{:keys [handler old-value new-value]} events]
        (try
          (on-address-changed handler old-value new-value)
          (catch js/Error e
            (telemetry/log! (str "Error in pending subscription handler "
                                 (get-handler-name handler) ": "
                                 (.-message e))))))
      (swap! address-watcher-state assoc :pending-subscription nil))))

(defn on-websocket-connected!
  "Called when WebSocket connection is established"
  []
  (telemetry/log! "Address watcher: WebSocket connected")
  (swap! address-watcher-state assoc
         :ws-connected? true
         :ws-connected-before? true)
  (process-pending-subscription!))

(defn on-websocket-disconnected!
  "Called when WebSocket connection is lost"
  []
  (telemetry/log! "Address watcher: WebSocket disconnected")
  (swap! address-watcher-state assoc :ws-connected? false))

(defn start-watching!
  "Start watching for wallet address changes on the given store atom"
  [store]
  (when-not (get @address-watcher-state :watching?)
    (telemetry/log! "Starting wallet address watcher...")
    (add-watch store address-watcher-key address-change-listener)
    (swap! address-watcher-state assoc :watching? true)
    
    (let [current-address (default-watch-value @store)]
      (swap! address-watcher-state assoc :current-address current-address)
      (telemetry/log! (str "Initial effective account address: " current-address)))))

(defn stop-watching!
  "Stop watching for wallet address changes"
  [store]
  (when (get @address-watcher-state :watching?)
    (telemetry/log! "Stopping wallet address watcher...")
    (remove-watch store address-watcher-key)
    (swap! address-watcher-state assoc :watching? false)))

(defn sync-current-address!
  "Process the current wallet address after handlers are registered.
   This ensures an already-connected wallet is bootstrapped even without
   a fresh `accountsChanged` event."
  [store]
  (let [current-address (default-watch-value @store)]
    (swap! address-watcher-state assoc :current-address current-address)
    (notify-handlers! nil @store)))
