(ns hyperopen.startup.route-refresh
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.api-wallets.actions :as api-wallets-actions]
            [hyperopen.borrow-lend.actions :as borrow-lend-actions]
            [hyperopen.funding-comparison.actions :as funding-comparison-actions]
            [hyperopen.leaderboard.actions :as leaderboard-actions]
            [hyperopen.portfolio.actions :as portfolio-actions]
            [hyperopen.portfolio.routes :as portfolio-routes]
            [hyperopen.portfolio.vault-scope-load :as vault-scope-load]
            [hyperopen.referrals.actions :as referrals-actions]
            [hyperopen.router :as router]
            [hyperopen.staking.actions :as staking-actions]
            [hyperopen.strategies.actions :as strategies-actions]
            [hyperopen.subaccounts.actions :as subaccounts-actions]
            [hyperopen.vaults.infrastructure.routes :as vault-routes]))

(defn current-route-path
  [state]
  (router/normalize-path (or (get-in state [:router :path])
                             "/trade")))

(defn spot-catalog-route?
  "Routes that render spot instruments whose readable names or wire token ids
   only resolve from the full, spot-inclusive asset-selector market catalog.

   Trade and portfolio qualify because the account-info panel (open orders /
   positions / balances / trade history) lists spot coins that would otherwise
   render as raw provider symbols like `@230` instead of USDH.

   Sub-accounts qualifies for a different reason: the Send Tokens dialog must
   name a spot token on the wire as `NAME:0x<hash>`, and spotMeta is the only
   source that joins a balance row's numeric token index to that id. Without it
   every non-USDC token in the dropdown renders as \"unavailable\" and cannot be
   sent.

   Earn qualifies because lending pools are keyed by spot token index, and only
   spotMeta turns index 268 into USDT0."
  [route]
  (or (router/trade-route? route)
      (portfolio-routes/portfolio-route? route)
      (subaccounts-actions/subaccounts-route? route)
      (borrow-lend-actions/earn-route? route)))

(defn- resolved-default-bootstrap-perp?
  [state]
  (let [active-asset (:active-asset state)
        active-market (:active-market state)
        market-key (:key active-market)
        catalog-market (get-in state [:asset-selector :market-by-key market-key])]
    (and (= :bootstrap (get-in state [:asset-selector :phase]))
         (string? active-asset)
         (= (str "perp:" active-asset) market-key)
         (= :perp (:market-type catalog-market))
         (= active-asset (:coin catalog-market))
         (nil? (:dex catalog-market))
         (not (str/includes? active-asset ":")))))

(defn- default-bootstrap-trade?
  [state route]
  (and (router/trade-route? route)
       (resolved-default-bootstrap-perp? state)))

(defn- guest-default-bootstrap-trade?
  [state route]
  (and (default-bootstrap-trade? state route)
       (nil? (get-in state [:asset-selector :error]))
       (nil? (account-context/owner-address state))
       (not (account-context/spectate-mode-active? state))
       (not= :asset-selector (get-in state [:asset-selector :visible-dropdown]))
       (not (seq (get-in state [:asset-selector :favorites])))
       (not= :earn (get-in state [:account-info :selected-tab]))))

(defn- spot-catalog-missing?
  [state route]
  (and (spot-catalog-route? route)
       (nil? (get-in state [:spot :meta]))
       (not (get-in state [:asset-selector :loading?]))))

(defn spot-catalog-markets-needed?
  "True when `route` needs the full (spot-inclusive) catalog but its spot
   metadata has not loaded.

   Gated on `[:spot :meta]` — the data actually needed — rather than on
   `[:asset-selector :phase]`. `begin-asset-selector-load` advances the phase to
   `:full` *before* the request is issued and `apply-asset-selector-error` never
   rolls it back, so a rejected load (an `/info` rate limit on spotMeta, say)
   would otherwise latch the phase at `:full` and make every later demand path a
   permanent no-op for the rest of the page's life.

   `:loading?` is set in the same synchronous `swap!` as the phase, so it still
   dedupes the route-change bucket against the post-render idle bucket, while
   leaving a failed load retryable on the next route change."
  [state route]
  (and (spot-catalog-missing? state route)
       (not (guest-default-bootstrap-trade? state route))))

(defn current-page-needs-spot-catalog?
  [state]
  (spot-catalog-markets-needed? state (current-route-path state)))

(defn- account-change-needs-spot-catalog?
  "True when an account arrives on a page that still lacks the full catalog.
   At startup a restored wallet arrives before the startup list has loaded or
   failed, and the check that follows that list covers it."
  [state route]
  (and (spot-catalog-missing? state route)
       (not (portfolio-routes/portfolio-optimize-route? route))
       (or (default-bootstrap-trade? state route)
           (some? (get-in state [:asset-selector :loaded-phase]))
           (some? (get-in state [:asset-selector :error])))))

(defn current-route-refresh-effects
  [state new-address]
  (let [route (current-route-path state)]
    (cond-> (into []
                  (concat
                   (cond
                     (leaderboard-actions/leaderboard-route? route)
                     [[:actions/load-leaderboard-route route]]

                     (vault-routes/vault-route? route)
                     [[:actions/load-vault-route route]]

                     (funding-comparison-actions/funding-comparison-route? route)
                     [[:actions/load-funding-comparison-route route]]

                     (staking-actions/staking-route? route)
                     [[:actions/load-staking-route route]]

                     (strategies-actions/strategies-route? route)
                     [[:actions/load-strategies-route route]]

                     (borrow-lend-actions/earn-route? route)
                     [[:actions/load-borrow-lend-route route]]

                     (referrals-actions/referrals-route? route)
                     [[:actions/load-referrals-route route]]

                     (api-wallets-actions/api-wallet-route? route)
                     [[:actions/load-api-wallet-route route]]

                     (subaccounts-actions/subaccounts-route? route)
                     [[:actions/load-subaccounts-route route]]

                     (portfolio-routes/portfolio-optimize-route? route)
                     [[:actions/load-portfolio-optimizer-route route]]

                     :else [])
                   (when (and (portfolio-routes/portfolio-route? route)
                              (seq (portfolio-actions/selected-portfolio-vault-benchmark-addresses state)))
                     [[:actions/load-vault-route route]])
                   (when (and (portfolio-routes/portfolio-route? route)
                              (seq (borrow-lend-actions/load-borrow-lend-route state route)))
                     [[:actions/load-borrow-lend-route route]])
                   (when (and (router/trade-route? route)
                              (= :earn (get-in state [:account-info :selected-tab])))
                     [[:actions/load-borrow-lend]])))
      (and (portfolio-routes/portfolio-route? route)
           (not (portfolio-routes/portfolio-optimize-route? route)))
      (into (vault-scope-load/load-effects
             state
             (portfolio-actions/normalize-summary-scope
              (get-in state [:portfolio-ui :summary-scope]))
             (portfolio-actions/normalize-portfolio-account-info-tab
              (get-in state [:portfolio-ui :account-info-tab]))))

      (and new-address
           (portfolio-routes/portfolio-route? route)
           (not (portfolio-routes/portfolio-optimize-route? route)))
      (conj [:actions/select-portfolio-chart-tab
             (get-in state [:portfolio-ui :chart-tab])])

      (and new-address
           (account-change-needs-spot-catalog? state route))
      (conj [:effects/fetch-asset-selector-markets {:phase :full}])

      (and new-address
           (not (subaccounts-actions/subaccounts-route? route)))
      (conj [:effects/api-load-subaccounts]))))
