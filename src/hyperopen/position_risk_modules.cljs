(ns hyperopen.position-risk-modules
  "Loader for the lazy :position_risk shadow module (same pattern as
  hyperopen.margin-rec-modules), keeping the once-a-second position risk and
  volatility runtime out of the startup download.

  `start-when-idle!` loads the module once the main thread is idle and starts
  the runtime once. A failed load is seldom retried: the module loader already
  tries each load three times over 25 seconds, and no other module can load
  meanwhile, not even the one that signs orders."
  (:require [goog.object :as gobj]
            [hyperopen.platform :as platform]
            [hyperopen.telemetry :as telemetry]
            [shadow.loader :as loader]))

(def ^:private position-risk-module-name
  "position_risk")

(def ^:private start-export-path
  ["hyperopen" "position_risk" "module" "start"])

(def idle-timeout-ms
  "The load starts at the first idle moment, or after this long."
  2000)

(def retry-delay-ms
  300000)

(defonce ^:private started?* (atom false))

(defn reset-position-risk-module-state!
  []
  (reset! started?* false))

(defn- resolve-exported-start
  []
  (let [root (or (some-> js/goog .-global)
                 js/globalThis)
        start! (reduce (fn [acc segment]
                         (when acc
                           (gobj/get acc segment)))
                       root
                       start-export-path)]
    (when (fn? start!)
      start!)))

(defn- start-once!
  [store]
  (if-let [start! (resolve-exported-start)]
    (when (compare-and-set! started?* false true)
      (start! store))
    (throw (js/Error. "Loaded position risk module without its start function."))))

(defn- load-and-start!
  [store]
  (-> (if (resolve-exported-start)
        (js/Promise.resolve nil)
        (loader/load position-risk-module-name))
      (.then (fn [_] (start-once! store)))
      (.catch (fn [error]
                (telemetry/log! "Position risk module load failed" (str error))
                (platform/set-timeout! #(load-and-start! store) retry-delay-ms)
                nil))))

(defn start-when-idle!
  [store]
  (platform/schedule-idle-or-timeout! #(load-and-start! store) idle-timeout-ms)
  nil)
