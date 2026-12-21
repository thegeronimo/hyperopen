(ns hyperopen.core
  (:require [hyperopen.app.bootstrap :as app-bootstrap]
            [hyperopen.app.startup :as app-startup]
            [hyperopen.platform :as platform]
            [hyperopen.position-risk.runtime :as risk]
            [hyperopen.runtime.state :as runtime-state]
            [hyperopen.system :as app-system]
            [hyperopen.telemetry.console-warning :as console-warning]))

(def make-system
  app-system/make-system)

(def store
  app-system/store)

(defn initialize-remote-data-streams!
  []
  (app-startup/initialize-remote-data-streams!
   {:runtime app-system/runtime
    :store store}))

(defn- bootstrap-runtime!
  []
  (app-bootstrap/ensure-runtime-bootstrapped!
   app-system/runtime
   #(app-bootstrap/bootstrap-runtime!
     {:runtime app-system/runtime
      :store store})))

(defn- init-app!
  []
  (app-startup/init!
   {:runtime app-system/runtime
    :store store}))

(defn- rethrow-in-task!
  [error]
  (platform/set-timeout! #(throw error) 0))

(defn start!
  "Start the app once. Runtime registration and startup run in a task after
   the one that evaluated the main module, so boot never forms one long task.
   They stay in the same task as each other: no frame may render the store
   before startup restores the persisted UI state, or the first paint shows
   defaults that then shift. Returns a promise that settles when startup has
   run."
  []
  (when (runtime-state/mark-app-started! app-system/runtime)
    (console-warning/emit-warning!)
    (-> (platform/yield-to-main!)
        (.then (fn [_]
                 (bootstrap-runtime!)
                 (let [result (init-app!)]
                   (risk/start! store)
                   result)))
        (.catch rethrow-in-task!))))

(defn init
  []
  (start!))

(defn reload
  []
  (app-bootstrap/reload!
   {:runtime app-system/runtime
    :store store}))
