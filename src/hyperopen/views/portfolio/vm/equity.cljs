(ns hyperopen.views.portfolio.vm.equity
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.borrow-lend.account :as bl-account]
            [hyperopen.staking.account-scope :as account-scope]
            [hyperopen.staking.unstaking :as unstaking]
            [hyperopen.vaults.application.user-equity :as user-equity]
            [hyperopen.views.account-info.projections :as projections]))

(defn- optional-number
  [value]
  (projections/parse-optional-num value))

(defn- number-or-zero
  [value]
  (if-let [n (optional-number value)]
    n
    0))

(defn top-up-abstraction-enabled?
  [state]
  (= :unified (get-in state [:account :mode])))

(defn earn-balance
  [state]
  (bl-account/net-earn-usd state))

(defn vault-equity-status
  [state]
  (user-equity/vault-equity-status state))

(defn vault-equity
  "Total vault equity in USD; 0 with no account shown, nil while unknown.
  `[:webdata2 :totalVaultEquity]` is not a source: webData2 is gone and that
  key is never written."
  [state]
  (let [{:keys [status usd]} (vault-equity-status state)]
    (case status
      :ready usd
      :none 0
      nil)))

(defn perp-account-equity
  [state metrics]
  (or (optional-number (get-in state [:webdata2 :clearinghouseState :marginSummary :accountValue]))
      (optional-number (get-in state [:webdata2 :clearinghouseState :crossMarginSummary :accountValue]))
      (optional-number (:cross-account-value metrics))
      (optional-number (:perps-value metrics))
      0))

(defn spot-account-equity
  [metrics]
  (number-or-zero (:spot-equity metrics)))

(defn- sum-optional-numbers
  [values]
  (let [numbers (keep optional-number values)]
    (when (seq numbers)
      (reduce + numbers))))

(defn- delegator-summary-total-hype
  [summary]
  (when (map? summary)
    (sum-optional-numbers [(:delegated summary)
                           (:undelegated summary)
                           (:total-pending-withdrawal summary)])))

(defn- delegations-total-hype
  [delegations]
  (when (sequential? delegations)
    (sum-optional-numbers (map :amount delegations))))

(defn staking-account-hype
  "Sums whatever staking totals are currently loaded. Says nothing about WHICH
  account they belong to — prefer `verified-staking-account-hype` for anything
  user-facing."
  [state]
  (or (optional-number (get-in state [:staking :total-hype]))
      (optional-number (get-in state [:staking :total]))
      (delegator-summary-total-hype
       (get-in state [:staking :delegator-summary]))
      (delegations-total-hype
       (get-in state [:staking :delegations]))
      0))

(defn verified-staking-account-hype
  "Total staking-system HYPE for `address`, or nil when unverifiable."
  ([state]
   (verified-staking-account-hype state (account-context/effective-account-address state)))
  ([state address]
   (when (account-scope/delegator-summary-describes? state address)
     (staking-account-hype state))))

(defn verified-staking-unstaking-hype
  "The portion of `verified-staking-account-hype` stuck in the 7-day queue, or
  nil when unverifiable or when nothing is in flight."
  ([state]
   (verified-staking-unstaking-hype state (account-context/effective-account-address state)))
  ([state address]
   (when (account-scope/delegator-summary-describes? state address)
     (let [amount (:amount (unstaking/pending-unstake state))]
       (when (and (number? amount) (pos? amount))
         amount)))))

(defn staking-value-usd
  [_state _staking-hype]
  0)

(defn- account-type-known?
  "An account whose type could not be read counts as classic."
  [state]
  (or (some? (get-in state [:account :abstraction-raw]))
      (some? (get-in state [:account :error]))))

(defn- perps-state-known-or-unused?
  "The total of a unified account with USDC comes from its spot balances alone."
  [state]
  (or (map? (get-in state [:webdata2 :clearinghouseState]))
      (and (top-up-abstraction-enabled? state)
           (boolean (some #(= "USDC" (:coin %))
                          (get-in state [:spot :clearinghouse-state :balances]))))))

(defn total-equity-ready?
  "False while the shown account's type, or a balance its total adds up, is
  still on its way."
  [state]
  (or (nil? (account-context/effective-account-address state))
      (and (account-type-known? state)
           (map? (get-in state [:spot :clearinghouse-state]))
           (perps-state-known-or-unused? state))))

(defn compute-total-equity
  "nil while vault equity, or a classic account's lending value, is unknown: a
  total that silently leaves either out reads as a loss."
  [{:keys [top-up-enabled?
           vault-equity
           spot-equity
           staking-value-usd
           perp-equity
           earn-equity]}]
  (when-let [vault-equity (optional-number vault-equity)]
    (let [base-total (+ vault-equity
                        (number-or-zero spot-equity)
                        (number-or-zero staking-value-usd))]
      (if top-up-enabled?
        base-total
        (when-let [earn-equity (optional-number earn-equity)]
          (+ base-total
             (number-or-zero perp-equity)
             earn-equity))))))
