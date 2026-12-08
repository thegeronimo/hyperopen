(ns hyperopen.order.effects-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.default :as api]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.core-bootstrap.order-effects.test-support :as support]
            [hyperopen.order.effects :as effects]))

(def ^:private wallet-address
  "0x1111111111111111111111111111111111111111")

(def ^:private named-dex "xyz")

(defn- sync-resolved
  [value]
  (let [thenable #js {}]
    (set! (.-then thenable) (fn [on-resolved] (sync-resolved (on-resolved value))))
    (set! (.-catch thenable) (fn [_] thenable))
    thenable))

(defn- never-settling
  []
  (let [thenable #js {}]
    (set! (.-then thenable) (fn [_] thenable))
    (set! (.-catch thenable) (fn [_] thenable))
    thenable))

(def ^:private dex-gen
  (gen/elements [nil "xyz" "flx"]))

(def ^:private asset-gen
  (gen/one-of [(gen/return nil) (gen/choose 0 3)]))

(def ^:private oid-gen
  (gen/choose 1 12))

(def ^:private row-spec-gen
  (gen/frequency
   [[9 (gen/hash-map :oid oid-gen
                     :oid-as-string? gen/boolean
                     :oid-key (gen/elements [:oid :o])
                     :asset asset-gen
                     :dex dex-gen
                     :shape (gen/elements [:flat :nested])
                     :coin (gen/elements ["BTC" "ETH" "xyz:GOLD"]))]
    [1 (gen/hash-map :oid (gen/return nil)
                     :coin (gen/elements ["BTC" "SOL"]))]]))

(defn- render-row
  [{:keys [oid oid-as-string? oid-key asset dex shape coin]}]
  (if (nil? oid)
    {:coin coin}
    (let [oid-value (if oid-as-string? (str oid) oid)]
      (case shape
        :flat (cond-> {:coin coin oid-key oid-value}
                (some? asset) (assoc :asset-id asset)
                (some? dex) (assoc :dex dex))
        :nested (cond-> {:order (cond-> {:coin coin oid-key oid-value}
                                  (some? asset) (assoc :assetId asset))}
                  (some? dex) (assoc :dex dex))))))

(def ^:private cancel-spec-gen
  (gen/frequency
   [[9 (gen/hash-map :oid oid-gen
                     :oid-key (gen/elements [:o :oid])
                     :asset asset-gen
                     :dex dex-gen)]
    [1 (gen/hash-map :oid (gen/return nil)
                     :asset asset-gen)]]))

(defn- render-cancel
  [{:keys [oid oid-key asset dex]}]
  (cond-> {}
    (some? oid) (assoc oid-key oid)
    (some? asset) (assoc :a asset)
    (some? dex) (assoc :dex dex)))

(defn- identity-compatible?
  [a b]
  (or (nil? a) (nil? b) (= a b)))

(defn- cancel-covers-row?
  [cancel-spec row-spec]
  (and (some? (:oid row-spec))
       (some? (:oid cancel-spec))
       (= (:oid row-spec) (:oid cancel-spec))
       (identity-compatible? (:asset row-spec) (:asset cancel-spec))
       (identity-compatible? (:dex row-spec) (:dex cancel-spec))))

(defn- surviving-rows
  [row-specs cancel-specs]
  (->> row-specs
       (remove (fn [row-spec]
                 (some #(cancel-covers-row? % row-spec) cancel-specs)))
       (mapv render-row)))

(def ^:private container-key-gen
  (gen/elements [:vector :orders :openOrders :data]))

(def ^:private source-spec-gen
  (gen/hash-map :container container-key-gen
                :rows (gen/vector row-spec-gen 0 6)))

(defn- wrap-rows
  [container rows]
  (if (= :vector container)
    rows
    {container rows}))

(defn- unwrap-rows
  [container payload]
  (if (= :vector container)
    payload
    (get payload container)))

(def ^:private sources-gen
  (gen/hash-map :open-orders source-spec-gen
                :snapshot source-spec-gen
                :by-dex (gen/map (gen/elements ["xyz" "flx" "abc"])
                                 source-spec-gen
                                 {:max-elements 3})))

(defn- render-source
  [{:keys [container rows]}]
  (wrap-rows container (mapv render-row rows)))

(defn- orders-state
  [{:keys [open-orders snapshot by-dex]}]
  {:open-orders (render-source open-orders)
   :open-orders-snapshot (render-source snapshot)
   :open-orders-snapshot-by-dex (into {}
                                      (map (fn [[dex source]]
                                             [dex (render-source source)]))
                                      by-dex)})

(defn- source-pruned-as-modelled?
  [source-spec payload cancel-specs]
  (= (wrap-rows (:container source-spec)
                (surviving-rows (:rows source-spec) cancel-specs))
     payload))

(defn- orders-pruned-as-modelled?
  [{:keys [open-orders snapshot by-dex]} orders cancel-specs]
  (and (source-pruned-as-modelled? open-orders (:open-orders orders) cancel-specs)
       (source-pruned-as-modelled? snapshot (:open-orders-snapshot orders) cancel-specs)
       (= (set (keys by-dex))
          (set (keys (:open-orders-snapshot-by-dex orders))))
       (every? (fn [[dex source]]
                 (source-pruned-as-modelled? source
                                             (get-in orders [:open-orders-snapshot-by-dex dex])
                                             cancel-specs))
               by-dex)))

(defn- cancel-request
  [cancel-specs]
  {:action {:type "cancel"
            :cancels (mapv render-cancel cancel-specs)}})

(deftest prune-canceled-open-orders-removes-exactly-the-canceled-rows-from-every-source-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [sources sources-gen
                               cancel-specs (gen/vector cancel-spec-gen 0 4)]
                  (let [state {:orders (orders-state sources)
                               :wallet {:address wallet-address}}
                        pruned (effects/prune-canceled-open-orders state (cancel-request cancel-specs))]
                    (and (orders-pruned-as-modelled? sources (:orders pruned) cancel-specs)
                         (= (:wallet state) (:wallet pruned))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest prune-canceled-open-orders-is-idempotent-and-a-no-op-without-cancels-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [sources sources-gen
                               cancel-specs (gen/vector cancel-spec-gen 0 4)]
                  (let [state {:orders (orders-state sources)}
                        request (cancel-request cancel-specs)
                        once (effects/prune-canceled-open-orders state request)
                        twice (effects/prune-canceled-open-orders once request)
                        without-cancels (effects/prune-canceled-open-orders state (cancel-request []))]
                    (and (= once twice)
                         (= state without-cancels)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private cancel-attempt-gen
  (gen/hash-map :cancel (gen/hash-map :oid oid-gen
                                      :oid-key (gen/elements [:o :oid])
                                      :asset asset-gen
                                      :dex dex-gen)
                :succeeded? gen/boolean))

(defn- cancel-response
  [top-level-ok? attempts]
  (if top-level-ok?
    {:status "ok"
     :response {:type "cancel"
                :data {:statuses (mapv (fn [{:keys [succeeded?]}]
                                         (if succeeded?
                                           "success"
                                           {:error "Order was never placed, already canceled, or filled."}))
                                       attempts)}}}
    {:status "err"
     :response "Cancel rejected."}))

(defn- install-cancel-effect-stubs!
  [response-atom open-orders-calls]
  (let [original-cancel-order trading-api/cancel-order!
        original-open-orders api/request-frontend-open-orders!
        original-clearinghouse api/request-clearinghouse-state!
        original-spot-clearinghouse api/request-spot-clearinghouse-state!
        original-ensure-perp-dexs api/ensure-perp-dexs-data!]
    (set! trading-api/cancel-order!
          (fn
            ([_store _address _action] (sync-resolved @response-atom))
            ([_store _address _action _options] (sync-resolved @response-atom))))
    (set! api/request-frontend-open-orders!
          (fn
            ([address] (swap! open-orders-calls conj [address nil]) (never-settling))
            ([address opts] (swap! open-orders-calls conj [address (:dex opts)]) (never-settling))))
    (set! api/request-clearinghouse-state!
          (fn
            ([_address _dex] (never-settling))
            ([_address _dex _opts] (never-settling))))
    (set! api/request-spot-clearinghouse-state!
          (fn
            ([_address] (never-settling))
            ([_address _opts] (never-settling))))
    (set! api/ensure-perp-dexs-data!
          (fn
            ([_store] (sync-resolved [named-dex]))
            ([_store _opts] (sync-resolved [named-dex]))))
    (fn restore-cancel-effect-stubs! []
      (set! trading-api/cancel-order! original-cancel-order)
      (set! api/request-frontend-open-orders! original-open-orders)
      (set! api/request-clearinghouse-state! original-clearinghouse)
      (set! api/request-spot-clearinghouse-state! original-spot-clearinghouse)
      (set! api/ensure-perp-dexs-data! original-ensure-perp-dexs))))

(defn- effect-deps
  [dispatched]
  {:dispatch! (fn [_store _event actions]
                (swap! dispatched conj actions))
   :exchange-response-error support/test-exchange-response-error
   :runtime-error-message support/test-runtime-error-message
   :show-toast! support/test-show-toast!})

(deftest successful-cancel-prunes-open-order-sources-and-refreshes-open-orders-property-test
  (let [response-atom (atom nil)
        open-orders-calls (atom [])
        restore! (install-cancel-effect-stubs! response-atom open-orders-calls)]
    (try
      (let [result (tc/quick-check
                    150
                    (prop/for-all [sources sources-gen
                                   attempts (gen/vector cancel-attempt-gen 1 4)
                                   top-level-ok? (gen/frequency [[5 (gen/return true)]
                                                                 [1 (gen/return false)]])]
                      (let [dispatched (atom [])
                            store (atom (support/base-cancel-order-store
                                         {:wallet {:address wallet-address
                                                   :agent {:status :ready}}
                                          :orders (orders-state sources)}))
                            succeeded (if top-level-ok?
                                        (mapv :cancel (filter :succeeded? attempts))
                                        [])
                            refreshed? (boolean (seq succeeded))]
                        (reset! response-atom (cancel-response top-level-ok? attempts))
                        (reset! open-orders-calls [])
                        (effects/api-cancel-order (effect-deps dispatched)
                                                  nil
                                                  store
                                                  (cancel-request (mapv :cancel attempts)))
                        (and (orders-pruned-as-modelled? sources (:orders @store) succeeded)
                             (= (if refreshed?
                                  [[wallet-address nil] [wallet-address named-dex]]
                                  [])
                                @open-orders-calls)
                             (= (if refreshed?
                                  [[[:actions/refresh-order-history]]]
                                  [])
                                @dispatched)))))]
        (is (true? (:pass? result)) (pr-str (:shrunk result))))
      (finally
        (restore!)))))

(def ^:private submit-status-gen
  (gen/one-of
   [(gen/fmap (fn [oid] {:resting {:oid oid}}) (gen/choose 1 999))
    (gen/fmap (fn [oid] {:filled {:totalSz "1.0" :avgPx "100.0" :oid oid}}) (gen/choose 1 999))
    (gen/return "waitingForFill")
    (gen/fmap (fn [message] {:error message})
              (gen/elements ["Insufficient margin to place order."
                             "Order must have minimum value of $10."
                             "Post only order would have immediately matched, bbo was 100.0."]))]))

(defn- error-status?
  [status]
  (and (map? status) (string? (:error status))))

(def ^:private submit-case-gen
  (gen/hash-map :top-level-ok? (gen/frequency [[5 (gen/return true)]
                                               [1 (gen/return false)]])
                :status-shape (gen/elements [:statuses :statuses :single :absent])
                :statuses (gen/vector submit-status-gen 1 5)
                :asset-ids (gen/vector (gen/choose 0 9999) 1 3)))

(defn- submit-case-statuses
  [{:keys [status-shape statuses]}]
  (case status-shape
    :statuses statuses
    :single [(first statuses)]
    :absent []))

(defn- submit-response
  [{:keys [top-level-ok? status-shape statuses] :as submit-case}]
  (cond
    (not top-level-ok?)
    {:status "err" :response "Order rejected."}

    (= :absent status-shape)
    {:status "ok"}

    (= :single status-shape)
    {:status "ok" :response {:type "order" :data {:status (first statuses)}}}

    :else
    {:status "ok" :response {:type "order" :data {:statuses (submit-case-statuses submit-case)}}}))

(defn- submit-refresh-expected?
  [{:keys [top-level-ok?] :as submit-case}]
  (let [statuses (submit-case-statuses submit-case)
        error-count (count (filter error-status? statuses))
        success-count (- (count statuses) error-count)]
    (and top-level-ok?
         (or (zero? error-count)
             (pos? success-count)))))

(defn- case-address
  [idx]
  (let [hex (.toString idx 16)]
    (str "0x" (apply str (repeat (- 40 (count hex)) "0")) hex)))

(defn- submit-request
  [{:keys [asset-ids]}]
  {:action {:type "order"
            :orders (mapv (fn [asset-id]
                            {:a asset-id :b true :p "100" :s "1" :r false
                             :t {:limit {:tif "Gtc"}}})
                          asset-ids)
            :grouping "na"}})

(deftest successful-submit-refreshes-open-orders-on-every-dex-property-test
  (async done
    (let [cases (mapv (fn [idx submit-case]
                        (assoc submit-case :address (case-address (inc idx))))
                      (range)
                      (gen/sample submit-case-gen 150))
          response-by-address (into {} (map (juxt :address submit-response)) cases)
          dispatched-by-address (atom {})
          open-orders-calls (atom [])
          original-submit-order trading-api/submit-order!
          original-spot-clearinghouse api/request-spot-clearinghouse-state!
          restore-account-refresh-mocks! (support/install-account-refresh-mocks!
                                          open-orders-calls
                                          (atom [])
                                          [named-dex])]
      (set! trading-api/submit-order!
            (fn
              ([_store address _action]
               (js/Promise.resolve (get response-by-address address)))
              ([_store address _action _options]
               (js/Promise.resolve (get response-by-address address)))))
      (set! api/request-spot-clearinghouse-state!
            (fn
              ([_address] (js/Promise.resolve {:balances []}))
              ([_address _opts] (js/Promise.resolve {:balances []}))))
      (doseq [{:keys [address] :as submit-case} cases]
        (effects/api-submit-order
         {:dispatch! (fn [_store _event actions]
                       (swap! dispatched-by-address update address (fnil conj []) actions))
          :exchange-response-error support/test-exchange-response-error
          :runtime-error-message support/test-runtime-error-message
          :show-toast! support/test-show-toast!}
         nil
         (atom (support/base-submit-order-store
                {:wallet {:address address
                          :agent {:status :ready}}}))
         (submit-request submit-case)))
      (js/setTimeout
       (fn []
         (try
           (let [calls-by-address (group-by first @open-orders-calls)
                 observed (mapv (fn [{:keys [address] :as submit-case}]
                                  (assoc submit-case
                                         :open-orders-dexs (mapv second (get calls-by-address address))
                                         :dispatched (get @dispatched-by-address address [])))
                                cases)
                 refreshed-as-modelled? (fn [observation]
                                          (let [refreshed? (submit-refresh-expected? observation)]
                                            (and (= (if refreshed? [nil named-dex] [])
                                                    (:open-orders-dexs observation))
                                                 (= (if refreshed? [[[:actions/refresh-order-history]]] [])
                                                    (:dispatched observation)))))
                 result (tc/quick-check
                         150
                         (prop/for-all [observation (gen/elements observed)]
                           (refreshed-as-modelled? observation)))]
             (is (true? (:pass? result)) (pr-str (:shrunk result)))
             (is (nil? (first (remove refreshed-as-modelled? observed)))
                 (pr-str (first (remove refreshed-as-modelled? observed)))))
           (finally
             (set! trading-api/submit-order! original-submit-order)
             (set! api/request-spot-clearinghouse-state! original-spot-clearinghouse)
             (restore-account-refresh-mocks!)
             (done))))
       0))))
