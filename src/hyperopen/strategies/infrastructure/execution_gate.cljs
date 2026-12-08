(ns hyperopen.strategies.infrastructure.execution-gate
  "Whether a Strategies sleeve may OPEN positions from this browser
  (HO-SPEC-015 section 6, Milestone 4).

  Placement needs both the build (`config/STRATEGIES_EXECUTION`, false by
  default in every build) and an explicit opt-in by this browser:
       localStorage.setItem('hyperopen.strategies.execution', 'on')
  Any other value, or no value, leaves placement off. Reduce-only closes,
  cancels and the flatten control never consult this gate."
  (:require [clojure.string :as str]
            [hyperopen.config :as config]
            [hyperopen.platform :as platform]))

(def arm-key "hyperopen.strategies.execution")

(defn- read-key [k]
  (try (some-> (platform/local-storage-get k) str str/trim str/lower-case not-empty)
       (catch :default _ nil)))

(defn armed?
  "True only when this browser opted in with the exact value \"on\"."
  []
  (= "on" (read-key arm-key)))

(defn built?
  []
  (config/strategies-execution-built?))

(defn enabled?
  "True when the build includes placement and this browser opted in."
  []
  (boolean (and (built?) (armed?))))

(defn status
  "`:off-in-build`, `:not-armed` or `:on`, for the settings screen."
  []
  (cond
    (not (built?)) :off-in-build
    (not (armed?)) :not-armed
    :else :on))
