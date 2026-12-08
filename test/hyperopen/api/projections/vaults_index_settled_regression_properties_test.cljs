(ns hyperopen.api.projections.vaults-index-settled-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.projections.vaults :as vaults]
            [hyperopen.platform :as platform]
            [hyperopen.platform.indexed-db :as indexed-db]
            [hyperopen.vaults.effects :as vault-effects]
            [hyperopen.vaults.infrastructure.list-cache :as list-cache]))

(defn- settle!
  [promise state value]
  (when (= :pending (unchecked-get promise "state"))
    (unchecked-set promise "state" state)
    (unchecked-set promise "value" value)
    (let [reactions (unchecked-get promise "reactions")]
      (unchecked-set promise "reactions" #js [])
      (.forEach reactions (fn [react] (react))))))

(defn- resolve-with!
  [promise value]
  (if (and (some? value) (fn? (unchecked-get value "then")))
    (.then ^js value
           (fn [fulfilled] (settle! promise :fulfilled fulfilled))
           (fn [rejected] (settle! promise :rejected rejected)))
    (settle! promise :fulfilled value)))

(defn- synchronous-promise-constructor
  "A Promise stand-in whose reactions run the moment it settles, so a whole
  promise chain can be driven inside one synchronous property trial."
  []
  (let [constructor (fn [executor]
                      (this-as this
                        (unchecked-set this "state" :pending)
                        (unchecked-set this "reactions" #js [])
                        (try
                          (executor (fn [value] (resolve-with! this value))
                                    (fn [error] (settle! this :rejected error)))
                          (catch :default error
                            (settle! this :rejected error)))
                        nil))
        prototype (unchecked-get constructor "prototype")]
    (unchecked-set prototype "then"
          (fn [on-fulfilled on-rejected]
            (this-as this
              (new constructor
                   (fn [resolve reject]
                     (let [react (fn []
                                   (let [fulfilled? (= :fulfilled (unchecked-get this "state"))
                                         handler (if fulfilled? on-fulfilled on-rejected)
                                         value (unchecked-get this "value")]
                                     (cond
                                       (fn? handler) (try
                                                       (resolve (handler value))
                                                       (catch :default error
                                                         (reject error)))
                                       fulfilled? (resolve value)
                                       :else (reject value))))]
                       (if (= :pending (unchecked-get this "state"))
                         (.push (unchecked-get this "reactions") react)
                         (react))))))))
    (unchecked-set prototype "catch"
          (fn [on-rejected]
            (this-as this
              (.then ^js this nil on-rejected))))
    (unchecked-set prototype "finally"
          (fn [on-settled]
            (this-as this
              (.then ^js this
                     (fn [value] (on-settled) value)
                     (fn [error] (on-settled) (.reject ^js constructor error))))))
    (unchecked-set constructor "resolve"
          (fn [value]
            (if (instance? constructor value)
              value
              (new constructor (fn [resolve _] (resolve value))))))
    (unchecked-set constructor "reject"
          (fn [error]
            (new constructor (fn [_ reject] (reject error)))))
    constructor))

(defn- with-synchronous-promises
  [run!]
  (let [native-promise (.-Promise js/globalThis)]
    (set! (.-Promise js/globalThis) (synchronous-promise-constructor))
    (try
      (run!)
      (finally
        (set! (.-Promise js/globalThis) native-promise)))))

(defn- deferred
  []
  (let [resolver (atom nil)
        promise (js/Promise. (fn [resolve _] (reset! resolver resolve)))]
    {:promise promise
     :resolve! @resolver}))

(def ^:private hex-char-gen
  (gen/elements (vec "0123456789abcdef")))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector hex-char-gen 40)))

(def ^:private index-row-gen
  (gen/fmap (fn [[address tvl]]
              {:vault-address address
               :tvl tvl})
            (gen/tuple address-gen (gen/choose 0 1000000))))

(def ^:private optional-validator-gen
  (gen/one-of [(gen/return nil)
               (gen/return "  ")
               (gen/fmap #(str " W/\"" % "\" ") gen/string-alphanumeric)]))

(defn- trimmed-or-nil
  [text]
  (let [trimmed (some-> text str/trim)]
    (when (seq trimmed)
      trimmed)))

(def ^:private put-outcome-gen
  (gen/elements [true false :reject]))

(def ^:private persist-case-gen
  (gen/hash-map :rows (gen/vector index-row-gen 1 4)
                :etag optional-validator-gen
                :last-modified optional-validator-gen
                :record-outcome put-outcome-gen
                :metadata-outcome put-outcome-gen
                :clock-start (gen/choose 1 2000000000000)))

(defn- run-persist-case
  [{:keys [rows etag last-modified record-outcome metadata-outcome clock-start]}]
  (let [puts (atom [])
        clock (atom (dec clock-start))
        resolved (atom ::unsettled)]
    (with-synchronous-promises
      (fn []
        (with-redefs [platform/now-ms (fn [] (swap! clock inc))
                      indexed-db/put-json! (fn put-stub
                                             ([store-name key value]
                                              (put-stub store-name key value {}))
                                             ([store-name key value _opts]
                                             (let [outcome (if (empty? @puts)
                                                             record-outcome
                                                             metadata-outcome)]
                                               (swap! puts conj {:store store-name
                                                                 :key key
                                                                 :value value})
                                               (if (= :reject outcome)
                                                 (js/Promise.reject (js/Error. "put failed"))
                                                 (js/Promise.resolve outcome)))))]
          (.then (list-cache/persist-vault-index-cache-record! rows
                                                               {:etag etag
                                                                :last-modified last-modified})
                 (fn [persisted?] (reset! resolved persisted?))))))
    {:puts @puts
     :resolved @resolved}))

(deftest vault-index-cache-persist-writes-the-metadata-record-after-a-successful-record-write-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [rows etag last-modified record-outcome metadata-outcome clock-start]
                                :as persist-case} persist-case-gen]
                  (let [{:keys [puts resolved]} (run-persist-case persist-case)
                        [record-put metadata-put] puts
                        validators {:saved-at-ms clock-start
                                    :etag (trimmed-or-nil etag)
                                    :last-modified (trimmed-or-nil last-modified)}]
                    (and (= (if (true? record-outcome) 2 1) (count puts))
                         (= indexed-db/vault-index-store (:store record-put))
                         (= "vault-index-cache" (:key record-put))
                         (= (mapv :vault-address rows)
                            (mapv :vault-address (get-in record-put [:value :rows])))
                         (= validators
                            (select-keys (:value record-put) [:saved-at-ms :etag :last-modified]))
                         (or (not (true? record-outcome))
                             (and (= indexed-db/vault-index-store (:store metadata-put))
                                  (= "vault-index-cache:metadata" (:key metadata-put))
                                  (= (assoc validators :id "vault-index-cache:metadata")
                                     (select-keys (:value metadata-put)
                                                  [:id :saved-at-ms :etag :last-modified]))
                                  (not (contains? (:value metadata-put) :rows))))
                         (= (and (true? record-outcome) (true? metadata-outcome))
                            resolved)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private cache-record-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap (fn [rows]
                           {:rows rows
                            :saved-at-ms 1690000000000
                            :etag "cached"})
                         (gen/vector index-row-gen 0 3))]))

(def ^:private settled-fetch-case-gen
  (gen/hash-map :preview? gen/boolean
                :status (gen/elements [:ok :not-modified])
                :response-rows (gen/vector index-row-gen 0 3)
                :cache-record cache-record-gen
                :cache-settles-first? gen/boolean
                :during-delay (gen/one-of
                               [(gen/return [:nothing])
                                (gen/fmap (fn [path] [:route-left path])
                                          (gen/one-of [(gen/return "/trade")
                                                       (gen/return "/portfolio")
                                                       (gen/fmap #(str "/vaults/" %) address-gen)]))
                                (gen/fmap (fn [rows] [:live-rows-arrived rows])
                                          (gen/vector index-row-gen 1 3))])))

(defn- apply-delay-change!
  [store [kind arg]]
  (case kind
    :nothing nil
    :route-left (swap! store assoc-in [:router :path] arg)
    :live-rows-arrived (swap! store assoc-in [:vaults :index-rows] arg)))

(defn- run-settled-fetch
  [{:keys [preview? status response-rows cache-record cache-settles-first? during-delay]}]
  (let [flight @#'hyperopen.vaults.effects/vault-index-with-cache-flight
        store (atom {:router {:path "/vaults"}
                     :vaults (cond-> {:index-rows []}
                               preview? (assoc :startup-preview
                                               {:protocol-rows [{:vault-address "0xpreview"}]}))})
        events (atom [])
        requests (atom [])
        cache-loads (atom [])
        timers (atom [])
        loads-before-delay-fired (atom nil)
        persisted (atom [])]
    (reset! flight nil)
    (try
      (with-synchronous-promises
        (fn []
          (with-redefs [platform/set-timeout! (fn [callback ms]
                                                (swap! timers conj {:callback callback :ms ms})
                                                nil)]
            (let [settle-cache! (fn []
                                  (doseq [{:keys [resolve!]} @cache-loads]
                                    (resolve! cache-record)))
                  settle-request! (fn []
                                    (doseq [{:keys [resolve!]} @requests]
                                      (resolve! {:status status
                                                 :rows response-rows
                                                 :etag "live"})))]
              (vault-effects/api-fetch-vault-index-with-cache!
               {:store store
                :request-vault-index-response! (fn [_opts]
                                                 (let [pending (deferred)]
                                                   (swap! requests conj pending)
                                                   (:promise pending)))
                :load-vault-index-cache-metadata! (fn [] (js/Promise.resolve nil))
                :load-vault-index-cache-record! (fn []
                                                  (let [pending (deferred)]
                                                    (swap! cache-loads conj pending)
                                                    (:promise pending)))
                :persist-vault-index-cache-record! (fn [rows _metadata]
                                                     (swap! persisted conj rows)
                                                     (js/Promise.resolve true))
                :begin-vault-index-load vaults/begin-vault-index-load
                :apply-vault-index-cache-hydration (fn [state record]
                                                     (swap! events conj :hydrate)
                                                     (vaults/apply-vault-index-cache-hydration state record))
                :apply-vault-index-success (fn [state response]
                                             (swap! events conj :success)
                                             (vaults/apply-vault-index-success state response))
                :apply-vault-index-error (fn [state error]
                                           (swap! events conj :error)
                                           (vaults/apply-vault-index-error state error))
                :opts {:skip-route-gate? true}})
              (when cache-settles-first?
                (settle-cache!))
              (settle-request!)
              (reset! loads-before-delay-fired (count @cache-loads))
              (when (seq @timers)
                (apply-delay-change! store during-delay)
                (doseq [{:keys [callback]} @timers]
                  (callback)))
              (settle-cache!)))))
      {:events @events
       :requests (count @requests)
       :cache-loads (count @cache-loads)
       :loads-before-delay-fired @loads-before-delay-fired
       :delays (mapv :ms @timers)
       :persisted @persisted
       :flight-cleared? (nil? @flight)
       :state @store}
      (finally
        (reset! flight nil)))))

(defn- expected-settled-fetch
  [{:keys [preview? status response-rows cache-record cache-settles-first? during-delay]}]
  (let [delayed? (and preview? (= :not-modified status))
        [change changed-rows] during-delay
        delayed-load? (and delayed? (= :nothing change))
        hydrated? (and (some? cache-record)
                       (cond
                         delayed? delayed-load?
                         preview? false
                         :else (or cache-settles-first? (= :not-modified status))))
        final-rows (cond
                     (= :ok status) response-rows
                     hydrated? (:rows cache-record)
                     (and delayed? (= :live-rows-arrived change)) changed-rows
                     :else [])]
    {:events (if hydrated? [:hydrate :success] [:success])
     :requests 1
     :cache-loads (cond
                    delayed? (if delayed-load? 1 0)
                    preview? 0
                    :else 1)
     :loads-before-delay-fired (if preview? 0 1)
     :delays (if delayed? [250] [])
     :persisted (if (seq final-rows) [final-rows] [])
     :flight-cleared? true
     :index-rows final-rows
     :live-response-status status
     :index-loading? false}))

(deftest vault-index-settled-fetch-loads-the-cache-only-when-and-after-it-is-needed-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [fetch-case settled-fetch-case-gen]
                  (let [{:keys [state] :as observed} (run-settled-fetch fetch-case)]
                    (= (expected-settled-fetch fetch-case)
                       (-> observed
                           (dissoc :state)
                           (assoc :index-rows (get-in state [:vaults :index-rows])
                                  :live-response-status (get-in state [:vaults :index-cache :live-response-status])
                                  :index-loading? (get-in state [:vaults :loading :index?])))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
