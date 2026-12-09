(ns hyperopen.runtime.effect-adapters.hyperevm
  "IO boundary for the HyperEVM effects: binds the reads in
   `hyperopen.hyperevm.effects` to the public HyperEVM RPC client, the
   rate-limited HyperCore info client, the clock and the logger, and the
   Transfer follow-ups (background receipt resolution, add to wallet) to
   the lazy funding module."
  (:require [hyperopen.api.default :as api]
            [hyperopen.funding-modules.runtime :as funding-runtime]
            [hyperopen.hyperevm.effects :as hyperevm-effects]
            [hyperopen.hyperevm.infrastructure.rpc :as rpc]
            [hyperopen.platform :as platform]
            [hyperopen.telemetry :as telemetry]))

(defn fetch-hyperevm-balances-effect
  [_ store plan]
  (hyperevm-effects/fetch-hyperevm-balances!
   {:store store
    :plan plan
    :read-balances! rpc/read-balances!
    :rpc-deps {}
    :now-ms-fn platform/now-ms
    :log-fn telemetry/log!}))

(defn fetch-hyperevm-core-bridge-balance-effect
  [_ store index address]
  (hyperevm-effects/fetch-core-bridge-balance!
   {:store store
    :index index
    :address address
    :request-spot-clearinghouse-state! api/request-spot-clearinghouse-state!
    :now-ms-fn platform/now-ms
    :log-fn telemetry/log!}))

(defn fetch-hyperevm-core-account-status-effect
  [_ store owner]
  (hyperevm-effects/fetch-core-account-status!
   {:store store
    :owner owner
    :request-user-role! api/request-user-role!
    :log-fn telemetry/log!}))

(def fetch-hyperevm-in-flight-receipt-effect
  (funding-runtime/lazy-effect-handler :fetch-hyperevm-in-flight-receipt))

(def wallet-watch-asset-effect
  (funding-runtime/lazy-effect-handler :wallet-watch-asset))
