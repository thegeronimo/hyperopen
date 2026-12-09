(ns hyperopen.api.projections.vaults-index-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.projections.vaults :as vaults]
            [hyperopen.vaults.application.route-loading :as route-loading]
            [hyperopen.vaults.effects :as vault-effects]
            [hyperopen.vaults.infrastructure.list-cache :as list-cache]))

(def ^:private hex-char-gen
  (gen/elements (vec "0123456789abcdefABCDEF")))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector hex-char-gen 40)))

(def ^:private index-row-gen
  (gen/fmap (fn [[address tvl]]
              {:vault-address address
               :tvl tvl})
            (gen/tuple address-gen (gen/choose 0 1000000))))

(def ^:private index-rows-gen
  (gen/vector index-row-gen 0 4))

(def ^:private index-event-gen
  (gen/one-of
   [(gen/fmap (fn [rows] [:hydrate {:rows rows :saved-at-ms 1690000000000 :etag "cached"}])
              index-rows-gen)
    (gen/fmap (fn [rows] [:success {:status :ok :rows rows :etag "live"}])
              index-rows-gen)
    (gen/return [:success {:status :not-modified :etag "live"}])
    (gen/fmap (fn [message] [:error (js/Error. (str "boom-" message))])
              gen/string-alphanumeric)
    (gen/return [:begin])]))

(defn- apply-index-event
  [state [kind arg]]
  (case kind
    :hydrate (vaults/apply-vault-index-cache-hydration state arg)
    :success (vaults/apply-vault-index-success state arg)
    :error (vaults/apply-vault-index-error state arg)
    :begin (vaults/begin-vault-index-load state)))

(defn- index-model-step
  [{:keys [live] :as model} [kind arg]]
  (case kind
    :begin (assoc model :live nil :error nil)
    :success (if (= :ok (:status arg))
               (assoc model :live :ok :rows (vec (:rows arg)) :error nil)
               (assoc model :live :not-modified :error nil))
    :error (assoc model :live :error :error :present)
    :hydrate (if (= :ok live)
               model
               (cond-> (assoc model :rows (vec (:rows arg)))
                 (not= :error live) (assoc :error nil)))))

(deftest vault-index-cache-hydration-never-clobbers-live-rows-or-errors-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [events (gen/vector index-event-gen 1 8)]
                  (let [state (reduce apply-index-event {} events)
                        model (reduce index-model-step {:live nil :rows nil :error nil} events)]
                    (and (= (:rows model) (get-in state [:vaults :index-rows]))
                         (= (:error model)
                            (when (some? (get-in state [:vaults :errors :index])) :present))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-index-effect-hydration-guard-skips-after-live-ok-and-hydrates-once-property-test
  (let [hydrate! #'hyperopen.vaults.effects/hydrate-vault-index-cache-record!
        result (tc/quick-check
                200
                (prop/for-all [live-status (gen/elements [:pending :ok :not-modified :error])
                               records (gen/vector (gen/fmap (fn [rows] {:rows rows}) index-rows-gen) 1 3)]
                  (let [calls (atom [])
                        store (atom {:vaults {:index-rows [:live]}})
                        live (atom live-status)
                        hydrated? (atom false)]
                    (doseq [record records]
                      (hydrate! {:store store
                                 :apply-vault-index-cache-hydration (fn [state record*]
                                                                      (swap! calls conj record*)
                                                                      (assoc-in state [:vaults :index-rows] (:rows record*)))}
                                live hydrated? record))
                    (if (= :ok live-status)
                      (and (empty? @calls)
                           (= [:live] (get-in @store [:vaults :index-rows])))
                      (= [(first records)] @calls)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))


(defn- never-settling-promise
  []
  (js/Promise. (fn [_ _])))

(defn- counting-pending-stub
  [counter]
  (fn [& _]
    (swap! counter inc)
    (never-settling-promise)))

(defn- with-cleared-flight
  [flight-var run!]
  (let [flight @flight-var]
    (reset! flight nil)
    (try
      (run!)
      (finally
        (reset! flight nil)))))

(defn- call-repeatedly-and-observe
  [store call-count fetch!]
  (fetch!)
  (let [after-first @store
        later-notifications (atom 0)]
    (add-watch store ::later-calls (fn [_ _ _ _] (swap! later-notifications inc)))
    (dotimes [_ (dec call-count)]
      (fetch!))
    (remove-watch store ::later-calls)
    {:after-first after-first
     :later-notifications @later-notifications}))

(def ^:private index-fetch-case-gen
  (gen/hash-map :loading? gen/boolean
                :live-status (gen/elements [nil :ok :not-modified :error])
                :index-error (gen/one-of [(gen/return nil) gen/string-alphanumeric])
                :rows index-rows-gen
                :preview? gen/boolean
                :call-count (gen/choose 2 5)))

(defn- index-fetch-initial-state
  [{:keys [loading? live-status index-error rows preview?]}]
  {:vaults (cond-> {:loading {:index? loading?}
                    :errors {:index index-error}
                    :index-cache {:live-response-status live-status
                                  :etag "cached-etag"}
                    :index-rows rows}
             preview? (assoc :startup-preview {:protocol-rows [{:vault-address "0xpreview"}]}))})

(deftest vault-index-fetch-joins-the-in-flight-request-without-restarting-the-load-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [loading? rows preview? call-count] :as fetch-case} index-fetch-case-gen]
                  (with-cleared-flight
                    #'hyperopen.vaults.effects/vault-index-with-cache-flight
                    (fn []
                      (let [initial (index-fetch-initial-state fetch-case)
                            store (atom initial)
                            requests (atom 0)
                            metadata-loads (atom 0)
                            record-loads (atom 0)
                            {:keys [after-first later-notifications]}
                            (call-repeatedly-and-observe
                             store
                             call-count
                             #(vault-effects/api-fetch-vault-index-with-cache!
                               {:store store
                                :request-vault-index-response! (counting-pending-stub requests)
                                :load-vault-index-cache-metadata! (counting-pending-stub metadata-loads)
                                :load-vault-index-cache-record! (counting-pending-stub record-loads)
                                :persist-vault-index-cache-record! (fn [& _] (js/Promise.resolve true))
                                :begin-vault-index-load vaults/begin-vault-index-load
                                :apply-vault-index-cache-hydration vaults/apply-vault-index-cache-hydration
                                :apply-vault-index-success vaults/apply-vault-index-success
                                :apply-vault-index-error vaults/apply-vault-index-error
                                :opts {:skip-route-gate? true}}))]
                        (and (= (if loading? initial (vaults/begin-vault-index-load initial))
                                after-first)
                             (zero? later-notifications)
                             (= after-first @store)
                             (if (seq rows)
                               (and (= 1 @requests) (zero? @metadata-loads))
                               (and (zero? @requests) (= 1 @metadata-loads)))
                             (= (if (or (seq rows) preview?) 0 1) @record-loads)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private summaries-fetch-case-gen
  (gen/hash-map :loading? gen/boolean
                :summaries-error (gen/one-of [(gen/return nil) gen/string-alphanumeric])
                :call-count (gen/choose 2 5)))

(deftest vault-summaries-fetch-joins-the-in-flight-request-without-restarting-the-load-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [loading? summaries-error call-count]} summaries-fetch-case-gen]
                  (with-cleared-flight
                    #'hyperopen.vaults.effects/vault-summaries-flight
                    (fn []
                      (let [initial {:vaults {:loading {:summaries? loading?}
                                              :errors {:summaries summaries-error}}}
                            store (atom initial)
                            requests (atom 0)
                            {:keys [after-first later-notifications]}
                            (call-repeatedly-and-observe
                             store
                             call-count
                             #(vault-effects/api-fetch-vault-summaries!
                               {:store store
                                :request-vault-summaries! (counting-pending-stub requests)
                                :begin-vault-summaries-load vaults/begin-vault-summaries-load
                                :apply-vault-summaries-success vaults/apply-vault-summaries-success
                                :apply-vault-summaries-error vaults/apply-vault-summaries-error
                                :opts {:skip-route-gate? true}}))]
                        (and (= (if loading? initial (vaults/begin-vault-summaries-load initial))
                                after-first)
                             (zero? later-notifications)
                             (= after-first @store)
                             (= 1 @requests)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private optional-validator-gen
  (gen/one-of [(gen/return nil)
               (gen/return "  ")
               (gen/fmap #(str "W/\"" % "\"") gen/string-alphanumeric)]))

(deftest vault-index-cache-metadata-carries-the-record-validators-into-the-request-property-test
  (let [validators #'hyperopen.vaults.effects/with-vault-index-validators
        result (tc/quick-check
                150
                (prop/for-all [rows index-rows-gen
                               etag optional-validator-gen
                               last-modified optional-validator-gen]
                  (let [record (list-cache/build-vault-index-cache-record rows {:etag etag
                                                                                :last-modified last-modified})
                        metadata (list-cache/normalize-vault-index-cache-metadata
                                  (list-cache/build-vault-index-cache-metadata record))
                        headers (get-in (validators metadata {}) [:fetch-opts :headers])]
                    (and (= (select-keys record [:saved-at-ms :etag :last-modified])
                            (select-keys metadata [:saved-at-ms :etag :last-modified]))
                         (not= (:id record) (:id metadata))
                         (= (:etag record) (get headers "If-None-Match"))
                         (= (:last-modified record) (get headers "If-Modified-Since"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private metadata-loading-case-gen
  (gen/hash-map :vault address-gen
                :index-loading? gen/boolean
                :summaries-loading? gen/boolean))

(deftest vault-detail-route-skips-list-fetches-already-in-flight-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [vault index-loading? summaries-loading?]} metadata-loading-case-gen]
                  (let [state {:router {:path (str "/vaults/" vault)}
                               :vaults {:loading {:index? index-loading?
                                                  :summaries? summaries-loading?}}}
                        effect-ids (set (map first (route-loading/load-vault-route
                                                    state
                                                    {:kind :detail
                                                     :vault-address vault
                                                     :path (str "/vaults/" vault)})))]
                    (and (= (not index-loading?)
                            (contains? effect-ids :effects/api-fetch-vault-index-with-cache))
                         (= (not summaries-loading?)
                            (contains? effect-ids :effects/api-fetch-vault-summaries))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))


(deftest vault-index-cache-persists-only-non-empty-row-sets-property-test
  (let [persist-after-success! #'hyperopen.vaults.effects/persist-vault-index-cache-after-success!
        result (tc/quick-check
                200
                (prop/for-all [status (gen/elements [:ok :not-modified])
                               response-rows index-rows-gen
                               store-rows index-rows-gen]
                  (let [persisted (atom [])
                        store (atom {:vaults {:index-rows store-rows}})
                        expected-rows (if (= :ok status) response-rows store-rows)]
                    (persist-after-success! {:store store
                                             :persist-vault-index-cache-record! (fn [rows _]
                                                                                  (swap! persisted conj rows)
                                                                                  (js/Promise.resolve true))}
                                            {:status status :rows response-rows})
                    (= (if (seq expected-rows) [expected-rows] [])
                       @persisted))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
