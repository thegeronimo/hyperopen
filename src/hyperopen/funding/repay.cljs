(ns hyperopen.funding.repay
  "Borrow repay, the one funding submit dispatched from outside the funding
  modal (the Balances tab). It stays in :main with its effect so a repay
  click never waits on the lazy :funding_modal module."
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.funding.submit-outcome :as submit-outcome]))

(defn submit-funding-repay
  "Repays a Hyperliquid spot/portfolio-margin borrow for `token` (the spot token
   index of the borrowed asset, e.g. USDH). Emits the heavy submit effect with a
   fully-built `borrowLend` repay action; `amount` is nil to repay the maximum
   (the lesser of the outstanding borrow and available balance). The effect
   resolves the owner/subaccount routing from state."
  [_state token]
  [[:effects/api-submit-funding-repay
    {:action {:type "borrowLend"
              :operation "repay"
              :token token
              :amount nil}}]])

(defn refresh-after-funding-submit!
  [store dispatch! address]
  (when (and (fn? dispatch!)
             (string? address))
    (dispatch! store nil [[:actions/load-user-data address]])))

(defn api-submit-funding-repay!
  "Submits a `borrowLend` repay L1 action. The action map is pre-built by the
   `submit-funding-repay` action; here we resolve the signing owner and, when a
   subaccount is selected, route the action to it via `:vault-address`. An error while
   the outcome is shown is not taken for a failed repayment."
  [{:keys [store
           request
           dispatch!
           submit-borrow-lend!
           exchange-response-error
           runtime-error-message
           show-toast!]
    :or {submit-borrow-lend! trading-api/submit-borrow-lend!
         show-toast! (fn [_store _kind _message] nil)}}]
  (let [spectate-mode-message (account-context/mutations-blocked-message @store)
        address (get-in @store [:wallet :address])
        vault-address (account-context/exchange-vault-address @store)
        refresh-address (or (account-context/effective-account-address @store) address)
        action (:action request)
        options (cond-> {}
                  vault-address (assoc :vault-address vault-address))]
    (cond
      (seq spectate-mode-message)
      (show-toast! store :error spectate-mode-message)

      (nil? address)
      (show-toast! store :error "Connect your wallet before repaying.")

      :else
      (.then (submit-borrow-lend! store address action options)
             (fn [resp]
               (if (= "ok" (:status resp))
                 (do
                   (show-toast! store :success "Repay submitted.")
                   (refresh-after-funding-submit! store dispatch! refresh-address)
                   account-requests/carried-out)
                 (let [error-text (str/trim (str (exchange-response-error resp)))
                       message (str "Repay failed: "
                                    (if (seq error-text) error-text "Unknown exchange error"))]
                   (show-toast! store :error (submit-outcome/lasting-toast message))
                   nil)))
             (fn [err]
               (show-toast! store
                            :error
                            (submit-outcome/lasting-toast
                             (submit-outcome/error-sentence "Repay failed: "
                                                            (runtime-error-message err)
                                                            err)))
               (when (account-requests/outcome-unknown? err)
                 (refresh-after-funding-submit! store dispatch! refresh-address)
                 account-requests/carried-out))))))
