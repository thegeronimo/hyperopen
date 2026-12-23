(ns hyperopen.startup.route-refresh-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.startup.route-refresh :as route-refresh]))

(deftest current-route-path-defaults-to-trade-when-route-is-missing-test
  (is (= "/trade"
         (route-refresh/current-route-path {}))))

(deftest current-route-refresh-effects-target-route-and-global-account-state-test
  (testing "trade route refreshes global subaccount header state"
    (is (= [[:effects/api-load-subaccounts]]
           (route-refresh/current-route-refresh-effects
            {:router {:path "/trade"}}
            "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))))
  (testing "leaderboard route refreshes only leaderboard"
    (is (= [[:actions/load-leaderboard-route "/leaderboard"]
            [:effects/api-load-subaccounts]]
           (route-refresh/current-route-refresh-effects
            {:router {:path "/leaderboard"}}
            "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))))
  (testing "vault detail route refreshes only vaults"
    (is (= [[:actions/load-vault-route "/vaults/0xabc"]
            [:effects/api-load-subaccounts]]
           (route-refresh/current-route-refresh-effects
            {:router {:path "/vaults/0xabc"}}
            "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))))
  (testing "funding comparison route refreshes only funding comparison"
    (is (= [[:actions/load-funding-comparison-route "/funding-comparison"]
            [:effects/api-load-subaccounts]]
           (route-refresh/current-route-refresh-effects
            {:router {:path "/funding-comparison"}}
            "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))))
  (testing "staking route refreshes only staking"
    (is (= [[:actions/load-staking-route "/staking"]
            [:effects/api-load-subaccounts]]
           (route-refresh/current-route-refresh-effects
            {:router {:path "/staking"}}
            "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))))
  (testing "strategies route loads only strategies"
    (is (= [[:actions/load-strategies-route "/strategies/weekend-reversal"]
            [:effects/api-load-subaccounts]]
           (route-refresh/current-route-refresh-effects
            {:router {:path "/strategies/weekend-reversal"}}
            "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))))
  (testing "referrals route refreshes only referrals"
    (is (= [[:actions/load-referrals-route "/join/ABC123"]
            [:effects/api-load-subaccounts]]
           (route-refresh/current-route-refresh-effects
            {:router {:path "/join/ABC123"}}
            "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))))
  (testing "api route refreshes only api wallets"
    (is (= [[:actions/load-api-wallet-route "/api"]
            [:effects/api-load-subaccounts]]
           (route-refresh/current-route-refresh-effects
            {:router {:path "/api"}}
            "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))))
  (testing "subaccounts route refreshes only subaccounts"
    (is (= [[:actions/load-subaccounts-route "/subAccounts"]]
           (route-refresh/current-route-refresh-effects
            {:router {:path "/subAccounts"}}
            "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))))
  (testing "optimizer scenario route refreshes only optimizer scenario state"
    (is (= [[:actions/load-portfolio-optimizer-route "/portfolio/optimize/scn_route"]
            [:effects/api-load-subaccounts]]
           (route-refresh/current-route-refresh-effects
            {:router {:path "/portfolio/optimize/scn_route"}}
            "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")))))

(deftest current-route-refresh-effects-preserve-portfolio-chart-bootstrap-test
  (let [address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"]
    (is (= [[:actions/load-borrow-lend-route "/portfolio"]
            [:actions/select-portfolio-chart-tab :returns]
            [:effects/api-load-subaccounts]]
           (route-refresh/current-route-refresh-effects
            {:router {:path "/portfolio"}
             :portfolio-ui {:chart-tab :returns}}
            address)))
    (is (= [[:actions/load-borrow-lend-route "/portfolio/trader/0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"]
            [:actions/select-portfolio-chart-tab :returns]
            [:effects/api-load-subaccounts]]
           (route-refresh/current-route-refresh-effects
            {:router {:path "/portfolio/trader/0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}
             :portfolio-ui {:chart-tab :returns}}
            address)))
    (is (= [[:actions/load-borrow-lend-route "/portfolio"]]
           (route-refresh/current-route-refresh-effects
            {:router {:path "/portfolio"}
             :portfolio-ui {:chart-tab :returns}}
            nil)))
    (is (= [[:actions/load-portfolio-optimizer-route "/portfolio/optimize/scn_01"]]
           (route-refresh/current-route-refresh-effects
            {:router {:path "/portfolio/optimize/scn_01"}
             :portfolio-ui {:chart-tab :returns}}
            nil)))))

(deftest spot-catalog-route?-test
  (testing "routes that render spot instruments need the spot-inclusive catalog"
    (is (true? (boolean (route-refresh/spot-catalog-route? "/trade"))))
    (is (true? (boolean (route-refresh/spot-catalog-route? "/portfolio"))))
    (is (true? (boolean (route-refresh/spot-catalog-route?
                         "/portfolio/trader/0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")))))
  (testing "sub-accounts needs it for Send Tokens wire token ids"
    (is (true? (boolean (route-refresh/spot-catalog-route? "/subAccounts")))))
  (testing "routes that render no spot instruments do not"
    (is (not (route-refresh/spot-catalog-route? "/leaderboard")))
    (is (not (route-refresh/spot-catalog-route? "/vaults/0xabc")))
    (is (not (route-refresh/spot-catalog-route? "/staking")))))

(deftest spot-catalog-markets-needed?-test
  (testing "spot-catalog routes need the full catalog while spot meta is missing"
    (is (true? (route-refresh/spot-catalog-markets-needed? {} "/trade")))
    (is (true? (route-refresh/spot-catalog-markets-needed? {} "/portfolio")))
    (is (true? (route-refresh/spot-catalog-markets-needed?
                {}
                "/portfolio/trader/0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")))
    (is (true? (route-refresh/spot-catalog-markets-needed? {} "/subAccounts"))))
  (testing "no-op once spot metadata has loaded"
    (is (false? (route-refresh/spot-catalog-markets-needed?
                 {:spot {:meta {:tokens []}}} "/trade")))
    (is (false? (route-refresh/spot-catalog-markets-needed?
                 {:spot {:meta {:tokens []}}} "/subAccounts"))))
  (testing "no-op while a catalog load is already in flight"
    (is (false? (route-refresh/spot-catalog-markets-needed?
                 {:asset-selector {:loading? true}} "/trade")))
    (is (false? (route-refresh/spot-catalog-markets-needed?
                 {:asset-selector {:loading? true}} "/subAccounts"))))
  (testing "a failed load stays retryable instead of latching off"
    (is (true? (route-refresh/spot-catalog-markets-needed?
                {:asset-selector {:phase :full :loading? false}
                 :spot {:meta nil}}
                "/subAccounts")))
    (is (true? (route-refresh/spot-catalog-markets-needed?
                {:asset-selector {:phase :full :loading? false}
                 :spot {:meta nil}}
                "/trade"))))
  (testing "routes without spot instruments never request the full catalog from here"
    (is (false? (route-refresh/spot-catalog-markets-needed? {} "/leaderboard")))
    (is (false? (route-refresh/spot-catalog-markets-needed? {} "/staking")))))

(defn- bootstrap-trade-state
  [coin]
  (let [market {:key (str "perp:" coin)
                :coin coin
                :market-type :perp}]
    {:router {:path "/trade"}
     :active-asset coin
     :active-market market
     :asset-selector {:phase :bootstrap
                      :loading? false
                      :market-by-key {(:key market) market}}}))

(deftest spot-catalog-demand-defers-resolved-default-trade-market-until-a-real-demand-test
  (testing "a guest's resolved default-venue market has enough bootstrap data"
    (doseq [coin ["BTC" "ETH" "GMX"]]
      (is (false? (route-refresh/spot-catalog-markets-needed?
                   (bootstrap-trade-state coin)
                   "/trade"))
          coin)))
  (testing "opening the selector or an account context asks for all named markets"
    (is (true? (route-refresh/spot-catalog-markets-needed?
                (assoc-in (bootstrap-trade-state "BTC")
                          [:asset-selector :visible-dropdown]
                          :asset-selector)
                "/trade")))
    (is (true? (route-refresh/spot-catalog-markets-needed?
                (assoc (bootstrap-trade-state "BTC")
                       :wallet {:connected? true
                                :address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
                "/trade")))
    (is (true? (route-refresh/spot-catalog-markets-needed?
                (assoc-in (bootstrap-trade-state "BTC")
                          [:account-context :spectate-mode]
                          {:active? true :address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"})
                "/trade"))))
  (testing "restored named-market intent cannot remain on the default-only catalog"
    (is (true? (route-refresh/spot-catalog-markets-needed?
                (bootstrap-trade-state "xyz:HO")
                "/trade")))
    (is (true? (route-refresh/spot-catalog-markets-needed?
                (assoc-in (bootstrap-trade-state "BTC")
                          [:asset-selector :favorites]
                          #{"perp:xyz:HO"})
                "/trade")))))

(deftest current-route-refresh-effects-loads-the-full-catalog-on-a-connected-guest-trade-route-test
  (let [effects (route-refresh/current-route-refresh-effects
                 (bootstrap-trade-state "BTC")
                 "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        full-catalog-effect [:effects/fetch-asset-selector-markets {:phase :full}]]
    (is (= 1 (count (filter #{full-catalog-effect} effects))))
    (is (some #{[:effects/api-load-subaccounts]} effects))))

(deftest connecting-off-trade-asks-for-the-markets-the-startup-list-lacks-test
  (let [address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        full-catalog-effect [:effects/fetch-asset-selector-markets {:phase :full}]
        startup-list-on (fn [path]
                          (-> (bootstrap-trade-state "BTC")
                              (assoc-in [:router :path] path)
                              (assoc-in [:asset-selector :loaded-phase] :bootstrap)))
        requests (fn [state]
                   (count (filter #{full-catalog-effect}
                                  (route-refresh/current-route-refresh-effects state address))))]
    (doseq [path ["/trade" "/earn" "/portfolio" "/subAccounts" (str "/portfolio/trader/" address)]]
      (testing path
        (is (= 1 (requests (startup-list-on path))))
        (is (zero? (requests (assoc-in (startup-list-on path) [:asset-selector :loading?] true)))
            "one is already on its way")
        (is (zero? (requests (assoc-in (startup-list-on path) [:spot :meta] {:tokens []})))
            "the full list is already here")))
    (testing "the optimizer's own route load asks for it"
      (is (zero? (requests (startup-list-on "/portfolio/optimize/new")))))
    (testing "pages that name no spot token or stock do not ask"
      (is (zero? (requests (startup-list-on "/leaderboard")))))
    (testing "a wallet restored at startup waits for the startup list, whose own check follows"
      (is (zero? (requests (update (startup-list-on "/earn") :asset-selector dissoc :loaded-phase)))))
    (testing "a startup list that failed is not waited for"
      (is (= 1 (requests (-> (startup-list-on "/earn")
                             (update :asset-selector dissoc :loaded-phase)
                             (assoc-in [:asset-selector :error] "429"))))))))

(deftest current-route-refresh-effects-loads-portfolio-vault-benchmark-support-test
  (let [address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        benchmark-address "0xdfc24b077bc1425ad1dea75bcb6f8158e10df303"
        state {:router {:path "/portfolio"}
               :portfolio-ui {:chart-tab :returns
                              :returns-benchmark-coins ["BTC"
                                                        "HYPE"
                                                        (str "vault:" benchmark-address)]}}]
    (is (= [[:actions/load-vault-route "/portfolio"]
            [:actions/load-borrow-lend-route "/portfolio"]]
           (route-refresh/current-route-refresh-effects state nil)))
    (is (= [[:actions/load-vault-route "/portfolio"]
            [:actions/load-borrow-lend-route "/portfolio"]
            [:actions/select-portfolio-chart-tab :returns]
            [:effects/api-load-subaccounts]]
           (route-refresh/current-route-refresh-effects state address)))))

(deftest portfolio-vaults-scope-loads-vault-attribution-on-refresh-test
  (let [address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        state (fn [path scope]
                {:router {:path path}
                 :wallet {:address address}
                 :portfolio-ui {:summary-scope scope}})
        load [:effects/api-fetch-portfolio-vault-attribution address]]
    (testing "page load / URL restore (no new address) and account switch"
      (is (some #{load} (route-refresh/current-route-refresh-effects (state "/portfolio" :vaults) nil)))
      (is (some #{load} (route-refresh/current-route-refresh-effects (state "/portfolio" :vaults) address))))
    (testing "other scopes and routes do not load it"
      (is (not-any? #{load} (route-refresh/current-route-refresh-effects (state "/portfolio" :all) address)))
      (is (not-any? #{load} (route-refresh/current-route-refresh-effects (state "/portfolio" :perps) nil)))
      (is (not-any? #{load} (route-refresh/current-route-refresh-effects (state "/trade" :vaults) address))))))

(deftest portfolio-vaults-tab-loads-vault-attribution-on-refresh-test
  (let [address "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        state (fn [path tab]
                {:router {:path path}
                 :wallet {:address address}
                 :portfolio-ui {:summary-scope :all :account-info-tab tab}})
        load [:effects/api-fetch-portfolio-vault-attribution address]]
    (testing "page load with tab=vaults, and account switch while it is selected"
      (is (some #{load} (route-refresh/current-route-refresh-effects (state "/portfolio" :vaults) nil)))
      (is (some #{load} (route-refresh/current-route-refresh-effects (state "/portfolio" :vaults) address)))
      (is (some #{load} (route-refresh/current-route-refresh-effects
                         (state (str "/portfolio/trader/" address) :vaults) address))))
    (testing "other tabs and routes do not"
      (is (not-any? #{load} (route-refresh/current-route-refresh-effects (state "/portfolio" :positions) address)))
      (is (not-any? #{load} (route-refresh/current-route-refresh-effects (state "/portfolio" nil) nil)))
      (is (not-any? #{load} (route-refresh/current-route-refresh-effects (state "/trade" :vaults) address))))))
