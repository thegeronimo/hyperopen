(ns hyperopen.views.header.nav
  (:require [clojure.string :as str]
            [hyperopen.api-wallets.actions :as api-wallets-actions]
            [hyperopen.funding-comparison.actions :as funding-comparison-actions]
            [hyperopen.portfolio.routes :as portfolio-routes]
            [hyperopen.referrals.actions :as referrals-actions]
            [hyperopen.router :as router]
            [hyperopen.strategies.actions :as strategies-actions]
            [hyperopen.subaccounts.actions :as subaccounts-actions]))

(def ^:private funding-route
  "/funding-comparison")

(defn- exact-or-child-route?
  [path route-prefix]
  (let [path* (router/normalize-path path)
        route-prefix* (router/normalize-path route-prefix)]
    (or (= path* route-prefix*)
        (str/starts-with? path* (str route-prefix* "/")))))

(def ^:private header-nav-items
  [{:id :trade
    :label "Trade"
    :route "/trade"
    :placements #{:desktop :mobile-primary}
    :active-fn router/trade-route?}
   {:id :portfolio
    :label "Portfolio"
    :route "/portfolio"
    :placements #{:desktop :mobile-primary}
    :active-fn #(and (exact-or-child-route? % "/portfolio")
                     (not (portfolio-routes/portfolio-optimize-route? %)))}
   {:id :optimize
    :label "Optimize"
    :flagship? true
    :route (portfolio-routes/portfolio-optimize-path)
    :placements #{:desktop :mobile-secondary}
    :active-fn portfolio-routes/portfolio-optimize-route?}
   {:id :strategies
    :label "Strategies"
    :route strategies-actions/canonical-route
    :placements #{:desktop :mobile-secondary}
    :active-fn strategies-actions/strategies-route?}
   {:id :funding
    :label "Funding"
    :route funding-route
    :placements #{:desktop :mobile-primary}
    :active-fn funding-comparison-actions/funding-comparison-route?}
   {:id :vaults
    :label "Vaults"
    :route "/vaults"
    :placements #{:desktop :mobile-primary}
    :active-fn #(exact-or-child-route? % "/vaults")}
   {:id :earn
    :label "Earn"
    :route "/earn"
    :placements #{:desktop :mobile-secondary}
    :active-fn #(exact-or-child-route? % "/earn")}
   {:id :staking
    :label "Staking"
    :route "/staking"
    :placements #{:desktop :mobile-secondary}
    :active-fn #(exact-or-child-route? % "/staking")}
   {:id :referrals
    :label "Referrals"
    :route referrals-actions/canonical-route
    :placements #{:desktop :mobile-secondary}
    :active-fn referrals-actions/referrals-route?}
   {:id :leaderboard
    :label "Leaderboard"
    :route "/leaderboard"
    :placements #{:desktop :mobile-secondary}
    :active-fn #(exact-or-child-route? % "/leaderboard")}
   {:id :api
    :label "API"
    :route api-wallets-actions/canonical-route
    :placements #{:more}
    :active-fn api-wallets-actions/api-wallet-route?}
   {:id :subaccounts
    :label "Sub-Accounts"
    :route subaccounts-actions/canonical-route
    :placements #{:more}
    :active-fn subaccounts-actions/subaccounts-route?}])

(def ^:private shown-from-by-voice
  {:default {:strategies 1024
             :funding 1280
             :vaults 1280
             :earn 1280
             :staking 1280
             :referrals 1360
             :leaderboard 1440}
   :degen {:portfolio 1024
           :optimize 1280
           :strategies 1360
           :funding 1680
           :vaults 1680
           :earn 1920
           :staking 1920
           :referrals 2240
           :leaderboard 2240}})

(defn shown-from
  "Smallest window width at which the header row has room for a nav item,
   given the length of the voice's labels. Below it the item is listed in
   the More menu. nil when the item is in the row at every desktop width."
  [voice item-id]
  (get-in shown-from-by-voice [voice item-id]))

(defn- present-item
  [current-route item]
  (let [{:keys [active-fn id] :as item*} item]
    (cond-> (assoc item*
                   :active? (boolean (when (fn? active-fn)
                                       (active-fn current-route))))
      (contains? (:placements item*) :mobile-primary)
      (assoc :mobile-data-role (str "mobile-header-menu-link-" (name id)))

      (contains? (:placements item*) :mobile-secondary)
      (assoc :mobile-data-role (str "mobile-header-menu-link-" (name id)))

      (some (:placements item*) [:desktop :more])
      (assoc :more-data-role (str "header-more-link-" (name id))))))

(defn items-for-placement
  [current-route placement]
  (->> header-nav-items
       (filter #(contains? (:placements %) placement))
       (mapv #(present-item current-route %))))
