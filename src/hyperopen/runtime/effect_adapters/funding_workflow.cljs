(ns hyperopen.runtime.effect-adapters.funding-workflow
  "IO boundary for the funding workflow effects (HyperUnit reads, the
  send, transfer, withdraw and deposit submits, HyperEVM receipt follow-ups
  and add-to-wallet). Lives in the lazy :funding_modal module; :main
  reaches it through `hyperopen.funding-modules.runtime`."
  (:require [nexus.registry :as nxr]
            [hyperopen.api.default :as api]
            [hyperopen.funding.effects :as funding-workflow-effects]
            [hyperopen.platform :as platform]
            [hyperopen.runtime.effect-adapters.common :as common]
            [hyperopen.runtime.effect-adapters.order :as order-adapters]))

(defn api-fetch-hyperunit-fee-estimate-effect
  [_ store]
  (funding-workflow-effects/api-fetch-hyperunit-fee-estimate!
   {:store store
    :request-hyperunit-estimate-fees! api/request-hyperunit-estimate-fees!
    :now-ms-fn platform/now-ms
    :runtime-error-message common/runtime-error-message}))

(defn api-fetch-hyperunit-withdrawal-queue-effect
  [_ store]
  (funding-workflow-effects/api-fetch-hyperunit-withdrawal-queue!
   {:store store
    :request-hyperunit-withdrawal-queue! api/request-hyperunit-withdrawal-queue!
    :now-ms-fn platform/now-ms
    :runtime-error-message common/runtime-error-message}))

(defn api-submit-funding-transfer-effect
  ([_ store request]
   (api-submit-funding-transfer-effect nil store request {}))
  ([_ store request {:keys [show-toast!]
                     :or {show-toast! (fn [_store _kind _message] nil)}}]
   (funding-workflow-effects/api-submit-funding-transfer!
    {:store store
     :request request
     :dispatch! nxr/dispatch
     :set-timeout-fn platform/set-timeout!
     :now-ms-fn platform/now-ms
     :exchange-response-error common/exchange-response-error
     :runtime-error-message common/runtime-error-message
     :show-toast! show-toast!})))

(defn api-submit-funding-send-effect
  ([_ store request]
   (api-submit-funding-send-effect nil store request {}))
  ([_ store request {:keys [show-toast!]
                     :or {show-toast! (fn [_store _kind _message] nil)}}]
   (funding-workflow-effects/api-submit-funding-send!
    {:store store
     :request request
     :dispatch! nxr/dispatch
     :exchange-response-error common/exchange-response-error
     :runtime-error-message common/runtime-error-message
     :show-toast! show-toast!})))

(defn api-submit-funding-withdraw-effect
  ([_ store request]
   (api-submit-funding-withdraw-effect nil store request {}))
  ([_ store request {:keys [show-toast!]
                     :or {show-toast! (fn [_store _kind _message] nil)}}]
   (funding-workflow-effects/api-submit-funding-withdraw!
    {:store store
     :request request
     :dispatch! nxr/dispatch
     :request-hyperunit-operations! api/request-hyperunit-operations!
     :request-hyperunit-withdrawal-queue! api/request-hyperunit-withdrawal-queue!
     :set-timeout-fn platform/set-timeout!
     :now-ms-fn platform/now-ms
     :exchange-response-error common/exchange-response-error
     :runtime-error-message common/runtime-error-message
     :show-toast! show-toast!})))

(defn api-submit-funding-deposit-effect
  ([_ store request]
   (api-submit-funding-deposit-effect nil store request {}))
  ([_ store request {:keys [show-toast!]
                     :or {show-toast! (fn [_store _kind _message] nil)}}]
   (funding-workflow-effects/api-submit-funding-deposit!
    {:store store
     :request request
     :dispatch! nxr/dispatch
     :request-hyperunit-operations! api/request-hyperunit-operations!
     :set-timeout-fn platform/set-timeout!
     :now-ms-fn platform/now-ms
     :runtime-error-message common/runtime-error-message
     :show-toast! show-toast!})))

(defn fetch-hyperevm-in-flight-receipt-effect
  [_ store owner tx-hash]
  (funding-workflow-effects/resolve-hyperevm-in-flight-receipt!
   {:store store
    :owner owner
    :tx-hash tx-hash
    :dispatch! nxr/dispatch
    :set-timeout-fn platform/set-timeout!
    :now-ms-fn platform/now-ms
    :show-toast! order-adapters/show-order-feedback-toast!}))

(defn wallet-watch-asset-effect
  [_ store request]
  (funding-workflow-effects/wallet-watch-asset!
   {:store store
    :request request
    :show-toast! order-adapters/show-order-feedback-toast!}))
