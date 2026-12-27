(ns hyperopen.borrow-lend.account
  "Read-only selectors joining app state with the borrow/lend model: which
  account Earn shows, token metadata, the user's positions and health, and the
  maximum amount for each modal operation. Pure functions of app state."
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.borrow-lend.model :as model]
            [hyperopen.domain.trading.core :as trading-core]
            [hyperopen.utils.parse :as parse-utils]))

(def ^:private default-wei-decimals 8)

(def ^:private lending-token-names
  "The lending tokens by spot token index, for the time before spotMeta loads."
  {0 "USDC" 150 "HYPE" 197 "UBTC" 268 "USDT0" 360 "USDH"})

(defn- finite? [x] (and (number? x) (js/isFinite x)))

(defn- num
  [value]
  (let [n (cond (number? value) value
                (string? value) (js/Number value)
                :else js/NaN)]
    (when (js/isFinite n) n)))

(defn token-index
  [value]
  (let [n (num value)]
    (when (and n (>= n 0) (== n (js/Math.floor n)))
      (int n))))

(defn account-address
  "Earn follows the effective account: the spectated or viewed trader, else the
  selected subaccount, else the connected wallet. Submits target the same
  account through `:vault-address`."
  [state]
  (account-context/effective-account-address state))

(defn request-under-way?
  "True while the open dialog, or one that was closed since, waits for its answer."
  [state]
  (or (true? (get-in state [:borrow-lend-ui :modal :submitting?]))
      (account-requests/under-way? state :borrow-lend)))

(defn portfolio-margin?
  [state]
  (trading-core/portfolio-margin-abstraction? (get-in state [:account :abstraction-raw])))

(defn account-mode
  [state]
  (cond (portfolio-margin? state) :portfolio-margin
        (= :unified (get-in state [:account :mode])) :unified
        :else :standard))

(defn token-meta
  [state token]
  (some (fn [t]
          (when (= token (token-index (or (:index t) (get t "index"))))
            t))
        (get-in state [:spot :meta :tokens])))

(defn token-symbol
  [state token]
  (or (some-> (token-meta state token) (as-> t (or (:name t) (get t "name"))))
      (get lending-token-names token)
      (str "Token " token)))

(defn- wei-decimals
  [state token]
  (or (some-> (token-meta state token) (as-> t (or (:weiDecimals t) (get t "weiDecimals"))) num int)
      default-wei-decimals))

(defn reserves
  [state]
  (or (get-in state [:borrow-lend :reserves]) []))

(defn reserves-by-token
  [state]
  (into {} (map (juxt :token identity)) (reserves state)))

(defn user-state-current?
  "The stored user state belongs to the account Earn currently shows."
  [state]
  (let [address (account-context/normalize-address (account-address state))]
    (and (some? address)
         (= address (get-in state [:borrow-lend :user-address])))))

(defn positions
  [state]
  (if (user-state-current? state)
    (or (get-in state [:borrow-lend :user-state :positions]) [])
    []))

(defn position
  [state token]
  (some #(when (= token (:token %)) %) (positions state)))

(defn health
  "Current health plus per-collateral liquidation prices."
  [state]
  (let [by-token (reserves-by-token state)
        ps (positions state)
        collateral (model/collateral-rows ps by-token)
        debt (model/borrowed-usd ps by-token)]
    (assoc (model/health collateral debt)
           :collateral collateral
           :liquidation-prices (model/liquidation-prices collateral debt))))

(defn net-earn-usd
  "The account's lending value for account totals: supplied plus collateral,
  minus borrowed, at oracle prices. Supplying moves funds out of the spot
  balance and a borrow lands in it, so a total that sums spot must add this.
  0 with no account shown. nil while unknown: the stored lending state is
  another account's, still loading, failed to load, or has a leg without an
  oracle price. Unknown is never zero, so a total never silently omits it."
  [state]
  (cond
    (nil? (account-context/normalize-address (account-address state))) 0
    (not (user-state-current? state)) nil
    :else (let [supplied (get-in state [:borrow-lend :total-supplied-usd])
                borrowed (get-in state [:borrow-lend :total-borrowed-usd])]
            (when (and (finite? supplied) (finite? borrowed))
              (- supplied borrowed)))))

(defn spot-available
  "Free spot balance of `token` (total minus hold) for the active account."
  [state token]
  (some (fn [row]
          (when (= token (token-index (or (:token row) (get row "token"))))
            (let [total (num (or (:total row) (get row "total")))
                  hold (or (num (or (:hold row) (get row "hold"))) 0)]
              (when (finite? total) (max 0 (- total hold))))))
        (get-in state [:spot :clearinghouse-state :balances])))

(defn modal-max-amount
  "Upper bound for the amount field, in token units, or nil if unknown."
  [state kind token]
  (let [reserve (get (reserves-by-token state) token)
        {:keys [supplied borrowed]} (position state token)
        px (:oracle-px reserve)]
    (case kind
      :supply (spot-available state token)
      :withdraw (when (and (finite? supplied) reserve)
                  (let [ltv (:ltv reserve)
                        pool-cap (min supplied (or (:available reserve) supplied))]
                    (if (and (finite? ltv) (pos? ltv) (finite? px) (pos? px))
                      (let [{:keys [available-to-borrow-usd borrowed-usd debt-unknown?]} (health state)]
                        (cond
                          debt-unknown? nil
                          (pos? borrowed-usd) (min pool-cap (/ available-to-borrow-usd (* px ltv)))
                          :else pool-cap))
                      pool-cap)))
      :repay (when (finite? borrowed)
               (if-let [free (spot-available state token)] (min borrowed free) borrowed))
      :borrow (let [{:keys [available-to-borrow-usd]} (health state)]
                (when (and (finite? px) (pos? px) (finite? available-to-borrow-usd))
                  (min (/ available-to-borrow-usd px)
                       (or (:available reserve) js/Infinity))))
      nil)))

(defn unknown-max-message
  "Why a borrow or withdraw is refused while its limit cannot be computed, or
  nil when it can. An unpriced debt would otherwise read as no debt, with the
  whole borrow limit and every unit of collateral on offer."
  [state kind token]
  (when (contains? #{:borrow :withdraw} kind)
    (cond
      (:debt-unknown? (health state))
      "Prices for your borrowed tokens are still loading. Try again in a moment."

      (and (= :withdraw kind) (nil? (get (reserves-by-token state) token)))
      "Market data for this token is still loading. Try again in a moment.")))

(defn over-max-message
  "Why an amount above the modal maximum is refused, per operation."
  [kind]
  (case kind
    :borrow "That is more than you can borrow against your collateral."
    :repay "That is more than you owe."
    :withdraw "That is more than you have supplied."
    "That is more than your available balance."))

(defn- trim-decimal
  [s]
  (if (str/includes? s ".")
    (-> s (str/replace #"0+$" "") (str/replace #"\.$" ""))
    s))

(defn format-amount-input
  "Amount rounded down to the token's wire precision, as an input string."
  [state token amount]
  (if (finite? amount)
    (let [d (min 8 (wei-decimals state token))
          factor (js/Math.pow 10 d)]
      (trim-decimal (.toFixed (/ (js/Math.floor (* amount factor)) factor) d)))
    ""))

(defn wire-amount
  "The decimal string the exchange expects for a typed amount, or nil."
  [state token amount-input]
  (when-let [n (parse-utils/parse-localized-decimal amount-input (get-in state [:ui :locale]))]
    (when (pos? n)
      (format-amount-input state token n))))
