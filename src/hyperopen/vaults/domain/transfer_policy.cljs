(ns hyperopen.vaults.domain.transfer-policy
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.funding.domain.availability :as funding-availability]
            [hyperopen.utils.parse :as parse-utils]
            [hyperopen.vaults.domain.identity :as identity]))

(def default-vault-transfer-mode
  :deposit)

(def ^:private vault-usdc-micros-scale
  1000000)

(def hlp-vault-address
  "0xdfc24b077bc1425ad1dea75bcb6f8158e10df303")

(defn deposit-lockup-days
  "Days a new deposit is locked before it can be withdrawn: 4 for HLP, 1 for
  every other vault."
  [vault-address vault-name]
  (if (or (= hlp-vault-address (some-> vault-address str str/lower-case))
          (= "hyperliquidity provider (hlp)" (some-> vault-name str str/trim str/lower-case)))
    4
    1))

(def ^:private vault-transfer-modes
  #{:deposit :withdraw})

(defn normalize-vault-transfer-mode
  [value]
  (let [mode (cond
               (keyword? value) value
               (string? value) (some-> value str/trim str/lower-case keyword)
               :else nil)]
    (if (contains? vault-transfer-modes mode)
      mode
      default-vault-transfer-mode)))

(defn parse-usdc-micros
  ([value]
   (parse-usdc-micros value nil))
  ([value locale]
   (let [text (parse-utils/normalize-localized-decimal-input value locale)]
     (when-let [[_ int-part frac-part frac-only]
                (and (seq text)
                     (re-matches #"^(?:(\d+)(?:\.(\d*))?|\.(\d+))$" text))]
       (let [whole (or (parse-utils/parse-int-value int-part) 0)
             fraction-source (or frac-part frac-only "")
             fraction-padded (subs (str fraction-source "000000") 0 6)
             fraction (parse-utils/parse-int-value fraction-padded)
             whole-micros (* whole vault-usdc-micros-scale)
             micros (+ whole-micros fraction)]
         (when (and (number? micros)
                    (<= micros js/Number.MAX_SAFE_INTEGER))
           micros))))))

(defn deposit-available-usdc
  "USDC the active account can deposit into a vault, or nil when the account
   mode or its balance has not loaded yet."
  [state]
  (case (get-in state [:account :mode])
    :unified (funding-availability/spot-usdc-available state)
    :classic (some funding-availability/clearinghouse-withdrawable
                   (funding-availability/clearinghouse-state-candidates state))
    nil))

(defn- usdc->micros
  [value]
  (js/Math.floor (/ (js/Math.round (* value 1000000000)) 1000)))

(defn floor-to-usdc-cents
  "Largest whole-cent USDC amount that never exceeds the deposit cap used by
  vault-transfer-preview."
  [value]
  (/ (js/Math.floor (/ (usdc->micros (max 0 value)) 10000)) 100))

(defn- deposit-shortfall-message
  [state amount-micros]
  (let [spot-usdc (funding-availability/spot-usdc-available state)]
    (if (and (= :classic (get-in state [:account :mode]))
             (number? spot-usdc)
             (>= (usdc->micros spot-usdc) amount-micros))
      "Vault deposits use your perps USDC. Transfer USDC from spot to perps first."
      "Amount exceeds your available USDC.")))

(defn vault-transfer-deposit-allowed?
  [state vault-address]
  (let [vault-address* (identity/normalize-vault-address vault-address)
        allow-deposits? (true? (get-in state [:vaults :details-by-address vault-address* :allow-deposits?]))
        wallet-address (identity/vault-wallet-address state)
        leader-address (identity/vault-leader-address state vault-address*)
        leader? (and (string? wallet-address)
                     (= wallet-address leader-address))
        liquidator-vault? (= "liquidator"
                             (some-> (identity/vault-entity-name state vault-address*)
                                     str/lower-case
                                     str/trim))]
    (and (string? vault-address*)
         (not liquidator-vault?)
         (or leader? allow-deposits?))))

(defn vault-transfer-preview
  ([state modal]
   (vault-transfer-preview {} state modal))
  ([{:keys [route-vault-address-fn]} state modal]
   (let [modal* (if (map? modal) modal {})
         route-vault-address (when (fn? route-vault-address-fn)
                               (some-> (route-vault-address-fn state)
                                       identity/normalize-vault-address))
         vault-address (or (identity/normalize-vault-address (:vault-address modal*))
                           route-vault-address)
         mode (normalize-vault-transfer-mode (:mode modal*))
         withdraw-all? (and (= mode :withdraw)
                            (true? (:withdraw-all? modal*)))
         amount-input (or (:amount-input modal*) "")
         locale (get-in state [:ui :locale])
         amount-micros (if withdraw-all?
                         0
                         (parse-usdc-micros amount-input locale))
         deposit-allowed? (vault-transfer-deposit-allowed? state vault-address)
         deposit-available (when (= mode :deposit)
                             (deposit-available-usdc state))
         main-account-only-message (account-context/main-account-only-message state :vault-transfer)]
     (cond
       (some? main-account-only-message)
       {:ok? false
        :display-message main-account-only-message}

       (nil? vault-address)
       {:ok? false
        :display-message "Invalid vault address."}

       (and (= mode :deposit)
            (not deposit-allowed?))
       {:ok? false
        :display-message "Deposits are disabled for this vault."}

       (and (not withdraw-all?)
            (or (nil? amount-micros)
                (<= amount-micros 0)))
       {:ok? false
        :display-message "Enter an amount greater than 0."}

       (and (number? deposit-available)
            (> amount-micros (usdc->micros (max 0 deposit-available))))
       {:ok? false
        :display-message (deposit-shortfall-message state amount-micros)}

       :else
       {:ok? true
        :mode mode
        :vault-address vault-address
        :display-message nil
        :request {:vault-address vault-address
                  :action {:type "vaultTransfer"
                           :vaultAddress vault-address
                           :isDeposit (= mode :deposit)
                           :usd amount-micros}}}))))
