(ns hyperopen.vol-range-modules.runtime
  "The eager Vol Range runtime shim. The Vol Range watchers, live ingress,
  action handlers and effect adapters live in the lazy :vol_range module;
  this namespace keeps the boot-time contract they had in :main:

  - `install-vol-range-runtime!` (the bootstrap's Vol Range installer) writes
    the execution gate flags the Vol ladders tab reads, then loads the module
    and installs its watchers as soon as Vol Range can matter: an account is
    known, the order type is Scale, or a Vol Range tab is selected. A failed
    load is retried on a timer while Vol Range is still wanted, backing off
    from `retry-delay-ms` to `max-retry-delay-ms`.
  - `user-stream-taps` are stable taps for the account stream. Until the
    module is installed they keep every raw message, in order, and replay
    them right after the watchers are installed, so no fill reaches the
    ladders or the report ledger late or not at all.
  - `lazy-action-deps` and `lazy-effect-deps` register the Vol Range handler
    keys; effects load the module first, actions require it (only module
    views and module watchers dispatch them)."
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.config :as config]
            [hyperopen.platform :as platform]
            [hyperopen.telemetry :as telemetry]
            [hyperopen.vol-range-modules :as vol-range-modules]
            [hyperopen.vol-range.infrastructure.execution-gate :as gate]))

(def action-handler-keys
  "Handler keys of the Vol Range action groups, as the module registers them."
  {:vol-range [:select-scale-mode
               :update-vol-range-draft
               :set-vol-range-sell-quantity-percent
               :apply-vol-range-remediation
               :open-vol-range-review
               :close-vol-range-review
               :handle-vol-range-review-keydown
               :set-vol-range-ui-flag
               :refresh-vol-range-daily-candles]
   :vol-range-execution [:place-vol-range-orders
                         :cancel-vol-ladder
                         :refresh-vol-ladder
                         :select-vol-ladder
                         :sync-vol-ladders
                         :reconcile-open-vol-ladders
                         :resync-vol-ladders
                         :open-vol-ladder-repair
                         :refresh-vol-ladder-repair
                         :toggle-vol-ladder-repair-leg
                         :close-vol-ladder-repair
                         :handle-vol-ladder-repair-keydown
                         :submit-vol-ladder-repair
                         :preview-vol-ladder-update
                         :open-vol-ladder-update
                         :close-vol-ladder-update
                         :handle-vol-ladder-update-keydown
                         :cancel-vol-ladder-for-update
                         :check-vol-ladder-update
                         :toggle-vol-ladder-update-rejected
                         :review-vol-ladder-replacement
                         :stop-vol-ladder-update]
   :vol-range-report [:load-vol-range-report
                      :refresh-vol-range-report
                      :select-vol-range-report-campaign
                      :request-start-vol-range-tracking
                      :cancel-start-vol-range-tracking
                      :confirm-start-vol-range-tracking
                      :select-vol-range-report-window
                      :set-vol-range-report-covered-subset
                      :refresh-vol-range-report-marks
                      :set-vol-range-report-ui-flag
                      :export-vol-range-report]})

(def effect-handler-keys
  [:vol-range-execute :vol-range-report])

(def retry-delay-ms
  "After a failed module load, the next load waits at least this long."
  5000)

(def max-retry-delay-ms
  "The longest wait between retries after repeated failed module loads."
  60000)

(def max-buffered-taps
  "Raw account-stream messages kept while the module loads; past this the
  oldest are dropped (the REST reconciliation and backfill recover them)."
  1000)

(def ^:private watch-key ::vol-range-load-trigger)

(defonce ^:private install-deps* (atom nil))
(defonce ^:private installed?* (atom false))
(defonce ^:private load-state* (atom {:inflight? false :retry-at-ms nil :failures 0}))
(defonce ^:private tap-buffer* (atom []))
(defonce ^:private module-taps* (atom nil))

(defn reset-for-tests!
  []
  (reset! install-deps* nil)
  (reset! installed?* false)
  (reset! load-state* {:inflight? false :retry-at-ms nil :failures 0})
  (reset! tap-buffer* [])
  (reset! module-taps* nil))

(defn- execution-active? []
  (and (config/vol-range-preview-enabled?) (config/vol-range-execution-built?)))

(defn- keyword-of [x]
  (cond (keyword? x) x
        (string? x) (keyword x)
        :else nil))

(def ^:private trigger-paths
  "Everything `load-wanted?` reads, compared by identity first so most store
  changes cost nothing."
  [[:wallet]
   [:account-context]
   [:router :path]
   [:order-form :type]
   [:account-info :selected-tab]
   [:portfolio-ui :account-info-tab]])

(defn load-wanted?
  "True when Vol Range can matter for `state`: an account is known, the
  order type is Scale, or the Vol ladders or Portfolio Vol Range tab is
  selected."
  [state]
  (boolean
   (or (some? (account-context/effective-account-address state))
       (= :scale (keyword-of (get-in state [:order-form :type])))
       (= :vol-ladders (keyword-of (get-in state [:account-info :selected-tab])))
       (= :vol-range (keyword-of (get-in state [:portfolio-ui :account-info-tab]))))))

(defn- inputs-changed?
  [old-state new-state]
  (boolean (some (fn [path] (not (identical? (get-in old-state path) (get-in new-state path))))
                 trigger-paths)))

(defn- replay-buffered-taps!
  [taps]
  (let [buffered @tap-buffer*]
    (reset! tap-buffer* [])
    (doseq [[kind store msg received-at-ms] buffered]
      (when-let [f (get taps kind)]
        (try
          (f store msg received-at-ms)
          (catch :default e
            (telemetry/log! "Vol Range buffered tap failed" (str kind) (str e))))))))

(defn- install-module-runtime!
  "Install the module's watchers with the bootstrap deps, record the load in
  the store, then hand the buffered raw messages to the module's taps."
  [{:keys [store] :as deps}]
  (when-let [install! (vol-range-modules/export-fn :install-runtime!)]
    (install! deps)
    (reset! installed?* true)
    (let [taps ((vol-range-modules/export-fn :user-stream-taps))]
      (reset! module-taps* taps)
      (when-not (vol-range-modules/module-loaded? @store)
        (swap! store vol-range-modules/mark-loaded))
      (replay-buffered-taps! taps))))

(defn- retry-allowed?
  [{:keys [inflight? retry-at-ms]} now-ms]
  (and (not inflight?)
       (or (nil? retry-at-ms)
           (>= now-ms retry-at-ms))))

(defn retry-delay-after
  "The wait before the next load after `failures` consecutive failed loads."
  [failures]
  (min max-retry-delay-ms
       (* retry-delay-ms (js/Math.pow 2 (max 0 (dec failures))))))

(declare request-load!)

(defn- schedule-retry!
  [store delay-ms]
  (platform/set-timeout!
   (fn []
     (when (and (not @installed?*)
                (load-wanted? @store))
       (request-load!)))
   delay-ms))

(defn request-load!
  "Load the module and install its runtime, unless installed, loading, or
  inside the retry delay after a failure."
  []
  (when-let [deps @install-deps*]
    (cond
      @installed?* nil

      (vol-range-modules/ready?)
      (install-module-runtime! deps)

      (retry-allowed? @load-state* (platform/now-ms))
      (do
        (swap! load-state* assoc :inflight? true)
        (-> (vol-range-modules/load-vol-range-module!)
            (.then (fn [_]
                     (reset! load-state* {:inflight? false :retry-at-ms nil :failures 0})
                     (when-not @installed?*
                       (install-module-runtime! deps))))
            (.catch (fn [err]
                      (let [failures (inc (:failures @load-state* 0))
                            delay-ms (retry-delay-after failures)]
                        (reset! load-state* {:inflight? false
                                             :retry-at-ms (+ (platform/now-ms) delay-ms)
                                             :failures failures})
                        (telemetry/log! "Vol Range module load failed" (str err))
                        (schedule-retry! (:store deps) delay-ms)))))))))

(defn- write-execution-gate!
  "The flags the execution watcher writes at install, written eagerly so the
  Vol ladders tab shows before the module loads."
  [store]
  (when (execution-active?)
    (swap! store update-in [:vol-range :execution] merge
           {:enabled? (gate/enabled?) :max-ladder-usdc (gate/max-ladder-usdc)})))

(defn install-vol-range-runtime!
  "Bootstrap installer for Vol Range (`{:store :dispatch!}`). Idempotent: a
  reinstall (hot reload) reinstalls the module's watchers when it is loaded."
  [{:keys [store] :as deps}]
  (reset! install-deps* deps)
  (reset! installed?* false)
  (write-execution-gate! store)
  (remove-watch store watch-key)
  (add-watch store watch-key
             (fn [_ _ old-state new-state]
               (when (and (not @installed?*)
                          (inputs-changed? old-state new-state)
                          (load-wanted? new-state))
                 (request-load!))))
  (when (or (vol-range-modules/ready?)
            (seq @tap-buffer*)
            (load-wanted? @store))
    (request-load!))
  store)

(defn- buffer-tap!
  [kind store msg received-at-ms]
  (swap! tap-buffer* (fn [buffered]
                       (let [buffered* (conj buffered [kind store msg received-at-ms])]
                         (if (> (count buffered*) max-buffered-taps)
                           (subvec buffered* (- (count buffered*) max-buffered-taps))
                           buffered*))))
  (request-load!))

(defn- shim-tap
  [kind]
  (fn [store msg received-at-ms]
    (if-let [f (get @module-taps* kind)]
      (f store msg received-at-ms)
      (when-not @module-taps*
        (buffer-tap! kind store msg received-at-ms)))))

(defn user-stream-taps
  "Raw user-stream taps for the account runtime: buffering shims in a build
  that includes placement, none otherwise (the module's own taps are empty
  then too)."
  []
  (if (execution-active?)
    {:on-raw-user-fills (shim-tap :on-raw-user-fills)
     :on-raw-open-orders (shim-tap :on-raw-open-orders)}
    {}))

(defn- action-handler
  [handler-path]
  (fn [& args]
    (if-let [handler (some-> (vol-range-modules/export-fn :action-deps)
                             (apply [])
                             (get-in handler-path))]
      (apply handler args)
      (throw (js/Error. (str "Vol Range module not loaded for action " (pr-str handler-path)))))))

(defn lazy-action-deps
  "The Vol Range action groups, each handler resolved from the module."
  []
  (into {}
        (map (fn [[group handler-keys]]
               [group (into {}
                            (map (fn [k] [k (action-handler [group k])]))
                            handler-keys)]))
        action-handler-keys))

(defn- effect-handler
  [handler-key]
  (fn [ctx store & args]
    (let [run! (fn []
                 (if-let [handler (get ((vol-range-modules/export-fn :effect-deps)) handler-key)]
                   (apply handler ctx store args)
                   (throw (js/Error. (str "Vol Range effect handler unavailable: " handler-key)))))]
      (if (vol-range-modules/ready?)
        (run!)
        (.then (vol-range-modules/load-vol-range-module!)
               (fn [_] (run!))
               (fn [err]
                 (telemetry/log! "Vol Range effect dropped: module load failed"
                                 (str handler-key)
                                 (str err))
                 nil))))))

(defn lazy-effect-deps
  "The Vol Range effect handlers; each loads the module before it runs."
  []
  (into {} (map (fn [k] [k (effect-handler k)])) effect-handler-keys))
