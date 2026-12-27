(ns hyperopen.wallet.late-approval-test
  "A wallet or a passkey can answer long after it was asked. By then another account may be
  connected, or the same one again."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [nexus.registry :as nxr]
            [hyperopen.api.trading.agent-actions :as agent-actions]
            [hyperopen.api.trading.http :as http]
            [hyperopen.api-wallets.effects :as api-wallets-effects]
            [hyperopen.runtime.action-adapters.wallet :as wallet-adapters]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.press :as press]
            [hyperopen.trading-crypto-modules :as trading-crypto-modules]
            [hyperopen.wallet.agent-runtime :as agent-runtime]
            [hyperopen.wallet.agent-session :as agent-session]
            [hyperopen.wallet.core :as wallet]))

(def ^:private first-owner "0x1111111111111111111111111111111111111111")
(def ^:private second-owner "0x2222222222222222222222222222222222222222")

(defn- approved
  []
  #js {:json (fn [] (js/Promise.resolve #js {:status "ok"}))})

(defn- agent-state
  [store]
  (get-in @store [:wallet :agent]))

(defn- connected-store
  []
  (let [store (atom {:wallet {}})]
    (wallet/set-connected! store first-owner)
    store))

(defn- ask-for-approval!
  "Asks the connected wallet to approve the trading key `agent-address`."
  [store stored agent-address]
  (swap! store assoc-in [:wallet :agent :status] :approving)
  (let [answer (press/answer-later)]
    (assoc answer
           :run (agent-runtime/enable-agent-trading!
                 {:store store
                  :options {:storage-mode :local :local-protection-mode :plain}
                  :create-agent-credentials! (constantly {:private-key (str agent-address "-key")
                                                          :agent-address agent-address})
                  :now-ms-fn (constantly 1700000000000)
                  :default-signature-chain-id-for-environment (constantly "0xa4b1")
                  :build-approve-agent-action (fn [address nonce & _]
                                                {:agentAddress address :nonce nonce})
                  :approve-agent! (fn [& _] (:promise answer))
                  :persist-agent-session-by-mode! (fn [owner _ session]
                                                    (swap! stored conj [owner (:agent-address session)])
                                                    true)}))))

(defn- finish
  [done promise]
  (-> promise
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(def ^:private ways-to-connect-again
  {"another account" (fn [store] (wallet/set-connected! store second-owner))
   "the same account" (fn [store] (wallet/set-connected! store first-owner))
   "after a disconnect" (fn [store]
                          (wallet/set-disconnected! store)
                          (wallet/set-connected! store second-owner))})

(deftest a-late-approval-does-not-pass-for-the-one-that-is-awaited-test
  (async done
    (finish
     done
     (exchange/in-order
      (fn [[way connect-again!]]
        (let [store (connected-store)
              stored (atom [])
              late (ask-for-approval! store stored "0xlate")
              _ (connect-again! store)
              awaited (ask-for-approval! store stored "0xawaited")
              owner (get-in @store [:wallet :address])]
          ((:resolve! late) (approved))
          (-> (:run late)
              (.then (fn [_]
                       (testing way
                         (is (= [] @stored))
                         (is (not= :ready (:status (agent-state store))))
                         (is (nil? (:agent-address (agent-state store)))))
                       ((:resolve! awaited) (approved))
                       (:run awaited)))
              (.then (fn [_]
                       (testing way
                         (is (= [[owner "0xawaited"]] @stored))
                         (is (= :ready (:status (agent-state store))))
                         (is (= "0xawaited" (:agent-address (agent-state store))))))))))
      ways-to-connect-again))))

(deftest an-approval-counts-when-the-same-account-was-reported-again-test
  (async done
    (let [store (connected-store)
          stored (atom [])
          asked (ask-for-approval! store stored "0xasked")]
      (wallet/set-connected! store first-owner)
      (is (= :approving (:status (agent-state store))))
      ((:resolve! asked) (approved))
      (finish
       done
       (.then (:run asked)
              (fn [_]
                (is (= [[first-owner "0xasked"]] @stored))
                (is (= :ready (:status (agent-state store))))))))))

(deftest another-account-is-not-asked-because-the-first-one-was-test
  (doseq [status [:approving :unlocking]
          connect-again! [#(wallet/set-connected! % second-owner)
                          #(do (wallet/set-disconnected! %)
                               (wallet/set-connected! % first-owner))]]
    (let [store (connected-store)]
      (swap! store assoc-in [:wallet :agent :status] status)
      (connect-again! store)
      (is (= :not-ready (:status (agent-state store)))))))

(deftest connecting-again-starts-anew-when-nobody-is-asked-test
  (let [store (connected-store)]
    (swap! store update-in [:wallet :agent] merge {:status :error :error "Rejected in the wallet."})
    (wallet/set-connected! store first-owner)
    (is (= [:not-ready nil] ((juxt :status :error) (agent-state store))))))

(deftest two-presses-on-connect-ask-for-one-approval-test
  (async done
    (let [dispatch! nxr/dispatch
          on-connected (wallet/current-on-connected-handler)
          store (atom {:wallet {}})
          stored (atom [])
          asked (atom [])
          ask! (fn [_ store & _]
                 (swap! asked conj (ask-for-approval! store stored (str "0xkey" (count @asked)))))]
      (set! nxr/dispatch
            (fn [store _ [[action-id]]]
              (is (= :actions/enable-agent-trading action-id))
              (press/press! store
                            {:effects/enable-agent-trading ask!}
                            wallet-adapters/enable-agent-trading-action)))
      (wallet/set-on-connected-handler! wallet-adapters/handle-wallet-connected)
      (wallet/set-provider-override!
       #js {:request (fn [request]
                       (js/Promise.resolve (if (= "eth_requestAccounts" (.-method request))
                                             #js [first-owner]
                                             "0xa4b1")))})
      (finish
       done
       (-> (js/Promise.all #js [(wallet/request-connection! store)
                                (wallet/request-connection! store)])
           (.then (fn [_]
                    (is (= 1 (count @asked)))
                    ((:resolve! (first @asked)) (approved))
                    (:run (first @asked))))
           (.then (fn [_]
                    (is (= [[first-owner "0xkey0"]] @stored))
                    (is (= :ready (:status (agent-state store))))))
           (.finally (fn []
                       (set! nxr/dispatch dispatch!)
                       (wallet/clear-provider-override!)
                       (if on-connected
                         (wallet/set-on-connected-handler! on-connected)
                         (wallet/clear-on-connected-handler!)))))))))

(deftest a-late-rejection-does-not-end-the-approval-that-is-awaited-test
  (async done
    (let [store (connected-store)
          late (ask-for-approval! store (atom []) "0xlate")]
      (wallet/set-connected! store second-owner)
      (ask-for-approval! store (atom []) "0xawaited")
      ((:reject! late) (js/Error. "User rejected the request."))
      (finish
       done
       (.then (:run late)
              (fn [_]
                (is (nil? (:error (agent-state store))))
                (is (not= :error (:status (agent-state store))))))))))

(deftest a-press-that-waits-for-the-signing-code-asks-only-its-own-wallet-test
  (async done
    (let [resolved trading-crypto-modules/resolved-trading-crypto
          load! trading-crypto-modules/load-trading-crypto-module!
          enable! agent-runtime/enable-agent-trading!
          asked (atom [])]
      (set! trading-crypto-modules/resolved-trading-crypto (constantly nil))
      (set! agent-runtime/enable-agent-trading!
            (fn [{:keys [store]}] (swap! asked conj (get-in @store [:wallet :address]))))
      (finish
       done
       (.finally
        (exchange/in-order
         (fn [[label connect-again! end expected]]
           (let [code (press/answer-later)
                 store (connected-store)]
             (reset! asked [])
             (set! trading-crypto-modules/load-trading-crypto-module! (constantly (:promise code)))
             (let [run (wallet-adapters/enable-agent-trading nil store {})]
               (connect-again! store)
               ((get code end) (js/Error. "Failed to load the module."))
               (.then run
                      (fn [_]
                        (testing label
                          (is (= expected
                                 [@asked (some? (:error (agent-state store)))]))))))))
         [["no switch" identity :resolve! [[first-owner] false]]
          ["a switch" #(wallet/set-connected! % second-owner) :resolve! [[] false]]
          ["no switch, no code" identity :reject! [[] true]]
          ["a switch, no code" #(wallet/set-connected! % second-owner) :reject! [[] false]]])
        (fn []
          (set! trading-crypto-modules/resolved-trading-crypto resolved)
          (set! trading-crypto-modules/load-trading-crypto-module! load!)
          (set! agent-runtime/enable-agent-trading! enable!)))))))

(defn- remove-trading-key!
  "Presses \"Remove\" for the trading key of the connected wallet."
  [store]
  (let [answer (press/answer-later)]
    (assoc answer
           :run (api-wallets-effects/api-remove-api-wallet!
                 {:store store
                  :approve-agent-request! (fn [_] (:promise answer))
                  :load-api-wallets! (fn [_] (js/Promise.resolve nil))
                  :clear-agent-session-by-mode! (fn [_ _] nil)
                  :default-agent-state agent-session/default-agent-state
                  :runtime-error-message str}))))

(deftest a-removed-key-does-not-start-the-count-again-test
  (async done
    (let [store (connected-store)
          stored (atom [])
          late (ask-for-approval! store stored "0xlate")
          _ (swap! store assoc-in [:api-wallets-ui :modal :row] {:row-kind :default})
          removal (remove-trading-key! store)]
      ((:resolve! removal) {:status :ok})
      (finish
       done
       (-> (:run removal)
           (.then (fn [_]
                    (is (= :not-ready (:status (agent-state store))))
                    (let [awaited (ask-for-approval! store stored "0xawaited")]
                      ((:resolve! late) (approved))
                      ((:resolve! awaited) (approved))
                      (js/Promise.all #js [(:run late) (:run awaited)]))))
           (.then (fn [_]
                    (is (= [[first-owner "0xawaited"]] @stored)))))))))

(deftest a-key-removed-late-leaves-trading-of-the-account-that-is-connected-now-alone-test
  (async done
    (let [store (connected-store)
          _ (swap! store assoc-in [:api-wallets-ui :modal :row] {:row-kind :default})
          removal (remove-trading-key! store)
          _ (wallet/set-connected! store second-owner)
          enabled (ask-for-approval! store (atom []) "0xsecond")]
      ((:resolve! enabled) (approved))
      (finish
       done
       (-> (:run enabled)
           (.then (fn [_]
                    ((:resolve! removal) {:status :ok})
                    (:run removal)))
           (.then (fn [_]
                    (is (= :ready (:status (agent-state store))))
                    (is (= "0xsecond" (:agent-address (agent-state store)))))))))))

(defn- ask-for-passkey!
  [store cached agent-address]
  (swap! store assoc-in [:wallet :agent :status] :unlocking)
  (let [answer (press/answer-later)]
    (assoc answer
           :run (agent-runtime/unlock-agent-trading!
                 {:store store
                  :load-passkey-session-metadata (constantly {:agent-address agent-address
                                                              :credential-id "credential"
                                                              :prf-salt "salt"})
                  :unlock-locked-session! (fn [_] (:promise answer))
                  :cache-unlocked-session! (fn [owner session]
                                             (swap! cached conj [owner (:agent-address session)]))}))))

(deftest a-passkey-counts-when-the-same-account-was-reported-again-test
  (async done
    (let [store (atom {:wallet {:agent {:storage-mode :local :local-protection-mode :passkey}}})
          cached (atom [])
          _ (wallet/set-connected! store first-owner)
          asked (ask-for-passkey! store cached "0xfirst")]
      (wallet/set-connected! store first-owner)
      ((:resolve! asked) {:agent-address "0xfirst"})
      (finish
       done
       (.then (:run asked)
              (fn [unlocked?]
                (is (true? unlocked?))
                (is (= [[first-owner "0xfirst"]] @cached))
                (is (= :ready (:status (agent-state store))))))))))

(deftest a-late-passkey-does-not-unlock-the-account-that-is-connected-now-test
  (async done
    (let [store (atom {:wallet {:agent {:storage-mode :local :local-protection-mode :passkey}}})
          cached (atom [])
          _ (wallet/set-connected! store first-owner)
          late (ask-for-passkey! store cached "0xfirst")
          _ (wallet/set-connected! store second-owner)
          awaited (ask-for-passkey! store cached "0xsecond")]
      ((:resolve! late) {:agent-address "0xfirst"})
      (finish
       done
       (-> (:run late)
           (.then (fn [unlocked?]
                    (is (false? unlocked?))
                    (is (= [] @cached))
                    (is (not= :ready (:status (agent-state store))))
                    ((:resolve! awaited) {:agent-address "0xsecond"})
                    (:run awaited)))
           (.then (fn [unlocked?]
                    (is (true? unlocked?))
                    (is (= [[second-owner "0xsecond"]] @cached))
                    (is (= "0xsecond" (:agent-address (agent-state store)))))))))))

(deftest a-key-that-the-exchange-does-not-know-does-not-start-the-count-again-test
  (async done
    (let [fetch-user-role! http/fetch-user-role!
          clear-session! agent-session/clear-persisted-agent-session!]
      (set! http/fetch-user-role! (fn [_] (js/Promise.resolve {:role "missing"})))
      (set! agent-session/clear-persisted-agent-session! (fn [& _] true))
      (finish
       done
       (.finally
        (exchange/with-exchange
         {:script [:unknown-api-wallet]}
         (fn [{:keys [store]}]
           (let [stored (atom [])
                 late (ask-for-approval! store stored "0xlate")]
             (-> (agent-actions/schedule-cancel! store exchange/owner-address nil)
                 (.then (fn [_]
                          (is (= :error (:status (agent-state store))))
                          (let [awaited (ask-for-approval! store stored "0xawaited")]
                            ((:resolve! late) (approved))
                            ((:resolve! awaited) (approved))
                            (js/Promise.all #js [(:run late) (:run awaited)]))))
                 (.then (fn [_]
                          (is (= [[exchange/owner-address "0xawaited"]] @stored))))))))
        (fn []
          (set! http/fetch-user-role! fetch-user-role!)
          (set! agent-session/clear-persisted-agent-session! clear-session!)))))))
