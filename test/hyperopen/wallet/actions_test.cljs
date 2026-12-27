(ns hyperopen.wallet.actions-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.core-bootstrap.test-support.effect-extractors :as effect-extractors]
            [hyperopen.wallet.actions :as wallet-actions]))

(def ^:private enable-agent-trading-heavy-effect-ids
  #{:effects/enable-agent-trading})

(deftest connect-and-disconnect-wallet-actions-emit-effects-test
  (is (= [[:effects/connect-wallet]]
         (wallet-actions/connect-wallet-action {})))
  (is (= [[:effects/connect-wallet "legacy:coinbase"]]
         (wallet-actions/connect-wallet-action {} "legacy:coinbase")))
  (is (= [[:effects/disconnect-wallet]]
         (wallet-actions/disconnect-wallet-action {}))))

(deftest close-agent-recovery-modal-action-clears-open-flag-test
  (is (= [[:effects/save [:wallet :agent :recovery-modal-open?] false]]
         (wallet-actions/close-agent-recovery-modal-action {}))))

(deftest enable-agent-trading-action-emits-approving-before-effect-test
  (let [state {:wallet {:connected? true
                        :address "0xabc"
                        :agent {:storage-mode :session
                                :local-protection-mode :plain}}}
        effects (wallet-actions/enable-agent-trading-action state identity identity)
        immediate (first effects)
        io-effect (second effects)]
    (is (= :effects/save-many (first immediate)))
    (is (= [[:wallet :agent :status] :approving]
           (-> immediate second first)))
    (is (= [[:wallet :agent :error] nil]
           (-> immediate second second)))
    (is (effect-extractors/projection-before-heavy? effects enable-agent-trading-heavy-effect-ids))
    (is (effect-extractors/phase-order-valid? effects enable-agent-trading-heavy-effect-ids))
    (is (empty? (effect-extractors/duplicate-heavy-effect-ids effects enable-agent-trading-heavy-effect-ids)))
    (is (= [:effects/enable-agent-trading {:storage-mode :session
                                           :local-protection-mode :plain}]
           io-effect))))

(deftest enable-agent-trading-action-errors-when-wallet-not-connected-test
  (let [state {:wallet {:connected? false
                        :address nil
                        :agent {:storage-mode :session
                                :local-protection-mode :plain}}}
        effects (wallet-actions/enable-agent-trading-action state identity identity)
        immediate (first effects)]
    (is (= :effects/save-many (first immediate)))
    (is (= [[:wallet :agent :status] :error]
           (-> immediate second first)))
    (is (= [[:wallet :agent :error] "Connect your wallet before enabling trading."]
           (-> immediate second second)))))

(deftest a-second-press-does-not-ask-the-wallet-again-test
  (let [state {:wallet {:connected? true
                        :address "0xabc"
                        :agent {:status :approving}}}]
    (is (= [] (wallet-actions/enable-agent-trading-action state identity identity)))
    (doseq [status [:not-ready :error :locked :ready]]
      (is (= [:effects/enable-agent-trading {:storage-mode nil :local-protection-mode nil}]
             (second (wallet-actions/enable-agent-trading-action
                      (assoc-in state [:wallet :agent :status] status) identity identity)))
          status))))

(deftest a-second-press-does-not-ask-for-the-passkey-again-test
  (let [state {:wallet {:connected? true
                        :address "0xabc"
                        :agent {:status :unlocking}}}
        payload {:after-success-actions [[:actions/submit-unlocked-order-request {}]]}]
    (is (= [] (wallet-actions/unlock-agent-trading-action state)))
    (is (= [:effects/unlock-agent-trading payload]
           (second (wallet-actions/unlock-agent-trading-action state payload)))
        "What is to follow the unlocking is not dropped.")
    (is (= [:effects/unlock-agent-trading]
           (second (wallet-actions/unlock-agent-trading-action
                    (assoc-in state [:wallet :agent :status] :locked)))))))

(deftest set-agent-storage-mode-action-emits-effect-only-on-change-test
  (let [state {:wallet {:agent {:storage-mode :session}}}]
    (is (= [[:effects/set-agent-storage-mode :local]]
           (wallet-actions/set-agent-storage-mode-action state :local identity)))
    (is (= []
           (wallet-actions/set-agent-storage-mode-action state :session identity)))))

(deftest unlock-agent-trading-action-emits-unlocking-projection-before-effect-test
  (let [state {:wallet {:connected? true
                        :address "0xabc"
                        :agent {:status :locked}}}
        effects (wallet-actions/unlock-agent-trading-action state)
        immediate (first effects)
        io-effect (second effects)]
    (is (= :effects/save-many (first immediate)))
    (is (= [[:wallet :agent :status] :unlocking]
           (-> immediate second first)))
    (is (= [[:wallet :agent :error] nil]
           (-> immediate second second)))
    (is (= [:effects/unlock-agent-trading]
           io-effect))))

(deftest unlock-agent-trading-action-forwards-after-success-actions-test
  (let [state {:wallet {:connected? true
                        :address "0xabc"
                        :agent {:status :locked}}}
        payload {:after-success-actions [[:actions/submit-unlocked-order-request
                                          {:action {:type "order"}}]]}]
    (is (= [[:effects/save-many [[[:wallet :agent :status] :unlocking]
                                 [[:wallet :agent :error] nil]]]
            [:effects/unlock-agent-trading payload]]
           (wallet-actions/unlock-agent-trading-action state payload)))))

(deftest copy-wallet-address-action-emits-address-payload-test
  (is (= [[:effects/copy-wallet-address "0xabc"]]
         (wallet-actions/copy-wallet-address-action {:wallet {:address "0xabc"}})))
  (is (= [[:effects/copy-wallet-address nil]]
         (wallet-actions/copy-wallet-address-action {:wallet {:address nil}}))))

(deftest actions-accept-plain-js-normalizers-test
  (let [normalize-js (js/Function. "value"
                                   "return (value === 'SESSION') ? 'session-js' : 'local-js';")
        normalize-protection-js (js/Function. "value"
                                              "return (value === 'PASSKEY') ? 'passkey-js' : 'plain-js';")
        connected-state {:wallet {:connected? true
                                  :address "0xabc"
                                  :agent {:storage-mode "SESSION"
                                          :local-protection-mode "PASSKEY"}}}
        storage-state {:wallet {:agent {:storage-mode "SESSION"}}}]
    (is (= [[:effects/save-many [[[:wallet :agent :status] :approving]
                                 [[:wallet :agent :error] nil]]]
            [:effects/enable-agent-trading {:storage-mode "session-js"
                                            :local-protection-mode "passkey-js"}]]
           (wallet-actions/enable-agent-trading-action connected-state
                                                       normalize-js
                                                       normalize-protection-js)))
    (is (= [[:effects/set-agent-storage-mode "local-js"]]
           (wallet-actions/set-agent-storage-mode-action storage-state "LOCAL" normalize-js)))
    (is (= []
           (wallet-actions/set-agent-storage-mode-action storage-state "SESSION" normalize-js)))))
