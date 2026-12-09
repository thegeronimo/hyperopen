(ns hyperopen.portfolio.optimizer.application.history-prefetch-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.draft :as draft-actions]
            [hyperopen.portfolio.optimizer.application.history-prefetch :as history-prefetch]
            [hyperopen.portfolio.optimizer.application.history-workflow :as workflow]
            [hyperopen.portfolio.optimizer.application.universe-candidates :as universe-candidates]
            [hyperopen.portfolio.optimizer.application.view-model.setup-history-assumption-cards :as assumption-cards]))

(def ^:private symbol-pool
  ["BTC" "ETH" "SOL" "HYPE" "POL" "STRK" "XRP" "KAS" "MON" "ZRO"])

(defn- perp
  [symbol]
  {:instrument-id (str "perp:" symbol) :market-type :perp :coin symbol})

(def ^:private membership-scenario-gen
  (gen/let [symbols (gen/shuffle symbol-pool)
            universe-count (gen/choose 0 4)
            reference-count (gen/choose 0 3)
            probe-symbols (gen/vector (gen/elements symbol-pool) 1 6)]
    (let [universe (mapv perp (take universe-count symbols))
          references (mapv perp (take reference-count (drop universe-count symbols)))]
      {:universe universe
       :references references
       :probe-ids (into (mapv :instrument-id (concat universe references))
                        (map #(str "perp:" %))
                        probe-symbols)})))

(defn- draft-state
  [{:keys [universe references]}]
  {:portfolio {:optimizer {:draft {:universe universe
                                   :proxy-reference-instruments references}}}})

(deftest instrument-selected-iff-universe-member-or-reference-proxy-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [universe references probe-ids] :as scenario} membership-scenario-gen]
                  (let [state (draft-state scenario)
                        member-ids (set (map :instrument-id (concat universe references)))]
                    (every? (fn [id]
                              (= (contains? member-ids id)
                                 (history-prefetch/instrument-selected? state id)))
                            probe-ids))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest tracked-prefetch-ids-are-universe-then-reference-proxies-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [universe references] :as scenario} membership-scenario-gen]
                  (= (mapv :instrument-id (concat universe references))
                     (vec (workflow/current-universe-ids (draft-state scenario))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private hex-address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector (gen/elements (seq "0123456789abcdefABCDEF")) 40)))

(def ^:private catalog-scenario-gen
  (gen/let [symbols (gen/shuffle symbol-pool)
            market-count (gen/choose 0 4)
            vault-addresses (gen/vector-distinct hex-address-gen {:min-elements 0 :max-elements 3})
            child-flags (gen/vector gen/boolean 3)
            discovered-flags (gen/vector gen/boolean 8)
            unknown-symbol (gen/elements symbol-pool)]
    (let [markets (mapv (fn [symbol]
                          {:key (str "perp:" symbol)
                           :coin symbol
                           :symbol (str symbol "-USDC")
                           :market-type :perp})
                        (take market-count symbols))
          vault-rows (mapv (fn [address child?]
                             (cond-> {:vault-address address
                                      :name (str "Vault " (subs address 2 6))
                                      :tvl 1000}
                               child? (assoc :relationship {:type :child})))
                           vault-addresses
                           child-flags)
          catalog-ids (into (mapv :key markets)
                            (map #(str "vault:" (str/lower-case (:vault-address %))))
                            vault-rows)
          discovered-ids (set (keep (fn [[id discovered?]] (when discovered? id))
                                    (map vector catalog-ids discovered-flags)))]
      {:markets markets
       :vault-rows vault-rows
       :discovered-ids discovered-ids
       :probe-ids (conj catalog-ids
                        (str "spot:" unknown-symbol)
                        "vault:0x0000000000000000000000000000000000000000")})))

(defn- catalog-state
  [{:keys [markets vault-rows discovered-ids]}]
  {:asset-selector {:market-by-key (into {} (map (juxt :key identity)) markets)}
   :vaults {:merged-index-rows vault-rows}
   :portfolio {:optimizer
               {:history-discovery
                {:backend-id-by-local-id (into {}
                                               (map (fn [id] [id (str "hl:" id)]))
                                               discovered-ids)
                 :instruments-by-backend-id {}}}}})

(defn- expected-vault-row
  [vault-rows id]
  (when (str/starts-with? id "vault:")
    (some (fn [row]
            (when (and (= (subs id 6) (str/lower-case (:vault-address row)))
                       (not= :child (get-in row [:relationship :type])))
              row))
          vault-rows)))

(deftest catalog-resolver-finds-markets-and-indexed-vaults-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [markets vault-rows probe-ids] :as scenario} catalog-scenario-gen]
                  (let [state (catalog-state scenario)
                        market-by-key (into {} (map (juxt :key identity)) markets)]
                    (every? (fn [id]
                              (let [resolved (universe-candidates/resolve-market state id)
                                    vault-row (expected-vault-row vault-rows id)]
                                (cond
                                  (contains? market-by-key id) (= (get market-by-key id) resolved)
                                  vault-row (and (= id (:key resolved))
                                                 (= :vault (:market-type resolved))
                                                 (= (str/lower-case (:vault-address vault-row))
                                                    (:vault-address resolved)))
                                  :else (nil? resolved))))
                            probe-ids))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest catalog-proxy-instrument-carries-identity-and-discovery-metadata-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [markets vault-rows discovered-ids probe-ids] :as scenario} catalog-scenario-gen]
                  (let [state (catalog-state scenario)
                        market-ids (set (map :key markets))]
                    (every? (fn [id]
                              (let [instrument (#'draft-actions/resolve-catalog-instrument state id)
                                    known? (or (contains? market-ids id)
                                               (some? (expected-vault-row vault-rows id)))]
                                (if known?
                                  (and (= id (:instrument-id instrument))
                                       (= (when (contains? discovered-ids id) (str "hl:" id))
                                          (:optimizer-history/instrument-id instrument))
                                       (= (if (str/starts-with? id "vault:") :vault :perp)
                                          (:market-type instrument)))
                                  (nil? instrument))))
                            probe-ids))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- catalog-market
  [coin market-type volume]
  {:key (str (name market-type) ":" coin)
   :coin coin
   :symbol (str coin (if (= :spot market-type) "/USDC" "-USDC"))
   :market-type market-type
   :volume24h volume})

(def ^:private picker-scenario-gen
  (gen/let [base (gen/elements ["SOL" "ARB" "LINK"])
            listings (gen/vector (gen/elements [:none :perp :spot :both]) 9)
            unrelated-listings (gen/vector (gen/elements [:none :perp :spot]) 3)
            volume-order (gen/shuffle (range 1 40))
            query-case (gen/elements [:lower :upper :padded])
            exclusion-picks (gen/vector (gen/choose 0 30) 0 3)]
    (let [coins (into [base]
                      [(str base "X") (str "W" base) (str base "2") (str "K" base)
                       (str base "Y") (str "M" base) (str base "Z") (str "J" base)])
          listed (mapcat (fn [coin listing]
                           (case listing
                             :none []
                             :both [[coin :perp] [coin :spot]]
                             [[coin listing]]))
                         (concat coins ["AAA" "BBB" "CCC"])
                         (concat listings unrelated-listings))
          markets (mapv (fn [[coin market-type] volume]
                          (catalog-market coin market-type volume))
                        listed
                        volume-order)
          excluded-ids (distinct (keep #(some-> (get markets (mod % (max 1 (count markets)))) :key)
                                       exclusion-picks))]
      {:markets markets
       :base base
       :self-id (or (first excluded-ids) "perp:NOPE")
       :selected-ids (vec (rest excluded-ids))
       :query (case query-case
                :lower (str/lower-case base)
                :upper base
                :padded (str " " base "  "))})))

(defn- expected-proxy-results
  [{:keys [markets base self-id selected-ids]}]
  (let [excluded (set (cons self-id selected-ids))]
    (->> markets
         (filter #(str/includes? (:coin %) base))
         (remove #(contains? excluded (:key %)))
         (sort-by (fn [market]
                    [(if (= base (:coin market)) 0 1)
                     (if (= :spot (:market-type market)) 0 1)
                     (- (:volume24h market))]))
         (take 6)
         (mapv (fn [market]
                 {:instrument-id (:key market)
                  :label (:symbol market)
                  :market-type (:market-type market)})))))

(deftest proxy-picker-orders-exact-symbol-then-spot-then-volume-and-keeps-six-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [markets self-id selected-ids query] :as scenario} picker-scenario-gen]
                  (= (expected-proxy-results scenario)
                     (#'assumption-cards/proxy-search-results {:asset-selector {:markets markets}}
                                                              self-id
                                                              selected-ids
                                                              query))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
