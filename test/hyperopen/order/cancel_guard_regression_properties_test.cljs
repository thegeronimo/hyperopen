(ns hyperopen.order.cancel-guard-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.default :as api]
            [hyperopen.api.info-client.flow :as flow]
            [hyperopen.api.projections.orders :as order-projections]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.order.cancel-guard :as cancel-guard]
            [hyperopen.order.effects :as order-effects]
            [hyperopen.startup.runtime.account-state :as account-state]
            [hyperopen.websocket.user-runtime.handlers :as handlers]))

(def ^:private wallet-address
  "0x1111111111111111111111111111111111111111")

(def ^:private other-address
  "0x2222222222222222222222222222222222222222")

(def ^:private coin-gen
  (gen/elements ["BTC" "ETH" "SOL" "HYPE" "xyz:GOLD"]))

(def ^:private oid-gen
  (gen/choose 1 60))

(defn- oid-representation-gen
  [oid]
  (gen/elements [oid (str oid)]))

(def ^:private asset-id-gen
  (gen/elements [nil 0 1 2]))

(def ^:private row-dex-gen
  (gen/elements [nil "xyz" "flx"]))

(def ^:private open-order-row-gen
  (gen/let [coin coin-gen
            oid oid-gen
            oid-value (oid-representation-gen oid)
            asset-id asset-id-gen
            dex row-dex-gen
            wrapped? gen/boolean]
    (let [order (cond-> {:coin coin :oid oid-value}
                  (some? asset-id) (assoc :asset-id asset-id)
                  (some? dex) (assoc :dex dex))]
      (if wrapped?
        {:order order}
        order))))

(def ^:private payload-shape-gen
  (gen/elements [:vector :orders :openOrders :data]))

(defn- wrap-rows
  [shape rows]
  (case shape
    :vector (vec rows)
    :orders {:orders (vec rows)}
    :openOrders {:openOrders (vec rows)}
    :data {:data (vec rows)}))

(defn- row-oid
  [row]
  (trading-api/resolve-cancel-order-oid row))

(defn- guard-value-gen
  [oid]
  (gen/one-of [(gen/return oid)
               (gen/return (str oid))
               (gen/let [asset (gen/elements [nil 0 1 2])
                         dex (gen/elements [nil "xyz" "flx"])]
                 (cond-> {:o oid}
                   (some? asset) (assoc :a asset)
                   (some? dex) (assoc :dex dex)))]))

(def ^:private guard-values-gen
  (gen/let [oids (gen/vector oid-gen 0 6)
            values (apply gen/tuple (map guard-value-gen oids))]
    (vec values)))

(def ^:private guard-placement-gen
  (gen/elements [:recorded :summary-only]))

(defn- guarded-state
  [base placement guard-values]
  (case placement
    :recorded (cancel-guard/record-canceled-oids base guard-values)
    :summary-only (assoc-in base [:orders :recently-canceled-oids] (set guard-values))))

(defn- guard-model
  [value]
  (if (map? value)
    {:oid (row-oid {:oid (:o value)}) :asset-id (:a value) :dex (:dex value)}
    {:oid (row-oid {:oid value})}))

(defn- row-model
  [row]
  (let [order (or (:order row) row)]
    {:oid (row-oid row) :asset-id (:asset-id order) :dex (:dex order)}))

(defn- identity-compatible?
  [a b]
  (or (nil? a) (nil? b) (= a b)))

(defn- row-guarded-by?
  [guard row]
  (and (= (:oid guard) (:oid row))
       (identity-compatible? (:asset-id guard) (:asset-id row))
       (identity-compatible? (:dex guard) (:dex row))))

(defn- surviving-rows
  [rows guard-values]
  (let [guards (map guard-model guard-values)]
    (vec (remove (fn [row]
                   (let [row* (row-model row)]
                     (some #(row-guarded-by? % row*) guards)))
                 rows))))

(def ^:private dex-gen
  (gen/elements [nil "" "xyz" "flx"]))

(defn- snapshot-for-dex
  [state dex]
  (if (seq dex)
    (get-in state [:orders :open-orders-snapshot-by-dex dex])
    (get-in state [:orders :open-orders-snapshot])))

(deftest rest-open-orders-snapshot-never-resurrects-recently-canceled-rows-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows (gen/vector open-order-row-gen 0 10)
                               guard-values guard-values-gen
                               placement guard-placement-gen
                               shape payload-shape-gen
                               dex dex-gen]
                  (let [state (guarded-state {:orders {:open-orders-snapshot []
                                                       :open-orders-snapshot-by-dex {}}}
                                             placement
                                             guard-values)
                        payload (wrap-rows shape rows)
                        next-state (order-projections/apply-open-orders-success state dex payload)
                        expected (wrap-rows shape (surviving-rows rows guard-values))]
                    (and (= expected (snapshot-for-dex next-state dex))
                         (true? (get-in next-state [:orders :open-orders-hydrated?]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest open-order-payload-prune-is-idempotent-and-only-removes-rows-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows (gen/vector open-order-row-gen 0 10)
                               guard-values guard-values-gen
                               shape payload-shape-gen]
                  (let [entries (cancel-guard/state-guard-entries
                                 (cancel-guard/record-canceled-oids {} guard-values))
                        payload (wrap-rows shape rows)
                        once (cancel-guard/prune-open-order-payload payload entries)
                        twice (cancel-guard/prune-open-order-payload once entries)]
                    (and (= once twice)
                         (if (empty? entries)
                           (identical? payload once)
                           (= once (wrap-rows shape (surviving-rows rows guard-values))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest websocket-open-orders-never-resurrect-recently-canceled-rows-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows (gen/vector open-order-row-gen 0 10)
                               guard-values guard-values-gen
                               placement guard-placement-gen
                               shape (gen/elements [:vector :openOrders :orders])]
                  (let [store (atom (guarded-state {:wallet {:address wallet-address}
                                                    :orders {:open-orders []
                                                             :open-orders-hydrated? false}}
                                                   placement
                                                   guard-values))
                        payload (cond-> (wrap-rows shape rows)
                                  (not= :vector shape) (assoc :user wallet-address))
                        expected (cond-> (wrap-rows shape (surviving-rows rows guard-values))
                                   (not= :vector shape) (assoc :user wallet-address))]
                    ((handlers/open-orders-handler store) {:channel "openOrders" :data payload})
                    (and (= expected (get-in @store [:orders :open-orders]))
                         (true? (get-in @store [:orders :open-orders-hydrated?]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- sync-thenable
  [value]
  #js {:then (fn [on-success]
               (let [result (on-success value)]
                 (if (and (some? result) (fn? (.-then result)))
                   result
                   (sync-thenable result))))
       :catch (fn [_] (sync-thenable value))
       :finally (fn [f] (f) (sync-thenable value))})

(def ^:private never-settling
  (js/Promise. (fn [_ _] nil)))

(defn- cancel-success-response
  [cancel-count]
  {:status "ok"
   :response {:type "cancel"
              :data {:statuses (vec (repeat cancel-count "success"))}}})

(defn- rejected-thenable
  [err]
  #js {:then (fn [& _] (rejected-thenable err))
       :catch (fn [on-error]
                (let [result (on-error err)]
                  (when (instance? js/Promise result)
                    (.catch result (fn [_] nil)))
                  (sync-thenable nil)))
       :finally (fn [f] (f) (rejected-thenable err))})

(defn- stale-refresh-response
  [{:keys [stale-rows refresh-outcome]}]
  (if (= :error refresh-outcome)
    (rejected-thenable (js/Error. "open orders refresh failed"))
    (sync-thenable (vec stale-rows))))

(defn- run-cancel-then-stale-refresh!
  [{:keys [initial-rows cancels switch-wallet-before-response?] :as scenario}]
  (let [store (atom {:wallet {:address wallet-address
                              :agent {:status :ready}}
                     :orders {:open-orders []
                              :open-orders-snapshot (vec initial-rows)
                              :open-orders-snapshot-by-dex {}
                              :open-error nil}
                     :ui {:toast nil}})
        open-orders-requests (atom [])]
    (with-redefs [trading-api/cancel-order!
                  (fn cancel-order-stub
                    ([_store _address _action]
                     (sync-thenable (cancel-success-response (count cancels))))
                    ([_store _address _action _options]
                     (sync-thenable (cancel-success-response (count cancels)))))
                  api/request-frontend-open-orders!
                  (fn request-open-orders-stub
                    ([address]
                     (request-open-orders-stub address {}))
                    ([address opts]
                     (swap! open-orders-requests conj [address opts])
                     (if (seq (:dex opts))
                       never-settling
                       (do
                         (when switch-wallet-before-response?
                           (swap! store assoc-in [:wallet :address] other-address))
                         (stale-refresh-response scenario))))
                    ([address dex opts]
                     (request-open-orders-stub address (assoc opts :dex dex))))
                  api/request-clearinghouse-state!
                  (fn request-clearinghouse-stub
                    ([_address _dex] never-settling)
                    ([_address _dex _opts] never-settling))
                  api/ensure-perp-dexs-data!
                  (fn ensure-perp-dexs-stub
                    ([_store] never-settling)
                    ([_store _opts] never-settling))]
      (order-effects/api-cancel-order {:dispatch! (fn [& _] nil)
                                       :exchange-response-error (fn [resp] (pr-str resp))
                                       :runtime-error-message (fn [err] (str err))
                                       :show-toast! (fn [& _] nil)}
                                      nil
                                      store
                                      {:action {:type "cancel"
                                                :cancels (vec cancels)}}))
    {:state @store
     :open-orders-requests @open-orders-requests}))

(def ^:private fresh-oid-gen
  (gen/choose 61 90))

(def ^:private fresh-open-order-row-gen
  (gen/let [coin coin-gen
            oid fresh-oid-gen]
    {:coin coin :oid oid}))

(def ^:private cancel-scenario-gen
  (gen/let [initial-rows (gen/vector open-order-row-gen 1 8)
            picks (gen/vector gen/nat 1 4)
            extra-stale (gen/vector fresh-open-order-row-gen 1 3)
            switch-wallet-before-response? gen/boolean
            refresh-outcome (gen/elements [:success :error])]
    (let [oids (vec (distinct (keep row-oid initial-rows)))
          canceled-oids (vec (distinct (map #(nth oids (mod % (count oids))) picks)))]
      {:initial-rows initial-rows
       :cancels (mapv (fn [oid] {:a 0 :o oid}) canceled-oids)
       :canceled-oids (set canceled-oids)
       :stale-rows (into (vec initial-rows) extra-stale)
       :switch-wallet-before-response? switch-wallet-before-response?
       :refresh-outcome refresh-outcome})))

(defn- expected-orders-after-cancel-refresh
  [{:keys [initial-rows cancels stale-rows switch-wallet-before-response? refresh-outcome]}]
  (let [post-cancel-snapshot (surviving-rows initial-rows cancels)]
    (cond
      switch-wallet-before-response?
      {:snapshot post-cancel-snapshot :open-error? false}

      (= :error refresh-outcome)
      {:snapshot post-cancel-snapshot :open-error? true}

      :else
      {:snapshot (surviving-rows stale-rows cancels) :open-error? false})))

(deftest successful-cancel-guards-against-stale-post-cancel-rest-refresh-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [canceled-oids] :as scenario} cancel-scenario-gen]
                  (let [{:keys [state open-orders-requests]} (run-cancel-then-stale-refresh! scenario)
                        base-requests (remove #(seq (:dex (second %))) open-orders-requests)
                        expected (expected-orders-after-cancel-refresh scenario)]
                    (and (seq base-requests)
                         (every? #(true? (:force-refresh? (second %))) open-orders-requests)
                         (= (:snapshot expected) (get-in state [:orders :open-orders-snapshot]))
                         (= (:open-error? expected) (some? (get-in state [:orders :open-error])))
                         (every? #(contains? (get-in state [:orders :recently-canceled-oids]) %)
                                 canceled-oids)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-reset-drops-previous-account-cancel-guards-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [guard-values guard-values-gen
                               rows (gen/vector open-order-row-gen 0 8)
                               shape payload-shape-gen
                               dex dex-gen]
                  (let [guarded (cancel-guard/record-canceled-oids
                                 {:wallet {:address wallet-address}
                                  :orders {:open-orders []
                                           :open-orders-snapshot []
                                           :open-orders-snapshot-by-dex {}}}
                                 guard-values)
                        reset-state (account-state/reset-account-surface-state guarded)
                        payload (wrap-rows shape rows)
                        next-state (order-projections/apply-open-orders-success reset-state dex payload)]
                    (and (empty? (cancel-guard/state-guard-entries reset-state))
                         (= payload (snapshot-for-dex next-state dex))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private address-case-gen
  (gen/elements [:same :same-upper :other]))

(defn- requested-address
  [address-case]
  (case address-case
    :same wallet-address
    :same-upper (str "0x" (.toUpperCase (subs wallet-address 2)))
    :other other-address))

(deftest open-orders-refresh-for-a-previous-wallet-never-writes-snapshot-property-test
  (let [apply-for-address #'hyperopen.order.effects/apply-open-orders-success-for-active-address
        result (tc/quick-check
                150
                (prop/for-all [rows (gen/vector open-order-row-gen 0 6)
                               prior-rows (gen/vector open-order-row-gen 0 4)
                               address-case address-case-gen
                               dex dex-gen]
                  (let [initial {:wallet {:address wallet-address}
                                 :orders {:open-orders-snapshot (vec prior-rows)
                                          :open-orders-snapshot-by-dex {}}}
                        store (atom initial)
                        returned ((apply-for-address store (requested-address address-case) dex) rows)]
                    (and (= rows returned)
                         (if (= :other address-case)
                           (= initial @store)
                           (= (vec rows) (snapshot-for-dex @store dex)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- counting-request-attempt
  [calls]
  (fn [body opts attempt]
    (swap! calls conj [body opts attempt])
    (js/Promise. (fn [_ _] nil))))

(deftest forced-info-requests-never-join-an-in-flight-request-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [forced-count (gen/choose 1 5)
                               plain-count (gen/choose 0 3)
                               dedupe-key (gen/elements ["open-orders:0xabc" "frontendOpenOrders" :k])
                               keyed-by (gen/elements [:dedupe-key :cache-key])]
                  (let [calls (atom [])
                        single-flight (atom {})
                        request! (fn [opts]
                                   (flow/request-info-with-flow! :high
                                                                 (atom {})
                                                                 (constantly 0)
                                                                 single-flight
                                                                 (counting-request-attempt calls)
                                                                 {"type" "frontendOpenOrders"}
                                                                 opts))]
                    (dotimes [_ plain-count]
                      (request! {keyed-by dedupe-key}))
                    (dotimes [_ forced-count]
                      (request! {keyed-by dedupe-key :force-refresh? true}))
                    (= (+ (min plain-count 1) forced-count) (count @calls)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
