(ns hyperopen.order.effects.spot-refresh-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.surface-service :as surface-service]
            [hyperopen.api.default :as api]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.core-bootstrap.order-effects.test-support :as support]
            [hyperopen.order.effects :as effects]
            [hyperopen.order.effects.spot-refresh :as spot-refresh]))

(def ^:private wallet-address
  "0x2222222222222222222222222222222222222222")

(def ^:private forced-high-priority
  {:priority :high :force-refresh? true})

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

(def ^:private asset-id-gen-by-class
  {:base-perp (gen/one-of [(gen/elements [0 1 9999])
                           (gen/choose 0 9999)])
   :spot (gen/one-of [(gen/elements [10000 10107 11035 99999])
                      (gen/choose 10000 99999)])
   :builder-perp (gen/one-of [(gen/elements [100000 110003 199999])
                              (gen/fmap (fn [[dex idx]] (+ 100000 (* dex 10000) idx))
                                        (gen/tuple (gen/choose 1 9) (gen/choose 0 9999)))])
   :outcome (gen/one-of [(gen/return 100000000)
                         (gen/elements [100000001 100005160])
                         (gen/fmap #(+ 100000000 %) (gen/choose 0 1000000))])
   :malformed (gen/elements [nil js/NaN "10107" "100000000" :spot])})

(def ^:private spot-clearinghouse-classes
  #{:spot :outcome})

(def ^:private tagged-asset-gen
  (gen/bind (gen/elements (keys asset-id-gen-by-class))
            (fn [asset-class]
              (gen/fmap (fn [asset-id] {:class asset-class :a asset-id})
                        (get asset-id-gen-by-class asset-class)))))

(defn- touches-spot-clearinghouse?
  [tagged-assets]
  (boolean (some (comp spot-clearinghouse-classes :class) tagged-assets)))

(defn- render-order
  [{:keys [a]}]
  {:a a :b true :p "1" :s "1" :r false :t {:limit {:tif "Gtc"}}})

(defn- render-cancel
  [idx {:keys [a]}]
  {:a a :o (inc idx)})

(def ^:private entries-gen
  (gen/one-of [(gen/return nil)
               (gen/vector tagged-asset-gen 0 4)]))

(def ^:private mutation-case-gen
  (gen/hash-map :orders entries-gen
                :cancels entries-gen
                :envelope (gen/frequency [[8 (gen/return :action)]
                                          [1 (gen/return :no-action)]
                                          [1 (gen/return :nil-request)]])))

(defn- mutation-request
  [{:keys [orders cancels envelope]}]
  (case envelope
    :nil-request nil
    :no-action {:action nil}
    :action {:action (cond-> {:type (if (seq orders) "order" "cancel")}
                       (some? orders) (assoc :orders (mapv render-order orders))
                       (some? cancels) (assoc :cancels (vec (map-indexed render-cancel cancels))))}))

(defn- mutation-touches-spot-clearinghouse?
  [{:keys [orders cancels envelope]}]
  (and (= :action envelope)
       (touches-spot-clearinghouse? (concat orders cancels))))

(deftest spot-balance-order-mutation-matches-asset-class-model-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [mutation-case mutation-case-gen]
                  (= (mutation-touches-spot-clearinghouse? mutation-case)
                     (spot-refresh/spot-balance-order-mutation? (mutation-request mutation-case)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest order-mutation-refresh-opts-requests-spot-refresh-exactly-for-spot-and-outcome-assets-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [mutation-case mutation-case-gen]
                  (= {:refresh-spot? (mutation-touches-spot-clearinghouse? mutation-case)}
                     (spot-refresh/order-mutation-refresh-opts (mutation-request mutation-case)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private refresh-spot-flag-gen
  (gen/elements [true false nil :absent "true" 1]))

(deftest refresh-after-order-mutation-forces-spot-refresh-only-when-requested-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [refresh-spot-flag refresh-spot-flag-gen]
                  (let [spot-calls (atom [])
                        store (atom {:wallet {:address wallet-address}})]
                    (surface-service/refresh-after-order-mutation!
                     (cond-> {:store store
                              :address wallet-address
                              :refresh-spot-clearinghouse! (fn [_store address opts]
                                                             (swap! spot-calls conj [address opts]))}
                       (not= :absent refresh-spot-flag) (assoc :refresh-spot? refresh-spot-flag)))
                    (= (if (true? refresh-spot-flag)
                         [[wallet-address forced-high-priority]]
                         [])
                       @spot-calls))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- install-sync-account-stubs!
  [spot-calls]
  (let [original-open-orders api/request-frontend-open-orders!
        original-clearinghouse api/request-clearinghouse-state!
        original-spot-clearinghouse api/request-spot-clearinghouse-state!
        original-ensure-perp-dexs api/ensure-perp-dexs-data!]
    (set! api/request-frontend-open-orders!
          (fn
            ([_address] (never-settling))
            ([_address _opts] (never-settling))))
    (set! api/request-clearinghouse-state!
          (fn
            ([_address _dex] (never-settling))
            ([_address _dex _opts] (never-settling))))
    (set! api/request-spot-clearinghouse-state!
          (fn
            ([address] (swap! spot-calls conj [address {}]) (never-settling))
            ([address opts] (swap! spot-calls conj [address opts]) (never-settling))))
    (set! api/ensure-perp-dexs-data!
          (fn
            ([_store] (never-settling))
            ([_store _opts] (never-settling))))
    (fn restore-sync-account-stubs! []
      (set! api/request-frontend-open-orders! original-open-orders)
      (set! api/request-clearinghouse-state! original-clearinghouse)
      (set! api/request-spot-clearinghouse-state! original-spot-clearinghouse)
      (set! api/ensure-perp-dexs-data! original-ensure-perp-dexs))))

(deftest order-mutation-account-refresh-reaches-spot-clearinghouse-for-spot-and-outcome-assets-property-test
  (let [spot-calls (atom [])
        restore! (install-sync-account-stubs! spot-calls)]
    (try
      (let [result (tc/quick-check
                    200
                    (prop/for-all [mutation-case mutation-case-gen]
                      (let [store (atom {:wallet {:address wallet-address}})]
                        (reset! spot-calls [])
                        (effects/refresh-account-surfaces-after-order-mutation!
                         store
                         wallet-address
                         (spot-refresh/order-mutation-refresh-opts (mutation-request mutation-case)))
                        (= (if (mutation-touches-spot-clearinghouse? mutation-case)
                             [[wallet-address forced-high-priority]]
                             [])
                           @spot-calls))))]
        (is (true? (:pass? result)) (pr-str (:shrunk result))))
      (finally
        (restore!)))))

(defn- sync-rejected
  [error]
  (let [thenable #js {}]
    (set! (.-then thenable) (fn [_] thenable))
    (set! (.-catch thenable) (fn [on-rejected] (sync-resolved (on-rejected error))))
    thenable))

(def ^:private spot-snapshot-case-gen
  (gen/hash-map :balances (gen/vector (gen/hash-map :coin (gen/elements ["USDC" "HYPE" "+10" "PURR"])
                                                    :total (gen/fmap str (gen/choose 0 100000)))
                                      0 3)
                :request-succeeds? gen/boolean
                :store-wallet (gen/elements [:same :same-uppercase :other :none])))

(defn- snapshot-store-wallet
  [store-wallet]
  (case store-wallet
    :same wallet-address
    :same-uppercase (str "0x" (.toUpperCase (subs wallet-address 2)))
    :other "0x3333333333333333333333333333333333333333"
    :none nil))

(deftest spot-clearinghouse-snapshot-lands-in-store-only-for-the-active-wallet-property-test
  (let [response-atom (atom nil)
        original-spot-clearinghouse api/request-spot-clearinghouse-state!]
    (set! api/request-spot-clearinghouse-state!
          (fn
            ([_address] @response-atom)
            ([_address _opts] @response-atom)))
    (try
      (let [result (tc/quick-check
                    200
                    (prop/for-all [{:keys [balances request-succeeds? store-wallet]} spot-snapshot-case-gen]
                      (let [payload {:balances balances}
                            initial {:wallet {:address (snapshot-store-wallet store-wallet)}
                                     :spot {:clearinghouse-state {:balances [{:coin "STALE" :total "1"}]}
                                            :loading-balances? true
                                            :error nil}}
                            store (atom initial)
                            active? (contains? #{:same :same-uppercase} store-wallet)]
                        (reset! response-atom (if request-succeeds?
                                                (sync-resolved payload)
                                                (sync-rejected (js/Error. "spot clearinghouse unavailable"))))
                        (spot-refresh/refresh-spot-clearinghouse-snapshot! store wallet-address forced-high-priority)
                        (cond
                          (not active?)
                          (= initial @store)

                          request-succeeds?
                          (and (= payload (get-in @store [:spot :clearinghouse-state]))
                               (false? (get-in @store [:spot :loading-balances?]))
                               (nil? (get-in @store [:spot :error])))

                          :else
                          (and (= (get-in initial [:spot :clearinghouse-state])
                                  (get-in @store [:spot :clearinghouse-state]))
                               (false? (get-in @store [:spot :loading-balances?]))
                               (some? (get-in @store [:spot :error])))))))]
        (is (true? (:pass? result)) (pr-str (:shrunk result))))
      (finally
        (set! api/request-spot-clearinghouse-state! original-spot-clearinghouse)))))

(defn- effect-deps
  [dispatched]
  {:dispatch! (fn [_store _event actions]
                (swap! dispatched conj actions))
   :exchange-response-error support/test-exchange-response-error
   :runtime-error-message support/test-runtime-error-message
   :show-toast! support/test-show-toast!})

(def ^:private cancel-attempt-gen
  (gen/hash-map :asset tagged-asset-gen
                :succeeded? gen/boolean))

(deftest successful-cancel-refreshes-spot-balances-for-spot-and-outcome-cancels-property-test
  (let [spot-calls (atom [])
        response-atom (atom nil)
        restore-account-stubs! (install-sync-account-stubs! spot-calls)
        original-cancel-order trading-api/cancel-order!]
    (set! trading-api/cancel-order!
          (fn
            ([_store _address _action] (sync-resolved @response-atom))
            ([_store _address _action _options] (sync-resolved @response-atom))))
    (try
      (let [result (tc/quick-check
                    200
                    (prop/for-all [attempts (gen/vector cancel-attempt-gen 1 4)]
                      (let [store (atom (support/base-cancel-order-store
                                         {:wallet {:address wallet-address
                                                   :agent {:status :ready}}}))
                            any-succeeded? (boolean (some :succeeded? attempts))
                            request {:action {:type "cancel"
                                              :cancels (vec (map-indexed (fn [idx {:keys [asset]}]
                                                                           (render-cancel idx asset))
                                                                         attempts))}}]
                        (reset! spot-calls [])
                        (reset! response-atom
                                {:status "ok"
                                 :response {:type "cancel"
                                            :data {:statuses (mapv (fn [{:keys [succeeded?]}]
                                                                     (if succeeded?
                                                                       "success"
                                                                       {:error "Order was never placed, already canceled, or filled."}))
                                                                   attempts)}}})
                        (effects/api-cancel-order (effect-deps (atom [])) nil store request)
                        (= (if (and any-succeeded?
                                    (touches-spot-clearinghouse? (map :asset attempts)))
                             [[wallet-address forced-high-priority]]
                             [])
                           @spot-calls))))]
        (is (true? (:pass? result)) (pr-str (:shrunk result))))
      (finally
        (set! trading-api/cancel-order! original-cancel-order)
        (restore-account-stubs!)))))

(def ^:private submit-status-gen
  (gen/one-of
   [(gen/fmap (fn [oid] {:resting {:oid oid}}) (gen/choose 1 999))
    (gen/fmap (fn [oid] {:filled {:totalSz "1.0" :avgPx "0.5" :oid oid}}) (gen/choose 1 999))
    (gen/return {:error "Insufficient spot balance."})]))

(def ^:private submit-case-gen
  (gen/hash-map :top-level-ok? (gen/frequency [[5 (gen/return true)]
                                               [1 (gen/return false)]])
                :statuses (gen/vector submit-status-gen 1 4)
                :orders (gen/vector tagged-asset-gen 1 4)))

(defn- submit-refresh-expected?
  [{:keys [top-level-ok? statuses]}]
  (let [error-count (count (filter :error statuses))
        success-count (- (count statuses) error-count)]
    (and top-level-ok?
         (or (zero? error-count)
             (pos? success-count)))))

(defn- submit-response
  [{:keys [top-level-ok? statuses]}]
  (if top-level-ok?
    {:status "ok" :response {:type "order" :data {:statuses statuses}}}
    {:status "err" :response "Order rejected."}))

(defn- case-address
  [idx]
  (let [hex (.toString idx 16)]
    (str "0x" (apply str (repeat (- 40 (count hex)) "0")) hex)))

(defn- spot-balances-payload
  [address]
  {:balances [{:coin "USDC" :total (subs address 30)}]})

(deftest submitted-spot-or-outcome-order-refreshes-spot-balances-property-test
  (async done
    (let [cases (mapv (fn [idx submit-case]
                        (assoc submit-case :address (case-address (inc idx))))
                      (range)
                      (gen/sample submit-case-gen 150))
          response-by-address (into {} (map (juxt :address submit-response)) cases)
          stores-by-address (into {}
                                  (map (fn [{:keys [address]}]
                                         [address (atom (support/base-submit-order-store
                                                         {:wallet {:address address
                                                                   :agent {:status :ready}}}))]))
                                  cases)
          spot-calls (atom [])
          original-submit-order trading-api/submit-order!
          original-spot-clearinghouse api/request-spot-clearinghouse-state!
          restore-account-refresh-mocks! (support/install-account-refresh-mocks! (atom []) (atom []) [])]
      (set! trading-api/submit-order!
            (fn
              ([_store address _action]
               (js/Promise.resolve (get response-by-address address)))
              ([_store address _action _options]
               (js/Promise.resolve (get response-by-address address)))))
      (set! api/request-spot-clearinghouse-state!
            (fn
              ([address]
               (swap! spot-calls conj [address {}])
               (js/Promise.resolve (spot-balances-payload address)))
              ([address opts]
               (swap! spot-calls conj [address opts])
               (js/Promise.resolve (spot-balances-payload address)))))
      (doseq [{:keys [address orders]} cases]
        (effects/api-submit-order
         (effect-deps (atom []))
         nil
         (get stores-by-address address)
         {:action {:type "order"
                   :orders (mapv render-order orders)
                   :grouping "na"}}))
      (js/setTimeout
       (fn []
         (try
           (let [calls-by-address (group-by first @spot-calls)
                 observed (mapv (fn [{:keys [address] :as submit-case}]
                                  (assoc submit-case
                                         :spot-calls (vec (get calls-by-address address))
                                         :spot-snapshot (get-in @(get stores-by-address address)
                                                                [:spot :clearinghouse-state])))
                                cases)
                 spot-refreshed-as-modelled? (fn [observation]
                                               (let [expected? (and (submit-refresh-expected? observation)
                                                                    (touches-spot-clearinghouse? (:orders observation)))]
                                                 (and (= (if expected?
                                                           [[(:address observation) forced-high-priority]]
                                                           [])
                                                         (:spot-calls observation))
                                                      (= (when expected? (spot-balances-payload (:address observation)))
                                                         (:spot-snapshot observation)))))
                 result (tc/quick-check
                         150
                         (prop/for-all [observation (gen/elements observed)]
                           (spot-refreshed-as-modelled? observation)))]
             (is (true? (:pass? result)) (pr-str (:shrunk result)))
             (is (nil? (first (remove spot-refreshed-as-modelled? observed)))
                 (pr-str (first (remove spot-refreshed-as-modelled? observed)))))
           (finally
             (set! trading-api/submit-order! original-submit-order)
             (set! api/request-spot-clearinghouse-state! original-spot-clearinghouse)
             (restore-account-refresh-mocks!)
             (done))))
       0))))

(def ^:private account-view-state-gen
  (gen/hash-map :route (gen/elements [nil "" "/trade" "/trade/BTC" "/portfolio" "/vaults" "/staking" "/optimize"])
                :selected-tab (gen/elements [nil :balances :outcomes :positions :open-orders :trade-history :funding-history])
                :funding-modal-open? gen/boolean
                :margin-modal-open? gen/boolean
                :vault-transfer-modal-open? gen/boolean))

(defn- account-view-state
  [{:keys [route selected-tab funding-modal-open? margin-modal-open? vault-transfer-modal-open?]}]
  {:wallet {:address wallet-address}
   :router {:path route}
   :account-info {:selected-tab selected-tab}
   :funding-ui {:modal {:open? funding-modal-open?}}
   :positions-ui {:margin-modal {:open? margin-modal-open?}}
   :vaults-ui {:vault-transfer-modal {:open? vault-transfer-modal-open?}}})

(deftest user-fill-always-refreshes-spot-balances-regardless-of-visible-surface-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [view-state account-view-state-gen]
                  (let [spot-calls (atom [])]
                    (surface-service/refresh-after-user-fill!
                     {:store (atom (account-view-state view-state))
                      :address wallet-address
                      :refresh-spot-clearinghouse! (fn [_store address opts]
                                                     (swap! spot-calls conj [address opts]))})
                    (= [[wallet-address forced-high-priority]]
                       @spot-calls))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
