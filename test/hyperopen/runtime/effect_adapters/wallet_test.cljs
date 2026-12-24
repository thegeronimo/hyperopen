(ns hyperopen.runtime.effect-adapters.wallet-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [nexus.registry :as nxr]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.platform :as platform]
            [hyperopen.platform.time-limit :as time-limit]
            [hyperopen.runtime.effect-adapters :as effect-adapters]
            [hyperopen.runtime.effect-adapters.wallet :as wallet-adapters]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.wallet.agent-runtime :as agent-runtime]))

(deftest facade-wallet-adapters-delegate-to-wallet-module-test
  (is (identical? wallet-adapters/connect-wallet effect-adapters/connect-wallet))
  (is (identical? wallet-adapters/set-agent-storage-mode effect-adapters/set-agent-storage-mode))
  (is (identical? wallet-adapters/copy-wallet-address effect-adapters/copy-wallet-address))
  (is (identical? wallet-adapters/make-copy-wallet-address effect-adapters/make-copy-wallet-address))
  (is (identical? wallet-adapters/copy-spectate-link effect-adapters/copy-spectate-link))
  (is (identical? wallet-adapters/make-copy-spectate-link effect-adapters/make-copy-spectate-link)))

(deftest unlock-agent-trading-dispatches-after-success-actions-when-ready-test
  (async done
    (let [store (atom {:wallet {:address "0xabc"
                                :agent {:status :unlocking}}})
          after-success-actions [[:actions/submit-unlocked-order-request
                                  {:action {:type "order"}}]]
          dispatched (atom [])
          original-unlock agent-runtime/unlock-agent-trading!
          original-dispatch nxr/dispatch]
      (set! agent-runtime/unlock-agent-trading!
            (fn [{:keys [store]}]
              (swap! store assoc-in [:wallet :agent :status] :ready)
              (js/Promise.resolve :unlocked)))
      (set! nxr/dispatch
            (fn [store ctx effects]
              (swap! dispatched conj [store ctx effects])))
      (-> (wallet-adapters/unlock-agent-trading nil
                                                store
                                                {:after-success-actions after-success-actions})
          (.then
           (fn [_]
             (is (= [[store nil after-success-actions]]
                    @dispatched))))
          (.catch
           (fn [err]
             (is false (str "Unexpected error: " err))))
          (.finally
           (fn []
             (set! agent-runtime/unlock-agent-trading! original-unlock)
             (set! nxr/dispatch original-dispatch)
             (done)))))))

(def ^:private owner "0x1111111111111111111111111111111111111111")
(def ^:private other-owner "0x3333333333333333333333333333333333333333")
(def ^:private subaccount "0x2222222222222222222222222222222222222222")

(defn- after-unlocking!
  "Unlocks, applies `meanwhile` to the state before the passkey has answered with
  `unlocked?`, and resolves to {:dispatched :toast}."
  [meanwhile unlocked?]
  (let [store (atom {:wallet {:address owner :agent {:status :unlocking}}
                     :ui {:toast nil}})
        dispatched (atom [])
        original-unlock agent-runtime/unlock-agent-trading!
        original-dispatch nxr/dispatch]
    (set! agent-runtime/unlock-agent-trading!
          (fn [_]
            (.then (js/Promise.resolve nil)
                   (fn [_]
                     (swap! store (comp #(assoc-in % [:wallet :agent :status] :ready) meanwhile))
                     unlocked?))))
    (set! nxr/dispatch (fn [_ _ effects] (swap! dispatched into effects)))
    (-> (wallet-adapters/unlock-agent-trading
         nil store {:after-success-actions [[:actions/submit-unlocked-order-request
                                             {:action {:type "order"}}]]})
        (.then (fn [_]
                 {:dispatched @dispatched
                  :toast (get-in @store [:ui :toast :message])}))
        (.finally (fn []
                    (set! agent-runtime/unlock-agent-trading! original-unlock)
                    (set! nxr/dispatch original-dispatch))))))

(defn- select-subaccount
  [state]
  (assoc state :account-context
         {:subaccounts {:selected-address subaccount
                        :rows [{:sub-account-user subaccount :master owner}]}}))

(deftest an-unlock-continues-only-for-the-account-it-was-pressed-for-test
  (async done
    (-> (exchange/in-order
         (fn [meanwhile]
           (.then (after-unlocking! meanwhile true)
                  (fn [{:keys [dispatched toast]}]
                    (is (= [] dispatched))
                    (is (= account-requests/account-changed-message toast)))))
         [select-subaccount
          #(assoc-in % [:wallet :address] other-owner)])
        (.then (fn [_] (after-unlocking! identity true)))
        (.then (fn [{:keys [dispatched]}]
                 (is (= [:actions/submit-unlocked-order-request] (map first dispatched)))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest what-was-pressed-before-a-sleep-does-not-go-out-after-unlocking-test
  (async done
    (let [now-ms platform/now-ms
          clock (atom 1700000000000)
          answered-after! (fn [ms]
                            (after-unlocking! (fn [state] (swap! clock + ms) state) true))]
      (set! platform/now-ms (fn [] @clock))
      (-> (answered-after! time-limit/interrupted-after-ms)
          (.then (fn [{:keys [dispatched]}]
                   (is (= [:actions/submit-unlocked-order-request] (map first dispatched)))))
          (.then (fn [_] (answered-after! (inc time-limit/interrupted-after-ms))))
          (.then (fn [{:keys [dispatched toast]}]
                   (is (= [] dispatched))
                   (is (= time-limit/interrupted-message toast))))
          (.finally (fn [] (set! platform/now-ms now-ms)))
          (.then (fn [_] (done)))
          (.catch (async-support/unexpected-error done))))))

(deftest an-unlock-that-was-replaced-continues-with-nothing-test
  (async done
    (-> (after-unlocking! identity false)
        (.then (fn [{:keys [dispatched toast]}]
                 (is (= [] dispatched))
                 (is (nil? toast))
                 (done)))
        (.catch (async-support/unexpected-error done)))))
