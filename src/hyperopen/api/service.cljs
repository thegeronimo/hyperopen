(ns hyperopen.api.service
  (:require [hyperopen.api.info-client :as info-client]
            [hyperopen.api.market-metadata.perp-dexs :as perp-dexs]
            [hyperopen.api.runtime :as api-runtime]
            [hyperopen.platform :as platform]
            [hyperopen.telemetry :as telemetry]))

(def default-config
  {:info-client-config info-client/default-config
   :now-ms-fn platform/now-ms
   :log-fn telemetry/log!})

(defn make-service
  [{:keys [info-client-instance info-client-config now-ms-fn log-fn]
    :or {info-client-config (:info-client-config default-config)
         now-ms-fn (:now-ms-fn default-config)
         log-fn (:log-fn default-config)}}]
  (let [client (or info-client-instance
                   (info-client/make-info-client
                    {:config info-client-config
                     :log-fn log-fn}))]
    {:runtime (api-runtime/make-runtime {:info-client client})
     :now-ms-fn now-ms-fn
     :log-fn log-fn}))

(defn runtime
  [service]
  (:runtime service))

(defn now-ms
  [service]
  ((:now-ms-fn service)))

(defn log-fn
  [service]
  (:log-fn service))

(defn- request-info-fn
  [service]
  (:request-info! (api-runtime/info-client (runtime service))))

(defn request-info!
  ([service body]
   (request-info! service body {}))
  ([service body opts]
   ((request-info-fn service) body opts))
  ([service body opts attempt]
   ((request-info-fn service) body opts attempt)))

(defn get-request-stats
  [service]
  ((:get-request-stats (api-runtime/info-client (runtime service)))))

(defn set-on-rate-limit!
  "Installs a store-agnostic listener invoked on each /info rate-limit (HTTP 429)."
  [service listener]
  (when-let [setter (:set-on-rate-limit! (api-runtime/info-client (runtime service)))]
    (setter listener))
  nil)

(defn reset-service!
  [service]
  ((:reset! (api-runtime/info-client (runtime service))))
  (api-runtime/reset-runtime! (runtime service))
  nil)

(defn ensure-perp-dexs-data!
  [service store request-perp-dexs! opts]
  (let [runtime* (runtime service)
        existing (get-in @store [:perp-dexs])]
    (if (seq existing)
      (js/Promise.resolve {:dex-names (vec existing)
                           :fee-config-by-name (or (get-in @store [:perp-dex-fee-config-by-name])
                                                   {})})
      (if-let [inflight (api-runtime/ensure-perp-dexs-flight runtime*)]
        inflight
        (let [tracked-ref (atom nil)
              tracked (-> (request-perp-dexs!
                           (merge {:dedupe-key :perp-dexs}
                                  opts))
                          (.then perp-dexs/normalize-perp-dex-payload)
                          (.finally
                           (fn []
                             (api-runtime/clear-ensure-perp-dexs-flight-if-tracked!
                              runtime*
                              @tracked-ref))))]
          (reset! tracked-ref tracked)
          (api-runtime/set-ensure-perp-dexs-flight! runtime* tracked)
          tracked)))))

(defn coalesce-asset-selector-catalog!
  "Share one in-flight full asset selector catalog request: while a request
   started under `flight-key` (phase and active asset) is pending, callers get
   its promise instead of issuing `(request!)` again, so a catalog asked for
   twice during startup is fetched, built and stored once."
  [service flight-key request!]
  (let [runtime* (runtime service)]
    (or (api-runtime/asset-selector-catalog-flight runtime* flight-key)
        (let [result (request!)]
          (if-not (instance? js/Promise result)
            result
            (let [tracked-ref (atom nil)
                  tracked (.finally result
                                    (fn []
                                      (api-runtime/clear-asset-selector-catalog-flight-if-tracked!
                                       runtime*
                                       @tracked-ref)))]
              (reset! tracked-ref tracked)
              (api-runtime/set-asset-selector-catalog-flight! runtime* flight-key tracked)
              tracked))))))

(defn request-asset-selector-catalog!
  "Run `(request!)` for an asset selector catalog load of `opts`' phase; full
   loads for the store's active asset share one in-flight request
   (`coalesce-asset-selector-catalog!`)."
  [service store opts request!]
  (if (= :bootstrap (:phase opts))
    (request!)
    (coalesce-asset-selector-catalog! service
                                      [:full (:active-asset @store)]
                                      request!)))

(defn ensure-spot-meta-data!
  [_service store request-spot-meta! opts]
  (if-let [meta (get-in @store [:spot :meta])]
    (js/Promise.resolve meta)
    (request-spot-meta! (merge {:dedupe-key :spot-meta}
                               opts))))

(defn ensure-outcome-meta-data!
  [_service store request-outcome-meta! opts]
  (if-let [meta (get-in @store [:outcome :meta])]
    (js/Promise.resolve meta)
    (request-outcome-meta! (merge {:dedupe-key :outcome-meta}
                                  opts))))

(defn ensure-public-webdata2!
  [service request-public-webdata2! opts]
  (let [runtime* (runtime service)
        force? (boolean (:force? opts))
        opts* (dissoc opts :force?)]
    (if (and (not force?) (some? (api-runtime/public-webdata2-cache runtime*)))
      (js/Promise.resolve (api-runtime/public-webdata2-cache runtime*))
      (-> (request-public-webdata2! (merge {:dedupe-key :public-webdata2}
                                           opts*))
          (.then (fn [snapshot]
                   (api-runtime/set-public-webdata2-cache! runtime* snapshot)
                   snapshot))))))
