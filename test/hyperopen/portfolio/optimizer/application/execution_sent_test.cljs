(ns hyperopen.portfolio.optimizer.application.execution-sent-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.optimizer.application.execution-refusal :as refusal]
            [hyperopen.portfolio.optimizer.application.execution-sent :as sent]
            [hyperopen.portfolio.optimizer.contracts :as contracts]))

(def ^:private account "0x1111111111111111111111111111111111111111")
(def ^:private other-account "0x2222222222222222222222222222222222222222")

(defn- ledger
  [started-at-ms & rows]
  {:account-address account
   :computed-at-ms 5000
   :started-at-ms started-at-ms
   :rows (vec rows)})

(defn- knowing
  [sent address]
  (assoc-in {:wallet {:address address}} contracts/execution-sent-path sent))

(deftest a-run-counts-when-an-order-may-have-reached-the-exchange-test
  (doseq [[row counts?] [[{:status :submitted} true]
                         [{:status :resting} true]
                         [{:status :failed :submit-outcome :unknown} true]
                         [{:status :skipped :reason :already-filled} true]
                         [{:status :skipped :reason :already-resting} true]
                         [{:status :skipped :reason :outcome-unknown} true]
                         [{:status :failed :submit-outcome :rejected} false]
                         [{:status :failed} false]
                         [{:status :skipped :reason :aborted} false]
                         [{:status :blocked} false]]
          :let [run (ledger 1 {:status :failed} row)]]
    (is (= (when counts? run)
           (sent/ledger-of (knowing (sent/remember nil run) account) 5000))
        (pr-str row)))
  (is (nil? (sent/remember nil (dissoc (ledger 1 {:status :submitted}) :account-address))))
  (is (nil? (sent/remember nil (dissoc (ledger 1 {:status :submitted}) :computed-at-ms)))))

(deftest the-last-run-of-each-recommendation-is-kept-for-each-account-test
  (let [first-run (ledger 1 {:status :submitted})
        resumed (ledger 2 {:status :skipped :reason :already-filled} {:status :submitted})
        others (assoc (ledger 3 {:status :resting}) :account-address other-account)
        later (assoc (ledger 4 {:status :submitted}) :computed-at-ms 6000)
        all (sent/remember-all nil [resumed first-run others later])]
    (is (= resumed (sent/ledger-of (knowing all account) 5000))
        "a run that is loaded late does not replace a newer one")
    (is (= others (sent/ledger-of (knowing all other-account) 5000)))
    (is (= later (sent/ledger-of (knowing all account) 6000)))
    (is (nil? (sent/ledger-of (knowing all account) 7000)))
    (let [without (sent/forget (knowing all account) 5000)]
      (is (nil? (sent/ledger-of (knowing without account) 5000)))
      (is (= later (sent/ledger-of (knowing without account) 6000)))
      (is (= others (sent/ledger-of (knowing without other-account) 5000))))))

(deftest a-plan-of-an-earlier-recommendation-is-refused-test
  (let [state (assoc-in {:wallet {:address account}}
                        (conj contracts/last-successful-run-path :computed-at-ms) 6000)
        plan (fn [computed-at-ms]
               {:computed-at-ms computed-at-ms :account-address account :rows []})]
    (testing "a recommendation that replaced it, or none at all"
      (is (= refusal/replaced-plan-message (refusal/new-orders state {:plan (plan 5000)})))
      (is (= refusal/replaced-plan-message
             (refusal/new-orders {:wallet {:address account}} {:plan (plan 5000)}))))
    (is (nil? (refusal/new-orders state {:plan (plan 6000)})))
    (is (nil? (refusal/new-orders state {:plan (plan nil)})) "a plan that does not say")
    (is (= "Out of date."
           (refusal/new-orders state {:plan (plan 5000) :stale-message "Out of date."})))))
