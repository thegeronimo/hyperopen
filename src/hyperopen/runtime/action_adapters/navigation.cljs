(ns hyperopen.runtime.action-adapters.navigation
  (:require [hyperopen.account-tab-modules :as account-tab-modules]
            [hyperopen.account.spectate-mode-links :as spectate-mode-links]
            [hyperopen.api-wallets.actions :as api-wallets-actions]
            [hyperopen.borrow-lend.actions :as borrow-lend-actions]
            [hyperopen.funding-comparison.actions :as funding-comparison-actions]
            [hyperopen.leaderboard.actions :as leaderboard-actions]
            [hyperopen.portfolio.actions :as portfolio-actions]
            [hyperopen.portfolio.optimizer.actions.draft-persistence :as optimizer-draft-persistence]
            [hyperopen.portfolio.optimizer.actions.route :as optimizer-route-actions]
            [hyperopen.portfolio.routes :as portfolio-routes]
            [hyperopen.portfolio.vault-scope-load :as vault-scope-load]
            [hyperopen.referrals.actions :as referrals-actions]
            [hyperopen.route-modules :as route-modules]
            [hyperopen.router :as router]
            [hyperopen.staking.actions :as staking-actions]
            [hyperopen.startup.route-refresh :as route-refresh]
            [hyperopen.strategies.actions :as strategies-actions]
            [hyperopen.subaccounts.actions :as subaccounts-actions]
            [hyperopen.surface-modules :as surface-modules]
            [hyperopen.trade-modules :as trade-modules]
            [hyperopen.trading-indicators-modules :as trading-indicators-modules]
            [hyperopen.vaults.actions :as vault-actions]))

(def ^:private projection-effect-ids
  #{:effects/save
    :effects/save-many})

(def ^:private shareable-route-query-effect-id
  :effects/replace-shareable-route-query)

(defn- projection-effect?
  [effect]
  (contains? projection-effect-ids (first effect)))

(defn- split-projection-effects
  [effects]
  (let [effects* (vec (or effects []))]
    {:projection-effects (into [] (filter projection-effect? effects*))
     :follow-up-effects (into [] (remove projection-effect? effects*))}))

(defn- entering-portfolio-route?
  [state normalized-path]
  (let [current-route (router/normalize-path (get-in state [:router :path]))]
    (and (portfolio-routes/portfolio-route? normalized-path)
         (not (portfolio-routes/portfolio-optimize-route? normalized-path))
         (not (portfolio-routes/portfolio-route? current-route)))))

(defn- portfolio-route-effects
  [state normalized-path]
  (if (entering-portfolio-route? state normalized-path)
    (into (->> (portfolio-actions/select-portfolio-chart-tab
                state
                (get-in state [:portfolio-ui :chart-tab]))
               (remove #(= shareable-route-query-effect-id (first %)))
               vec)
          (vault-scope-load/load-effects
           (assoc-in state [:router :path] normalized-path)
           (portfolio-actions/normalize-summary-scope
            (get-in state [:portfolio-ui :summary-scope]))
           (portfolio-actions/normalize-portfolio-account-info-tab
            (get-in state [:portfolio-ui :account-info-tab]))))
    []))

(defn- navigation-browser-path
  [state normalized-path]
  (spectate-mode-links/internal-route-href state normalized-path))

(defn- trade-chart-module-effect
  [state normalized-path]
  (when (and (router/trade-route? normalized-path)
             (not (trade-modules/trade-chart-ready? state))
             (not (trade-modules/trade-chart-loading? state)))
    [:effects/load-trade-chart-module]))

(defn- trading-indicators-module-effect
  [state normalized-path]
  (when (and (router/trade-route? normalized-path)
             (seq (get-in state [:chart-options :active-indicators]))
             (not (trading-indicators-modules/trading-indicators-ready? state))
             (not (trading-indicators-modules/trading-indicators-loading? state)))
    [:effects/load-trading-indicators-module]))

(defn- account-surfaces-module-effect
  [state normalized-path]
  (when (and (router/trade-route? normalized-path)
             (not (surface-modules/surface-ready? state :account-surfaces))
             (not (surface-modules/surface-loading? state :account-surfaces)))
    [:effects/load-surface-module :account-surfaces]))

(defn- account-tab-module-effect
  [state normalized-path]
  (account-tab-modules/route-tab-module-effect state normalized-path))

(defn- route-loader-effects
  [state normalized-path]
  (into []
        (concat (leaderboard-actions/load-leaderboard-route state normalized-path)
                (optimizer-route-actions/load-portfolio-optimizer-route state normalized-path)
                (optimizer-draft-persistence/restore-or-preseed-portfolio-optimizer-draft
                 state normalized-path)
                (vault-actions/load-vault-route state normalized-path)
                (funding-comparison-actions/load-funding-comparison-route state normalized-path)
                (staking-actions/load-staking-route state normalized-path)
                (strategies-actions/load-strategies-route state normalized-path)
                (borrow-lend-actions/load-borrow-lend-route state normalized-path)
                (referrals-actions/load-referrals-route state normalized-path)
                (api-wallets-actions/load-api-wallet-route state normalized-path)
                (subaccounts-actions/load-subaccounts-route state normalized-path))))

(defn- route-projection-and-follow-up-effects
  [state normalized-path]
  (split-projection-effects
   (into []
         (concat (portfolio-route-effects state normalized-path)
                 (route-loader-effects state normalized-path)))))

(defn- deferred-route-effects
  [state normalized-path]
  (let [module-effect (when-let [_module-id (route-modules/route-module-id normalized-path)]
                        [:effects/load-route-module normalized-path])
        trade-chart-effect (trade-chart-module-effect state normalized-path)
        trading-indicators-effect (trading-indicators-module-effect state normalized-path)
        account-surfaces-effect (account-surfaces-module-effect state normalized-path)
        account-tab-effect (account-tab-module-effect state normalized-path)]
    (cond-> []
      module-effect (conj module-effect)
      trade-chart-effect (conj trade-chart-effect)
      trading-indicators-effect (conj trading-indicators-effect)
      account-surfaces-effect (conj account-surfaces-effect)
      account-tab-effect (conj account-tab-effect))))

(defn- market-catalog-effect
  "The full market list, when the next page names markets the startup list does
   not have and the page's own load does not already ask for it."
  [state normalized-path follow-up-effects]
  (when (and (route-refresh/spot-catalog-markets-needed? state normalized-path)
             (not-any? #(= :effects/fetch-asset-selector-markets (first %))
                       follow-up-effects))
    [:effects/fetch-asset-selector-markets {:phase :full}]))

(defn- browser-navigation-effect
  [browser-path replace?]
  (if replace?
    [:effects/replace-state browser-path]
    [:effects/push-state browser-path]))

(defn navigate
  [state path & [opts]]
  (let [normalized-path (router/normalize-path path)
        browser-path (navigation-browser-path state normalized-path)
        replace? (boolean (:replace? opts))
        {:keys [projection-effects follow-up-effects]}
        (route-projection-and-follow-up-effects state normalized-path)
        market-catalog (market-catalog-effect state normalized-path follow-up-effects)]
    (into [[:effects/save [:router :path] normalized-path]]
          (concat projection-effects
                  [(browser-navigation-effect browser-path replace?)]
                  (deferred-route-effects state normalized-path)
                  follow-up-effects
                  (when market-catalog [market-catalog])))))

(defn load-vault-route-action
  [state path]
  (vault-actions/load-vault-route state path))

(defn load-funding-comparison-route-action
  [state path]
  (funding-comparison-actions/load-funding-comparison-route state path))

(defn load-staking-route-action
  [state path]
  (staking-actions/load-staking-route state path))

(defn load-referrals-route-action
  [state path]
  (referrals-actions/load-referrals-route state path))

(defn load-api-wallet-route-action
  [state path]
  (api-wallets-actions/load-api-wallet-route state path))

(defn load-subaccounts-route-action
  [state path]
  (subaccounts-actions/load-subaccounts-route state path))
