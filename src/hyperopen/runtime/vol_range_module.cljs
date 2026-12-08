(ns hyperopen.runtime.vol-range-module
  "Lazy-module entry for the Vol Range runtime (the :vol_range shadow module,
  with `hyperopen.views.vol-range-module`): action and effect handlers, the
  store watchers and the raw user-stream taps. Loaded on demand through
  hyperopen.vol-range-modules; nothing in here may be required from :main."
  (:require [hyperopen.config :as config]
            [hyperopen.platform :as platform]
            [hyperopen.runtime.collaborators.vol-range :as vol-range-collaborators]
            [hyperopen.runtime.effect-adapters.vol-range-execution :as vol-range-execution]
            [hyperopen.runtime.effect-adapters.vol-range-report :as vol-range-report]
            [hyperopen.vol-range.execution-actions :as execution-actions]
            [hyperopen.vol-range.infrastructure.execution-watcher :as execution-watcher]
            [hyperopen.vol-range.infrastructure.freshness-watcher :as freshness-watcher]
            [hyperopen.vol-range.infrastructure.live-ingress :as live-ingress]
            [hyperopen.vol-range.infrastructure.report-watcher :as report-watcher]))

(defn ^:export action-deps
  []
  {:vol-range (vol-range-collaborators/action-deps)
   :vol-range-execution (vol-range-collaborators/execution-action-deps)
   :vol-range-report (vol-range-collaborators/report-action-deps)})

(defn ^:export effect-deps
  []
  {:vol-range-execute vol-range-execution/vol-range-execute
   :vol-range-report vol-range-report/vol-range-report})

(defn- execution-active? []
  (and (config/vol-range-preview-enabled?) (config/vol-range-execution-built?)))

(defn- catch-up-ladder-sync!
  "The execution watcher syncs ladders when the trading account or market
  changes; installed after the account is already known, it would never see
  that change, so sync once for the current one."
  [{:keys [store dispatch!]}]
  (when (and (execution-active?)
             (first (execution-actions/sync-key @store)))
    (platform/queue-microtask!
     #(dispatch! store nil [[:actions/sync-vol-ladders]]))))

(defn ^:export install-runtime!
  "Install every Vol Range store watcher and the live ingress (each install
  replaces a previous one), then catch up on a ladder sync the watcher could
  not see."
  [deps]
  (freshness-watcher/install-vol-range-freshness-watcher! deps)
  (execution-watcher/install-vol-range-execution-watcher! deps)
  (live-ingress/install! deps)
  (report-watcher/install-vol-range-report-watcher! deps)
  (catch-up-ladder-sync! deps)
  nil)

(defn ^:export user-stream-taps
  []
  (live-ingress/user-stream-taps))

(goog/exportSymbol "hyperopen.runtime.vol_range_module.action_deps" action-deps)
(goog/exportSymbol "hyperopen.runtime.vol_range_module.effect_deps" effect-deps)
(goog/exportSymbol "hyperopen.runtime.vol_range_module.install_runtime_BANG_" install-runtime!)
(goog/exportSymbol "hyperopen.runtime.vol_range_module.user_stream_taps" user-stream-taps)
