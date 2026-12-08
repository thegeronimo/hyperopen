(ns hyperopen.portfolio.optimizer.infrastructure.deferred-watchers
  "Eager stand-ins for the optimizer store watchers that ship in the lazy
  portfolio route module (draft autosave and restore, working-order refresh).

  The bootstrap hands `installer` functions to the runtime watcher install as
  before. Each records its deps together with the store value at that moment
  (`:baseline-state`) and the store value when the current route was entered
  (`:route-baseline-state`, kept current until the module registers). When the
  module evaluates it registers its real installers, which run at once for
  every recorded install, before any optimizer action or effect from the
  module can run. The baselines let a module installer replay what its watcher
  would have seen had it been installed at boot; route-gated watchers replay
  only what happened on the current route. Registration and bootstrap may
  happen in either order; a repeated bootstrap (hot reload) reinstalls. An
  installer that throws is skipped and its error rethrown in a later task, so
  it is reported but cannot stop the module from finishing evaluation."
  (:require [hyperopen.platform :as platform]
            [hyperopen.telemetry :as telemetry]))

(defonce ^:private recorded-deps* (atom {}))
(defonce ^:private module-installers* (atom nil))

(def ^:private route-path
  [:router :path])

(defn- route-entry-watch-key
  [installer-key]
  [::route-entry installer-key])

(defn reset-for-tests!
  []
  (reset! recorded-deps* {})
  (reset! module-installers* nil))

(defn- run-installer!
  [installers installer-key deps]
  (when-let [install! (get installers installer-key)]
    (try
      (install! deps)
      (catch :default err
        (telemetry/log! "Optimizer watcher install failed" (str installer-key) (str err))
        (platform/set-timeout! #(throw err) 0)
        nil))))

(defn- track-route-entry!
  [store installer-key]
  (add-watch store
             (route-entry-watch-key installer-key)
             (fn [_ _ old-state new-state]
               (when (not= (get-in old-state route-path)
                           (get-in new-state route-path))
                 (swap! recorded-deps*
                        (fn [recorded]
                          (if (identical? store (get-in recorded [installer-key :store]))
                            (assoc-in recorded [installer-key :route-baseline-state] new-state)
                            recorded)))))))

(defn- stop-tracking-route-entry!
  [installer-key {:keys [store]}]
  (when store
    (remove-watch store (route-entry-watch-key installer-key))))

(defn- recorded-deps
  [installer-key]
  (get @recorded-deps* installer-key))

(defn installer
  "A bootstrap installer for the module watcher group `installer-key`."
  [installer-key]
  (fn [{:keys [store] :as deps}]
    (let [state (when store @store)
          deps* (assoc deps
                       :baseline-state state
                       :route-baseline-state state)]
      (when-let [previous (recorded-deps installer-key)]
        (stop-tracking-route-entry! installer-key previous))
      (swap! recorded-deps* assoc installer-key deps*)
      (if-let [installers @module-installers*]
        (run-installer! installers installer-key deps*)
        (when store
          (track-route-entry! store installer-key)))
      store)))

(defn register-module-installers!
  "Called by the portfolio route module when it evaluates, with a map of
  installer key to install function."
  [installers]
  (reset! module-installers* installers)
  (doseq [[installer-key deps] @recorded-deps*]
    (stop-tracking-route-entry! installer-key deps)
    (run-installer! installers installer-key (recorded-deps installer-key)))
  installers)

(defn module-installed?
  []
  (some? @module-installers*))
