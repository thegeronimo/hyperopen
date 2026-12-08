(ns hyperopen.asset-selector.markets-regression-consumers-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.asset-selector.actions :as asset-actions]
            [hyperopen.portfolio.optimizer.application.current-portfolio :as current-portfolio]
            [hyperopen.runtime.api-effects :as runtime-api-effects]
            [hyperopen.runtime.effect-adapters :as effect-adapters]
            [hyperopen.runtime.effect-adapters.asset-selector :as asset-adapters]
            [hyperopen.runtime.effect-adapters.websocket :as ws-adapters]
            [hyperopen.runtime.effect-order-contract :as effect-order-contract]
            [hyperopen.startup.collaborators :as collaborators]
            [hyperopen.views.account-info.projections.balances :as balances]
            [hyperopen.views.account-info.projections.balances-staking :as balances-staking]
            [hyperopen.views.account-info.tabs.balances :as balances-tab]
            [hyperopen.views.account-info.test-support.fixtures :as fixtures]
            [hyperopen.views.account-info.test-support.hiccup :as hiccup]
            [hyperopen.websocket.outcome-bbo :as outcome-bbo]
            [nexus.registry :as nxr]))

(def ^:private owner "0xabcdefabcdefabcdefabcdefabcdefabcdefabcd")

(def ^:private token-gen
  (gen/fmap #(apply str "T" %)
            (gen/vector (gen/elements (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZ")) 3 5)))

(defn- distinct-tokens-gen
  [lo hi]
  (gen/fmap vec (gen/set token-gen {:min-elements lo :max-elements hi})))

(defn- run-property
  [n property]
  (let [result (tc/quick-check n property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- index-by-key
  [market-list]
  (into {} (map (juxt :key identity)) market-list))

(defn- perp-market
  [token mark]
  {:key (str "perp:" token) :coin token :symbol (str token "-USDC") :base token
   :quote "USDC" :market-type :perp :mark (str mark)})

(defn- spot-market
  [id token mark]
  {:key (str "spot:" id) :coin id :symbol (str token "/USDC") :base token
   :quote "USDC" :market-type :spot :mark (str mark)})

(def ^:private holding-scenario-gen
  (gen/bind
   (distinct-tokens-gen 1 5)
   (fn [tokens]
     (gen/fmap
      (fn [rows]
        (vec (map-indexed
              (fn [i [token [size-abs short? perp-mark has-spot? spot-bump balance]]]
                {:token token
                 :spot-id (str "@" (+ 300 i))
                 :szi (if short? (- size-abs) size-abs)
                 :perp-mark perp-mark
                 :spot-mark (+ perp-mark spot-bump)
                 :has-spot? has-spot?
                 :balance balance})
              (map vector tokens rows))))
      (gen/vector (gen/tuple (gen/choose 1 50) gen/boolean (gen/choose 1 500)
                             gen/boolean (gen/choose 1 40) (gen/choose 1 100))
                  (count tokens))))))

(defn- holding-state
  [holdings]
  {:wallet {:address owner}
   :router {:path "/portfolio"}
   :webdata2 {:clearinghouseState
              {:marginSummary {:accountValue "100000"}
               :assetPositions (mapv (fn [{:keys [token szi perp-mark]}]
                                       {:position {:coin token
                                                   :szi (str szi)
                                                   :markPx (str perp-mark)
                                                   :leverage {:type "cross" :value "5"}}})
                                     holdings)}}
   :spot {:clearinghouse-state
          {:balances (mapv (fn [{:keys [token balance]}]
                             {:coin token :total (str balance) :hold "0"})
                           holdings)}}
   :asset-selector
   {:market-by-key
    (index-by-key
     (mapcat (fn [{:keys [token spot-id perp-mark spot-mark has-spot?]}]
               (cond-> [(perp-market token perp-mark)]
                 has-spot? (conj (spot-market spot-id token spot-mark))))
             holdings))}})

(deftest spot-balance-never-overwrites-the-perp-exposure-of-the-same-token-property-test
  (run-property
   100
   (prop/for-all [holdings holding-scenario-gen]
     (let [snapshot (current-portfolio/current-portfolio-snapshot (holding-state holdings))
           by-id (:by-instrument snapshot)]
       (and (= (* 2 (count holdings)) (count (:exposures snapshot)))
            (every?
             (fn [{:keys [token spot-id szi perp-mark spot-mark has-spot? balance]}]
               (let [perp (get by-id (str "perp:" token))
                     spot-key (if has-spot? (str "spot:" spot-id) (str "spot:" token))
                     spot (get by-id spot-key)]
                 (and (= :perp (:market-type perp))
                      (= (* szi perp-mark) (:signed-notional-usdc perp))
                      (= :spot (:market-type spot))
                      (= (* balance (if has-spot? spot-mark perp-mark))
                         (:signed-notional-usdc spot)))))
             holdings))))))

(def ^:private balance-rows-scenario-gen
  (gen/bind
   (distinct-tokens-gen 1 5)
   (fn [tokens]
     (gen/fmap (fn [flags] (mapv (fn [token [has-spot? has-perp?]]
                                   {:token token :has-spot? has-spot? :has-perp? has-perp?})
                                 tokens flags))
               (gen/vector (gen/tuple gen/boolean gen/boolean) (count tokens))))))

(deftest balance-rows-carry-the-spot-market-coin-and-never-the-perp-one-property-test
  (run-property
   100
   (prop/for-all [scenario balance-rows-scenario-gen]
     (let [indexed (map-indexed (fn [i entry] (assoc entry :idx (+ 150 i) :spot-id (str "@" (+ 100 i))))
                                scenario)
           market-by-key (index-by-key
                          (mapcat (fn [{:keys [token spot-id has-spot? has-perp?]}]
                                    (cond-> []
                                      has-perp? (conj (perp-market token 1))
                                      has-spot? (conj (spot-market spot-id token 1))))
                                  indexed))
           rows (balances/build-balance-rows
                 {:clearinghouseState {:marginSummary {:accountValue "0" :totalMarginUsed "0"}}
                  :spotAssetCtxs []}
                 {:meta {:tokens (into [{:index 0 :name "USDC" :weiDecimals 8}]
                                       (map (fn [{:keys [idx token]}]
                                              {:index idx :name token :weiDecimals 8})
                                            indexed))
                         :universe []}
                  :clearinghouse-state
                  {:balances (into [{:coin "USDC" :token 0 :hold "0" :total "5"}]
                                   (map (fn [{:keys [idx token]}]
                                          {:coin token :token idx :hold "0" :total "2"})
                                        indexed))}}
                 nil
                 market-by-key)
           by-coin (into {} (map (juxt :selection-coin identity)) rows)]
       (and (nil? (:market-coin (get by-coin "USDC")))
            (every?
             (fn [{:keys [token spot-id has-spot?]}]
               (let [row (get by-coin token)]
                 (and (= token (:selection-coin row))
                      (if has-spot?
                        (= spot-id (:market-coin row))
                        (not (contains? row :market-coin))))))
             indexed))))))

(deftest balance-row-click-selects-the-market-coin-before-the-bare-token-property-test
  (run-property
   100
   (prop/for-all [token token-gen
                  market-coin (gen/one-of [(gen/return nil)
                                           (gen/fmap #(str "@" %) (gen/choose 0 999))])]
     (let [row (cond-> (assoc fixtures/sample-balance-row
                              :coin token
                              :selection-coin token)
                 market-coin (assoc :market-coin market-coin))
           coin-cell (first (vec (hiccup/node-children (balances-tab/balance-row row))))]
       (= [[:actions/select-asset (or market-coin token)]]
          (get-in coin-cell [1 :on :click]))))))

(deftest synthetic-unstaking-hype-row-opens-the-spot-market-not-the-perp-property-test
  (run-property
   100
   (prop/for-all [spot-id (gen/fmap #(str "@" %) (gen/choose 0 999))
                  perp? gen/boolean
                  spot? gen/boolean
                  pending (gen/choose 1 500)]
     (let [market-by-key (index-by-key
                          (cond-> []
                            perp? (conj (perp-market "HYPE" 1))
                            spot? (conj (spot-market spot-id "HYPE" 1))))
           state {:wallet {:connected? true :address owner}
                  :asset-selector {:market-by-key market-by-key}
                  :staking {:delegator-summary {:delegated 100
                                                :undelegated 0
                                                :total-pending-withdrawal pending
                                                :pending-withdrawals 1}
                            :delegator-summary-address owner}}
           rows (balances-staking/with-unstaking-hype [] state owner)
           row (first rows)]
       (and (= 1 (count rows))
            (= "HYPE" (:selection-coin row))
            (if spot?
              (= spot-id (:market-coin row))
              (not (contains? row :market-coin))))))))

(def ^:private spot-token-catalog-gen
  (gen/bind
   (distinct-tokens-gen 1 5)
   (fn [tokens]
     (gen/fmap (fn [flags]
                 (let [with-flags (map vector tokens flags)]
                   {:perp-tokens (vec (keep (fn [[t [perp? _]]] (when perp? t)) with-flags))
                    :spot-tokens (vec (keep (fn [[t [_ spot?]]] (when spot? t)) with-flags))
                    :tokens tokens}))
               (gen/vector (gen/tuple gen/boolean gen/boolean) (count tokens))))))

(defn- spot-catalog
  [{:keys [perp-tokens spot-tokens]}]
  (index-by-key
   (concat (map #(perp-market % 1) perp-tokens)
           (map-indexed (fn [i token]
                          (spot-market (str "@" (+ 500 i)) token 1))
                        spot-tokens))))

(defn- expected-correction
  [{:keys [perp-tokens spot-tokens]} market-by-key phase token]
  (let [spot-only? (and (some #{token} spot-tokens)
                        (not (some #{token} perp-tokens)))
        unknown? (and (not (some #{token} perp-tokens))
                      (not (some #{token} spot-tokens))
                      (seq market-by-key))]
    (when (= :full phase)
      (cond
        spot-only? :spot-pair
        unknown? "BTC"))))

(defn- correction-holds?
  [expected token market-by-key dispatched]
  (let [selected (when (= 1 (count dispatched))
                   (let [[[[action-id coin]]] dispatched]
                     (when (= :actions/select-asset action-id) coin)))
        selected-market (get market-by-key (str "spot:" selected))]
    (cond
      (= :spot-pair expected)
      (and (= [[[:actions/select-asset selected]]] dispatched)
           (= token (:base selected-market))
           (= :spot (:market-type selected-market)))

      (= "BTC" expected)
      (= [[[:actions/select-asset "BTC"]]] dispatched)

      :else
      (empty? dispatched))))

(def ^:private correction-scenario-gen
  (gen/bind spot-token-catalog-gen
            (fn [catalog]
              (gen/fmap (fn [[phase pick]]
                          (assoc catalog
                                 :phase phase
                                 :token (nth (:tokens catalog) (mod pick (count (:tokens catalog))))))
                        (gen/tuple (gen/elements [:bootstrap :full nil]) gen/nat)))))

(deftest unresolved-active-asset-is-corrected-only-after-the-full-catalog-property-test
  (run-property
   150
   (prop/for-all [{:keys [phase token] :as catalog} correction-scenario-gen]
     (let [market-by-key (spot-catalog catalog)
           store (atom {:active-asset token
                        :asset-selector {:phase phase :market-by-key market-by-key}})
           dispatched (atom [])
           corrected (asset-adapters/correct-unresolved-active-asset!
                      store (fn [_store _event effects] (swap! dispatched conj effects)))
           expected (expected-correction catalog market-by-key phase token)]
       (and (correction-holds? expected token market-by-key @dispatched)
            (= corrected (when expected (second (ffirst @dispatched)))))))))

(def ^:private ignore-side-effect
  (fn
    ([] nil)
    ([_] nil)
    ([_ _] nil)
    ([_ _ _] nil)))

(defn- run-success-hook
  [hook catalog]
  (let [{:keys [phase token]} catalog
        market-by-key (spot-catalog catalog)
        store (atom {:active-asset token
                     :asset-selector {:phase phase :market-by-key market-by-key}})
        dispatched (atom [])]
    (with-redefs [nxr/dispatch (fn
                                 ([_store _event actions] (swap! dispatched conj actions))
                                 ([_store _event actions _opts] (swap! dispatched conj actions)))
                  effect-adapters/sync-asset-selector-active-ctx-subscriptions ignore-side-effect
                  ws-adapters/sync-active-outcome-market-side-streams! ignore-side-effect
                  outcome-bbo/restore-known-tops! ignore-side-effect]
      (hook store phase {:markets (vec (vals market-by-key))}))
    (correction-holds? (expected-correction catalog market-by-key phase token)
                       token market-by-key @dispatched)))

(deftest demand-catalog-load-hook-re-selects-the-spot-pair-of-a-bare-active-token-property-test
  (let [hook (:after-asset-selector-success!
              (effect-adapters/asset-selector-markets-effect-deps (atom {}) {:phase :full}))]
    (run-property
     150
     (prop/for-all [catalog correction-scenario-gen]
       (run-success-hook hook catalog)))))

(defn- startup-success-hook
  []
  (let [captured (atom nil)]
    (with-redefs [runtime-api-effects/fetch-asset-selector-markets! (fn [deps] (reset! captured deps))]
      (#'collaborators/fetch-asset-selector-markets!
       {:request-asset-selector-markets! (fn [& _] nil)}
       (atom {})
       {:phase :full}))
    (:after-asset-selector-success! @captured)))

(deftest startup-catalog-load-hook-re-selects-the-spot-pair-of-a-bare-active-token-property-test
  (let [hook (startup-success-hook)]
    (run-property
     150
     (prop/for-all [catalog correction-scenario-gen]
       (run-success-hook hook catalog)))))

(deftest unresolved-coin-before-the-full-catalog-requests-the-full-catalog-property-test
  (run-property
   150
   (prop/for-all [{:keys [tokens perp-tokens]} spot-token-catalog-gen
                  phase (gen/elements [:bootstrap :full nil])
                  pick gen/nat]
     (let [token (nth tokens (mod pick (count tokens)))
           market-by-key (index-by-key (map #(perp-market % 1) perp-tokens))
           effects (asset-actions/select-asset
                    {:active-asset "OTHER"
                     :asset-selector {:phase phase :market-by-key market-by-key}}
                    token)
           fetches (filter #{[:effects/fetch-asset-selector-markets]} effects)
           unresolved? (not (some #{token} perp-tokens))]
       (if (and unresolved? (not= :full phase))
         (let [summary (effect-order-contract/effect-order-summary :actions/select-asset effects)
               fetch-phases (keep (fn [[effect-id phase]]
                                    (when (= :effects/fetch-asset-selector-markets effect-id) phase))
                                  (map vector (:effect-ids summary) (:phases summary)))]
           (and (= 1 (count fetches))
                (= [:heavy-io] fetch-phases)
                (true? (:phase-order-valid summary))))
         (empty? fetches))))))
