(ns hyperopen.portfolio.optimizer.infrastructure.working-order-refresh-wiring-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.app.bootstrap :as app-bootstrap]
            [hyperopen.order.effects :as order-effects]
            [hyperopen.platform :as platform]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.portfolio.optimizer.infrastructure.deferred-watchers
             :as deferred-watchers]
            [hyperopen.portfolio.optimizer.infrastructure.working-order-refresh
             :as working-order-refresh]
            [hyperopen.portfolio.route-runtime-module :as route-runtime-module]
            [hyperopen.runtime.bootstrap :as runtime-bootstrap]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer
             :as portfolio-optimizer-adapters]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.execution
             :as execution-adapter]
            [hyperopen.runtime.wiring :as runtime-wiring]
            [hyperopen.test-support.async :as async-support]))

(def ^:private own-wallet
  "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(def ^:private spectated-wallet
  "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

(def ^:private ledger-status-gen
  (gen/elements [:submitted :resting :failed :skipped :blocked :error]))

(deftest execution-refreshes-open-orders-iff-a-row-rests-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [statuses (gen/vector ledger-status-gen 0 5)
                               cancellation (gen/elements [nil :ok :error :skipped])
                               address (gen/elements [nil own-wallet])
                               refresh-provided? gen/boolean]
                  (let [refreshes (atom [])
                        dispatches (atom [])
                        store (atom {:wallet {:address address}})
                        ledger (cond-> {:rows (mapv (fn [s] {:status s}) statuses)}
                                 cancellation (assoc :cancellations {:status cancellation}))
                        resting? (some #{:resting} statuses)
                        accepted? (some #{:resting :submitted} statuses)]
                    (#'execution-adapter/refresh-after-execution!
                     (cond-> {:dispatch! (fn [s _ actions] (swap! dispatches conj [s actions]))}
                       refresh-provided? (assoc :refresh-open-orders!
                                                (fn [s] (swap! refreshes conj s))))
                     store address ledger)
                    (and (= (if (and address refresh-provided? resting?) [store] [])
                            @refreshes)
                         (= (boolean (and address (or accepted? (= :ok cancellation))))
                            (= 1 (count @dispatches)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private plan-coins
  [["BTC" 0] ["ETH" 1] ["SOL" 2]])

(defn- plan-row
  [[coin _]]
  {:row-id (str "perp:" coin)
   :instrument-id (str "perp:" coin)
   :instrument-type :perp
   :coin coin
   :status :ready
   :side :buy
   :price 100
   :quantity 0.25
   :delta-notional-usd 25
   :intent {:kind :perp-order
            :instrument-id (str "perp:" coin)
            :side :buy
            :quantity 0.25
            :order-type :market
            :reduce-only? false}})

(defn- execution-plan
  [row-count]
  (let [rows (mapv plan-row (take row-count plan-coins))]
    {:scenario-id "scn_submit"
     :status :ready
     :execution-disabled? false
     :summary {:ready-count row-count :blocked-count 0}
     :rows rows}))

(defn- order-response
  [outcome oid]
  (case outcome
    :resting {:status "ok" :response {:data {:statuses [{:resting {:oid oid}}]}}}
    :filled {:status "ok" :response {:data {:statuses [{:filled {:avgPx "100"
                                                                 :totalSz "0.25"
                                                                 :oid oid}}]}}}
    :success {:status "ok" :response {:data {:statuses ["success"]}}}
    :error {:status "ok" :response {:data {:statuses [{:error "Insufficient margin"}]}}}))

(def ^:private execution-case-gen
  (gen/hash-map :outcomes (gen/vector (gen/elements [:resting :filled :success :error]) 1 3)
                :address (gen/frequency [[4 (gen/return own-wallet)]
                                         [1 (gen/return nil)]])))

(defn- execution-store
  [address plan]
  (atom {:wallet {:address address :agent {:status :ready}}
         :asset-selector {:market-by-key
                          (into {}
                                (map (fn [[coin asset-id]]
                                       [(str "perp:" coin) {:coin coin
                                                            :market-type :perp
                                                            :asset-id asset-id
                                                            :szDecimals 4}]))
                                plan-coins)}
         :portfolio {:optimizer
                     {:active-scenario {:loaded-id "scn_submit" :status :saved}
                      :execution-modal {:open? true :submitting? true :plan plan}}}}))

(defn- order-asset-id
  [action]
  (some-> action :orders first :a))

(defn- run-execution-case
  [{:keys [outcomes address]}]
  (let [plan (execution-plan (count outcomes))
        store (execution-store address plan)
        refreshes (atom [])
        outcome-by-asset (zipmap (map second plan-coins) outcomes)]
    (-> (with-redefs [portfolio-optimizer-adapters/*now-ms* (fn [] 1000)
                      portfolio-optimizer-adapters/*request-open-orders!* fixtures/nothing-open!
                      portfolio-optimizer-adapters/*submit-order!*
                      (fn [_store _address action]
                        (let [asset-id (order-asset-id action)]
                          (js/Promise.resolve
                           (order-response (get outcome-by-asset asset-id :success)
                                           (+ 500 (or asset-id 0))))))
                      portfolio-optimizer-adapters/*dispatch!* (fn [_ _ _] nil)
                      portfolio-optimizer-adapters/*refresh-account-open-orders!*
                      (fn [store*] (swap! refreshes conj store*))]
          (portfolio-optimizer-adapters/execute-portfolio-optimizer-plan-effect
           nil store plan))
        (.then (fn [ledger]
                 (let [rests? (and (some? address) (some #{:resting} outcomes))
                       ledger-rests? (some #(= :resting (:status %)) (:rows ledger))
                       ok? (and (= (boolean rests?) (boolean ledger-rests?))
                                (= (if rests? [store] []) @refreshes))]
                   (when-not ok?
                     {:case {:outcomes outcomes :address address}
                      :ledger-statuses (mapv :status (:rows ledger))
                      :refresh-calls (count @refreshes)})))))))

(deftest executing-a-plan-forces-the-open-orders-refresh-iff-a-row-rests-property-test
  (async done
    (let [cases (gen/sample execution-case-gen 100)]
      (-> (reduce (fn [acc case]
                    (.then acc (fn [failures]
                                 (.then (run-execution-case case)
                                        (fn [failure]
                                          (cond-> failures failure (conj failure)))))))
                  (js/Promise.resolve [])
                  cases)
          (.then (fn [failures]
                   (is (empty? failures) (pr-str (first failures)))
                   (done)))
          (.catch (async-support/unexpected-error done))))))

(def ^:private optional-installer-keys
  [[:install-agent-safety-watch! :agent-safety-watch-deps]
   [:install-optimization-progress-ticker! :optimization-progress-ticker-deps]
   [:install-working-order-refresh! :working-order-refresh-deps]
   [:install-optimizer-draft-watchers! :optimizer-draft-watchers-deps]
   [:install-margin-rec-watcher! :margin-rec-watcher-deps]
   [:install-vol-range-freshness-watcher! :vol-range-freshness-watcher-deps]
   [:install-hyperevm-balance-poller! :hyperevm-balance-poller-deps]])

(deftest runtime-watchers-install-working-order-refresh-iff-provided-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [present (gen/vector gen/boolean (count optional-installer-keys))
                               deps-token gen/nat]
                  (let [calls (atom [])
                        installer (fn [k] (fn [deps] (swap! calls conj [k deps])))
                        provided (keep (fn [[[k dk] present?]] (when present? [k dk]))
                                       (map vector optional-installer-keys present))
                        args (reduce (fn [acc [k dk]]
                                       (assoc acc k (installer k) dk {:token deps-token :for k}))
                                     {:store (atom {})
                                      :install-store-cache-watchers! (fn [& _] nil)
                                      :install-websocket-watchers! (fn [& _] nil)}
                                     provided)]
                    (runtime-bootstrap/install-runtime-watchers! args)
                    (and (= (set (map (fn [[k _]] [k {:token deps-token :for k}]) provided))
                            (set @calls))
                         (= (count provided) (count @calls))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- bootstrap-watchers-deps
  [store]
  (let [captured (atom nil)]
    (with-redefs [runtime-wiring/runtime-registration-deps (fn ([] {}) ([_] {}))
                  runtime-bootstrap/bootstrap-runtime! (fn [deps] (reset! captured deps))]
      (app-bootstrap/bootstrap-runtime! {:runtime (atom {}) :store store}))
    (:watchers-deps @captured)))

(def ^:private account-case-gen
  (gen/hash-map :wallet (gen/elements [nil own-wallet])
                :spectating? gen/boolean))

(defn- account-state
  [{:keys [wallet spectating?]}]
  (-> {:router {:path "/portfolio/optimize"}
       :wallet {:address wallet}
       :orders {:open-orders-hydrated? true
                :open-orders [{:oid 1001 :coin "BTC" :sz "1"}]}}
      (cond-> spectating?
        (assoc :account-context {:spectate-mode {:active? true
                                                 :address spectated-wallet}}))
      (assoc-in contracts/execution-history-path
                [{:attempt-id "exec_0"
                  :rows [{:row-id "perp:BTC"
                          :instrument-id "perp:BTC"
                          :status :resting
                          :response {:status "ok"
                                     :response {:data {:statuses [{:resting {:oid 1001}}]}}}}]}])))

(defn- expected-refresh-address
  [{:keys [wallet spectating?]}]
  (if spectating? spectated-wallet wallet))

(deftest app-bootstrap-wires-the-working-order-poll-to-the-account-surface-refresh-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [account account-case-gen]
                  (let [store (atom (account-state account))
                        surface-refreshes (atom [])
                        intervals (atom [])
                        clears (atom [])
                        deps (bootstrap-watchers-deps store)
                        install! (:install-working-order-refresh! deps)
                        refresh-deps (:working-order-refresh-deps deps)
                        address (expected-refresh-address account)]
                    (with-redefs [order-effects/refresh-account-surfaces-after-order-mutation!
                                  (fn [store* address*]
                                    (swap! surface-refreshes conj [store* address*]))
                                  platform/set-interval! (fn [f ms]
                                                           (swap! intervals conj [f ms])
                                                           [::interval (count @intervals)])
                                  platform/clear-interval! (fn [id] (swap! clears conj id))]
                      (deferred-watchers/reset-for-tests!)
                      (when (fn? install!)
                        (install! refresh-deps))
                      (deferred-watchers/register-module-installers!
                       route-runtime-module/module-installers)
                      (doseq [[tick! _] @intervals] (tick!))
                      (let [polled @surface-refreshes]
                        (swap! store assoc-in [:router :path] "/trade")
                        (reset! surface-refreshes [])
                        ((:refresh-open-orders! refresh-deps) store)
                        (deferred-watchers/reset-for-tests!)
                        (deferred-watchers/register-module-installers!
                         route-runtime-module/module-installers)
                        (and (identical? working-order-refresh/install-working-order-refresh!
                                         (:working-order-refresh route-runtime-module/module-installers))
                             (identical? store (:store refresh-deps))
                             (= (if (:wallet account)
                                  [working-order-refresh/default-interval-ms]
                                  [])
                                (mapv second @intervals))
                             (= 20000 working-order-refresh/default-interval-ms)
                             (= (if (:wallet account) [[::interval 1]] []) @clears)
                             (= (if (:wallet account) [[store address]] []) polled)
                             (= (if address [[store address]] []) @surface-refreshes)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
