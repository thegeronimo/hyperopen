(ns hyperopen.startup.runtime.account-state-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.surface-service :as account-surface-service]
            [hyperopen.startup.runtime :as startup-runtime]
            [hyperopen.startup.runtime.account-state :as account-state]))

(def ^:private cleared-path-entries
  [[[:webdata2] nil]
   [[:orders :open-orders] []]
   [[:orders :open-orders-hydrated?] false]
   [[:orders :open-orders-snapshot] []]
   [[:orders :open-orders-snapshot-by-dex] {}]
   [[:orders :open-error] nil]
   [[:orders :open-error-category] nil]
   [[:orders :fills] []]
   [[:orders :fills-error] nil]
   [[:orders :fills-error-category] nil]
   [[:orders :fundings-raw] []]
   [[:orders :fundings] []]
   [[:orders :order-history] []]
   [[:orders :ledger] []]
   [[:orders :twap-states] []]
   [[:orders :twap-history] []]
   [[:orders :twap-slice-fills] []]
   [[:orders :pending-cancel-oids] nil]
   [[:orders :recently-canceled-oids] #{}]
   [[:orders :recently-canceled-order-keys] #{}]
   [[:account-info :funding-history :loading?] false]
   [[:account-info :funding-history :error] nil]
   [[:account-info :order-history :loading?] false]
   [[:account-info :order-history :error] nil]
   [[:account-info :order-history :loaded-at-ms] nil]
   [[:account-info :order-history :loaded-for-address] nil]
   [[:spot :clearinghouse-state] nil]
   [[:spot :loading-balances?] false]
   [[:spot :error] nil]
   [[:spot :error-category] nil]
   [[:perp-dex-clearinghouse] {}]
   [[:perp-dex-clearinghouse-error] nil]
   [[:perp-dex-clearinghouse-error-category] nil]
   [[:vaults :user-equities] []]
   [[:vaults :user-equity-by-address] {}]
   [[:vaults :user-equities-for-address] nil]
   [[:vaults :user-equities-error-for-address] nil]
   [[:vaults :user-equities-request-id] nil]
   [[:vaults :loading :user-equities?] false]
   [[:vaults :loading :user-equities-for-address] nil]
   [[:vaults :errors :user-equities] nil]
   [[:vaults :loaded-at-ms :user-equities] nil]
   [[:hyperevm :balances :by-address] {}]
   [[:portfolio :summary-by-key] {}]
   [[:portfolio :user-fees] nil]
   [[:portfolio :ledger-updates] []]
   [[:portfolio :loading?] false]
   [[:portfolio :user-fees-loading?] false]
   [[:portfolio :user-fees-loading-for-address] nil]
   [[:portfolio :ledger-loading?] false]
   [[:portfolio :error] nil]
   [[:portfolio :user-fees-error] nil]
   [[:portfolio :user-fees-error-for-address] nil]
   [[:portfolio :ledger-error] nil]
   [[:portfolio :loaded-at-ms] nil]
   [[:portfolio :user-fees-loaded-at-ms] nil]
   [[:portfolio :user-fees-loaded-for-address] nil]
   [[:portfolio :ledger-loaded-at-ms] nil]
   [[:account :mode] :classic]
   [[:account :abstraction-raw] nil]])

(def ^:private stale-value-gen
  (gen/one-of [(gen/return nil)
               gen/small-integer
               gen/boolean
               gen/string-alphanumeric
               (gen/vector gen/small-integer 1 3)
               (gen/map gen/keyword gen/small-integer {:min-elements 1 :max-elements 3})]))

(def ^:private unrelated-state-gen
  (gen/let [route gen/string-alphanumeric
            asset gen/string-alphanumeric
            price gen/small-integer
            ui-flag gen/boolean]
    {:router {:path route}
     :active-asset asset
     :order-form {:price price}
     :ui {:flag ui-flag}}))

(def ^:private stale-state-gen
  (gen/let [values (gen/vector stale-value-gen (count cleared-path-entries))
            unrelated unrelated-state-gen]
    (reduce (fn [state [[path _] value]]
              (assoc-in state path value))
            unrelated
            (map vector cleared-path-entries values))))

(deftest reset-clears-every-account-derived-path-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state stale-state-gen]
                  (let [reset-state (account-state/reset-account-surface-state state)]
                    (every? (fn [[path empty-value]]
                              (= empty-value (get-in reset-state path)))
                            cleared-path-entries))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest reset-is-idempotent-and-preserves-unrelated-state-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state stale-state-gen]
                  (let [once (account-state/reset-account-surface-state state)
                        twice (account-state/reset-account-surface-state once)]
                    (and (= once twice)
                         (every? #(= (get state %) (get once %))
                                 [:router :active-asset :order-form :ui])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector (gen/elements (vec "0123456789abcdef")) 40)))

(def ^:private stale-store-gen
  (gen/let [state stale-state-gen
            request-id gen/nat
            bootstrapped-address address-gen]
    {:state (assoc-in state [:account-info :order-history :request-id] request-id)
     :request-id request-id
     :bootstrapped-address bootstrapped-address}))

(defn- account-paths-emptied?
  [state]
  (every? (fn [[path empty-value]]
            (= empty-value (get-in state path)))
          cleared-path-entries))

(defn- unrelated-state-preserved?
  [before after]
  (every? #(= (get before %) (get after %))
          [:router :active-asset :order-form :ui]))

(defn- disconnected-via-address-handler
  [state bootstrapped-address]
  (let [store (atom state)
        startup-runtime-atom (atom {:bootstrapped-address bootstrapped-address})
        handlers (atom [])]
    (startup-runtime/install-address-handlers!
     {:store store
      :startup-runtime startup-runtime-atom
      :bootstrap-account-data! (fn [_] nil)
      :add-handler! (fn [handler] (swap! handlers conj handler))
      :sync-current-address! (fn [_] nil)
      :sync-current-address-on-install? false
      :create-user-handler (fn [_ _] {:kind :user-handler})
      :subscribe-user! (fn [& _] nil)
      :unsubscribe-user! (fn [& _] nil)
      :address-handler-reify (fn [on-change _] {:on-change on-change})})
    ((:on-change (last @handlers)) nil)
    {:state @store
     :startup @startup-runtime-atom}))

(defn- disconnected-directly
  [state bootstrapped-address]
  (let [store (atom state)
        startup-runtime-atom (atom {:bootstrapped-address bootstrapped-address})]
    (startup-runtime/clear-disconnected-account-state!
     {:store store
      :startup-runtime startup-runtime-atom
      :address nil})
    {:state @store
     :startup @startup-runtime-atom}))

(defn- disconnect-outcome-cleared?
  [{:keys [state request-id]} {after :state startup :startup}]
  (and (account-paths-emptied? after)
       (nil? (:bootstrapped-address startup))
       (= (inc request-id) (get-in after [:account-info :order-history :request-id]))
       (unrelated-state-preserved? state after)))

(deftest disconnect-clears-every-account-derived-path-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [state bootstrapped-address] :as seeded} stale-store-gen]
                  (and (disconnect-outcome-cleared?
                        seeded
                        (disconnected-via-address-handler state bootstrapped-address))
                       (disconnect-outcome-cleared?
                        seeded
                        (disconnected-directly state bootstrapped-address)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest switching-account-clears-every-account-derived-path-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [state bootstrapped-address]} stale-store-gen
                               next-address address-gen]
                  (let [store (atom state)
                        startup-runtime-atom (atom {:bootstrapped-address bootstrapped-address})]
                    (with-redefs [account-surface-service/bootstrap-account-surfaces! (fn [_] nil)]
                      (startup-runtime/bootstrap-account-data!
                       {:store store
                        :startup-runtime startup-runtime-atom
                        :address (if (= next-address bootstrapped-address)
                                   (str next-address "0")
                                   next-address)}))
                    (and (account-paths-emptied? @store)
                         (unrelated-state-preserved? state @store)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
