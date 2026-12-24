(ns hyperopen.funding.domain.wallet-error-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.funding.domain.wallet-error :as wallet-error]))

(defn- of-its-own-class
  [code message]
  (js* "new (class WalletError { constructor(c, m) { this.code = c; this.message = m; } })(~{}, ~{})"
       code message))

(deftest a-rejection-by-the-user-is-known-whatever-the-wallet-rejects-with-test
  (doseq [err [#js {:code 4001 :message "No"}
               #js {:message "MetaMask Tx Signature: User denied transaction signature."}
               (js/Error. "User rejected the request.")
               (ex-info "No" {:code 4001})
               (of-its-own-class 4001 "No")
               "user rejected"]]
    (is (wallet-error/rejected-by-user? err)))
  (doseq [err [#js {:code -32603 :message "Internal JSON-RPC error."}
               (js/Error. "timeout")
               (of-its-own-class 4900 "Disconnected")
               #js {}
               "rejected"
               nil]]
    (is (not (wallet-error/rejected-by-user? err)))))

(deftest a-wallet-that-turned-a-request-down-sent-nothing-test
  (doseq [err [#js {:code 4001 :message "No"}
               #js {:code 4100 :message "Not authorized"}
               (of-its-own-class 4200 "Not supported")
               #js {:code -32601 :message "No such method"}
               (ex-info "Invalid parameters" {:code -32602})
               "User denied transaction signature"]]
    (is (wallet-error/turned-down? err)))
  (doseq [err [#js {:code -32603 :message "Internal JSON-RPC error."}
               #js {:code -32000 :message "already known"}
               (of-its-own-class 4900 "Disconnected")
               (js/Error. "timeout")
               nil]]
    (is (not (wallet-error/turned-down? err)))))

(deftest the-wallets-own-words-make-one-sentence-test
  (is (= "Your wallet reported a problem: Internal JSON-RPC error."
         (wallet-error/problem-sentence #js {:message " Internal JSON-RPC error. "})
         (wallet-error/problem-sentence "Internal JSON-RPC error")))
  (is (= "Your wallet reported a problem."
         (wallet-error/problem-sentence #js {})
         (wallet-error/problem-sentence nil))))
