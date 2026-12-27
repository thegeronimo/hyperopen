(ns hyperopen.portfolio.optimizer.application.execution-sent
  "Remembers which recommendations each account has sent, and what became of the orders.
  The orders of a recommendation are planned once. After that the Execution tab shows
  their run, until a new calculation replaces the recommendation or the run is
  discarded."
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.portfolio.optimizer.application.execution-recovery :as execution-recovery]
            [hyperopen.portfolio.optimizer.contracts :as contracts]))

(defn- may-have-acted?
  [{:keys [status submit-outcome] :as row}]
  (or (contains? #{:submitted :resting} status)
      (= :unknown submit-outcome)
      (execution-recovery/settled-earlier? row)))

(defn- newer?
  [ledger known]
  (>= (or (:started-at-ms ledger) 0)
      (or (:started-at-ms known) 0)))

(defn remember
  "Notes `ledger` as the last run of its recommendation, when any of its orders may have
  reached the exchange."
  [sent {:keys [account-address computed-at-ms rows] :as ledger}]
  (if (and (some? account-address)
           (some? computed-at-ms)
           (some may-have-acted? rows)
           (newer? ledger (get-in sent [account-address computed-at-ms])))
    (assoc-in sent [account-address computed-at-ms] ledger)
    sent))

(defn remember-all
  "`sent` with the `ledgers` that a saved scenario kept."
  [sent ledgers]
  (reduce remember sent ledgers))

(defn ledger-of
  "The last run in which the traded account sent the recommendation that was calculated
  at `computed-at-ms`, or nil."
  [state computed-at-ms]
  (get-in state (conj contracts/execution-sent-path
                      (account-context/active-trading-account-address state)
                      computed-at-ms)))

(defn forget
  "What is remembered without the runs of that recommendation."
  [state computed-at-ms]
  (update (get-in state contracts/execution-sent-path)
          (account-context/active-trading-account-address state)
          dissoc
          computed-at-ms))
