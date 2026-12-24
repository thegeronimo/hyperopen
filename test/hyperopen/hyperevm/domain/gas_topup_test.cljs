(ns hyperopen.hyperevm.domain.gas-topup-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.hyperevm.domain.gas-topup :as gas-topup]))

(def ^:private owner "0xAbCdEf0000000000000000000000000000000001")
(def ^:private owner* "0xabcdef0000000000000000000000000000000001")
(def ^:private other "0x2222222222222222222222222222222222222222")

(def ^:private sent {:status :sent})

(defn- read-at
  "`owner` holds `wei` on HyperEVM, as read at `at-ms`."
  [state wei at-ms]
  (update-in state [:hyperevm :balances :by-address owner*] merge
             {:native-wei wei :loaded-at-ms at-ms}))

(defn- topped-up
  "A top-up was pressed while `owner` held `wei`, and ended at `at-ms`."
  [wei at-ms]
  (let [state (read-at {} wei (- at-ms 5000))]
    (gas-topup/remember state owner sent (gas-topup/held-wei state owner) at-ms)))

(deftest a-top-up-is-awaited-until-the-balance-shows-it-test
  (let [state (topped-up "9000000000000000000" 1000000)]
    (is (= sent (gas-topup/awaited state owner)))
    (is (= sent (gas-topup/awaited state owner*)) "however the address is written")
    (is (nil? (gas-topup/awaited state other)) "it belongs to one wallet")
    (testing "a read that shows the same or less says nothing yet"
      (is (= sent (gas-topup/awaited (read-at state "9000000000000000000" 1059999) owner)))
      (is (= sent (gas-topup/awaited (read-at state "8999999999999999999" 1059999) owner))))
    (testing "it arrived"
      (is (nil? (gas-topup/awaited (read-at state "9050000000000000000" 1001000) owner)))
      (is (nil? (gas-topup/awaited (read-at state "10000000000000000000" 1001000) owner))
          "compared as numbers, not as text"))
    (testing "a read as late as that would show it"
      (is (nil? (gas-topup/awaited (read-at state "0" 1060000) owner))))))

(deftest a-top-up-without-a-balance-from-before-is-awaited-for-its-time-test
  (let [state (gas-topup/remember {} owner sent (gas-topup/held-wei {} owner) 1000000)]
    (is (= sent (gas-topup/awaited state owner)))
    (is (= sent (gas-topup/awaited (read-at state "50000000000000000" 1001000) owner))
        "nobody knows whether this includes it")
    (is (nil? (gas-topup/awaited (read-at state "50000000000000000" 1060000) owner)))))

(deftest which-top-ups-may-be-on-their-way-test
  (is (gas-topup/under-way? {:status :submitting}))
  (is (gas-topup/under-way? {:status :sent}))
  (is (gas-topup/under-way? {:status :failed :maybe-sent? true}))
  (is (not (gas-topup/under-way? {:status :failed})))
  (is (not (gas-topup/under-way? nil))))
