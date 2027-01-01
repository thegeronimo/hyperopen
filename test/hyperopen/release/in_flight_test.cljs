(ns hyperopen.release.in-flight-test
  (:require [cljs.test :refer-macros [are deftest]]
            [hyperopen.release.in-flight :as in-flight]))

(deftest what-is-being-sent-is-noticed-test
  (are [state] (true? (in-flight/sending? state))
    {:account-requests {[:order "0x1" nil "BTC"] {:token 1 :since-ms 5}}}
    {:order-form-runtime {:submitting? true}}
    {:funding-ui {:modal {:submitting? true}}}
    {:api-wallets-ui {:modal {:submitting? true}}}
    {:account-context {:subaccounts {:transfer-submitting? true}}}
    {:staking-ui {:submitting {:deposit? false :withdraw? true}}}
    {:orders {:pending-cancel-oids #{12}}}
    {:wallet {:agent {:status :approving}}}
    {:hyperevm {:in-flight {"0x1" {:status :running}}}}
    {:vol-range {:execution {:busy {[:refresh "g1"] true [:place] true}}}}
    {:vol-range {:execution {:busy {[:cancel "g1"] true}}}}))

(deftest what-is-over-or-only-reads-is-not-sending-test
  (are [state] (false? (in-flight/sending? state))
    {}
    {:account-requests {[:order "0x1" nil "BTC"] {:token 1 :answered-at-ms 5 :carried-out? true}}}
    {:account-requests {[:order "0x1" nil "BTC"] {:token 1 :unconfirmed? true}}}
    {:staking-ui {:submitting {:deposit? false}}}
    {:orders {:pending-cancel-oids #{}}}
    {:wallet {:agent {:status :ready}}}
    {:hyperevm {:in-flight {"0x1" {:status :pending} "0x2" {:status :unconfirmed}}}}
    {:vol-range {:execution {:busy {[:resync] true
                                    [:sync] true
                                    [:reconcile-open] true
                                    [:refresh "g1"] true
                                    [:repair-preview "g1"] true}}}}))
