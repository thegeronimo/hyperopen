(ns hyperopen.funding-modules.runtime
  "The eager funding workflow shim. The funding modal's action handlers and
  workflow effects live in the lazy :funding_modal module; this namespace
  registers their keys at boot and keeps every dispatch they get:

  - A funding action dispatched while the module is loaded runs its handler
    synchronously, exactly as before. Dispatched before the module loads
    (only the modal openers can be: every other funding action is dispatched
    from the modal itself or its effects), it emits
    `:effects/load-funding-module-then-dispatch`, which loads the module and
    dispatches the same action, with the same arguments, once.
  - A workflow effect run before the module loads loads it first.
  - The module loader retries a failed fetch on its own, and dispatches
    queue on the pending load. If the load finally rejects, a queued action
    shows an error toast, and the next dispatch starts a new load."
  (:require [nexus.registry :as nxr]
            [hyperopen.funding-modules :as funding-modules]
            [hyperopen.runtime.effect-adapters.order :as order-adapters]
            [hyperopen.telemetry :as telemetry]))

(def modal-action-handler-keys
  "Funding action handler keys the module registers. `:set-funding-modal`
  is registered with the core action adapters instead."
  [:open-funding-send-modal
   :open-funding-transfer-modal
   :open-funding-withdraw-modal
   :open-funding-deposit-modal
   :close-funding-modal
   :handle-funding-modal-keydown
   :set-funding-modal-field
   :search-funding-deposit-assets
   :search-funding-withdraw-assets
   :select-funding-deposit-asset
   :return-to-funding-deposit-asset-select
   :return-to-funding-withdraw-asset-select
   :enter-funding-deposit-amount
   :set-funding-deposit-amount-to-minimum
   :enter-funding-transfer-amount
   :select-funding-withdraw-asset
   :enter-funding-withdraw-destination
   :enter-funding-withdraw-amount
   :set-hyperunit-lifecycle
   :clear-hyperunit-lifecycle
   :set-hyperunit-lifecycle-error
   :set-funding-transfer-direction
   :set-funding-amount-to-max
   :submit-funding-send
   :submit-funding-transfer
   :submit-funding-withdraw
   :submit-funding-deposit
   :set-funding-transfer-location
   :swap-funding-transfer-locations
   :select-funding-transfer-asset
   :set-funding-transfer-amount-percent
   :submit-funding-transfer-gas-topup
   :reset-funding-transfer-evm
   :retry-funding-transfer-capability
   :add-funding-transfer-token-to-wallet])

(def compat-action-handler-key
  :set-funding-modal)

(def action-handler-keys
  "Every action handler key the module exports."
  (conj modal-action-handler-keys compat-action-handler-key))

(def effect-handler-keys
  "Workflow effect handler keys the module exports."
  [:api-fetch-hyperunit-fee-estimate
   :api-fetch-hyperunit-withdrawal-queue
   :api-submit-funding-send
   :api-submit-funding-transfer
   :api-submit-funding-withdraw
   :api-submit-funding-deposit
   :fetch-hyperevm-in-flight-receipt
   :wallet-watch-asset])

(def redispatch-effect-id
  :effects/load-funding-module-then-dispatch)

(defn- action-id
  [handler-key]
  (keyword "actions" (name handler-key)))

(def redispatchable-action-ids
  "The only actions `:effects/load-funding-module-then-dispatch` dispatches."
  (into #{} (map action-id) action-handler-keys))

(def load-failed-message
  "Couldn't load funding. Check your connection and try again.")

(defn lazy-action-handler
  "The action handler for `handler-key`: the module's handler once it is
  loaded, else one effect that loads the module and dispatches the action."
  [handler-key]
  (let [action-id* (action-id handler-key)]
    (fn [state & args]
      (if-let [handler (funding-modules/action-handler handler-key)]
        (apply handler state args)
        [[redispatch-effect-id (into [action-id*] args)]]))))

(defn lazy-action-deps
  "The funding modal action handlers, keyed as the module registers them."
  []
  (into {} (map (fn [k] [k (lazy-action-handler k)])) modal-action-handler-keys))

(defn load-funding-module-then-dispatch
  "Effect handler: load the funding module, then dispatch `action` once.
  Refuses actions outside `redispatchable-action-ids`. Only a failed load
  shows the load-failure toast; an error from the dispatched action rejects
  the returned promise."
  [_ store action]
  (let [action-id* (when (vector? action) (first action))]
    (if-not (contains? redispatchable-action-ids action-id*)
      (do
        (telemetry/log! "Funding redispatch refused" (pr-str action-id*))
        (js/Promise.resolve nil))
      (.then (funding-modules/load-funding-module!)
             (fn [_]
               (nxr/dispatch store nil [action]))
             (fn [err]
               (telemetry/log! "Funding module load failed" (pr-str action-id*) (str err))
               (order-adapters/show-order-feedback-toast! store :error load-failed-message)
               nil)))))

(defn lazy-effect-handler
  "The effect handler for `handler-key`: the module's handler, loading the
  module first when it is not loaded yet. A failed load resolves to nil; an
  error or rejection from the handler itself propagates."
  [handler-key]
  (fn [ctx store & args]
    (if-let [handler (funding-modules/effect-handler handler-key)]
      (apply handler ctx store args)
      (.then (funding-modules/load-funding-module!)
             (fn [_]
               (if-let [handler (funding-modules/effect-handler handler-key)]
                 (apply handler ctx store args)
                 (throw (js/Error. (str "Funding effect handler unavailable: " handler-key)))))
             (fn [err]
               (telemetry/log! "Funding effect not run: module load failed"
                               (str handler-key)
                               (str err))
               nil)))))

(defn lazy-effect-deps
  "The funding workflow effect handlers, keyed as the module registers them."
  []
  (into {} (map (fn [k] [k (lazy-effect-handler k)])) effect-handler-keys))

(defn transfer-capacity-refresh-index
  "For the HyperEVM balance poller: the token index the open Transfer draft
  needs re-read at `now-ms`, or nil. Without the module no Transfer draft
  can be open, so nil until it loads."
  [state now-ms]
  (when-let [f (funding-modules/export-fn :transfer-capacity-refresh-index)]
    (f state now-ms)))
