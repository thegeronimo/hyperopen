(ns hyperopen.api.projections.user-abstraction-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.api.projections.user-abstraction :as user-abstraction]))

(deftest user-abstraction-projection-ignores-stale-address-updates-test
  (let [snapshot {:mode :unified
                  :abstraction-raw "unifiedAccount"}
        owner-state {:wallet {:address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}
                     :account {:mode :classic}}
        owner-match (user-abstraction/apply-user-abstraction-snapshot owner-state
                                                                      "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                                                                      snapshot)
        owner-stale (user-abstraction/apply-user-abstraction-snapshot owner-state
                                                                      "0xdddddddddddddddddddddddddddddddddddddddd"
                                                                      snapshot)
        spectate-state {:wallet {:address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}
                        :account-context {:spectate-mode {:active? true
                                                          :address "0xdddddddddddddddddddddddddddddddddddddddd"}}
                        :account {:mode :classic}}
        spectate-match (user-abstraction/apply-user-abstraction-snapshot spectate-state
                                                                         "0xdddddddddddddddddddddddddddddddddddddddd"
                                                                         snapshot)
        spectate-stale (user-abstraction/apply-user-abstraction-snapshot spectate-state
                                                                         "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                                                                         snapshot)]
    (is (= snapshot (:account owner-match)))
    (is (= {:mode :classic} (:account owner-stale)))
    (is (= snapshot (:account spectate-match)))
    (is (= {:mode :classic} (:account spectate-stale)))))

(deftest user-abstraction-projection-uses-trader-route-before-owner-or-spectate-test
  (let [owner "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        spectate "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        trader "0xcccccccccccccccccccccccccccccccccccccccc"
        snapshot {:mode :unified
                  :abstraction-raw "unifiedAccount"}
        state {:wallet {:address owner}
               :router {:path (str "/portfolio/trader/" trader)}
               :account-context {:spectate-mode {:active? true
                                                 :address spectate}}
               :account {:mode :classic}}
        owner-request (user-abstraction/apply-user-abstraction-snapshot state owner snapshot)
        spectate-request (user-abstraction/apply-user-abstraction-snapshot state spectate snapshot)
        trader-request (user-abstraction/apply-user-abstraction-snapshot state trader snapshot)]
    (is (= {:mode :classic} (:account owner-request)))
    (is (= {:mode :classic} (:account spectate-request)))
    (is (= snapshot (:account trader-request)))))

(deftest a-failed-read-is-kept-for-the-shown-account-until-the-next-answer-test
  (let [owner "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        other "0xdddddddddddddddddddddddddddddddddddddddd"
        state {:wallet {:address owner}
               :account {:mode :classic :abstraction-raw nil}}
        fail #(user-abstraction/apply-user-abstraction-error % %2 (js/Error. "offline"))
        snapshot {:mode :unified :abstraction-raw "unifiedAccount"}]
    (is (= {:mode :classic :abstraction-raw nil :error "Error: offline"}
           (:account (fail state owner))))
    (is (= state (fail state other)))
    (is (= snapshot (:account (user-abstraction/apply-user-abstraction-snapshot
                               (fail state owner) owner snapshot))))))
