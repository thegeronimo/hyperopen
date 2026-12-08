(ns hyperopen.runtime.action-adapters.navigation-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.app.startup :as app-startup]
            [hyperopen.portfolio.actions :as portfolio-actions]
            [hyperopen.runtime.action-adapters.navigation :as navigation]
            [hyperopen.runtime.effect-order-contract :as effect-order-contract]))

(def ^:private trader-address "0x1234567890abcdef1234567890abcdef12345678")

(def ^:private vault-address "0xabcdefabcdefabcdefabcdefabcdefabcdefabcd")

(def ^:private routes
  ["/trade" "/trade/BTC" "/vaults" "/vaults/0xabc" "/portfolio" "/portfolio/"
   (str "/portfolio/trader/" trader-address)
   "/portfolio/optimize" "/portfolio/optimize/new" "/leaderboard" "/staking"
   "/staking/" "/funding-comparison" "/api" "/earn" "/referrals" "/subaccounts"
   "/vaults?tab=all" "/unknown/place" "/"])

(def ^:private deferred-route-roots
  #{"vaults" "portfolio" "leaderboard" "staking" "funding-comparison" "api" "earn"
    "referrals" "subaccounts"})

(def ^:private chart-tabs [:returns :account-value :pnl])

(def ^:private plain-benchmark-coins ["BTC" "ETH" "SOL"])

(def ^:private benchmark-coins
  (into plain-benchmark-coins
        [(str "vault:" vault-address) (str "trader:" trader-address)]))

(def ^:private summary-time-ranges
  [nil :day :week :month :three-month :six-month :one-year :two-year :all-time])

(def ^:private route-gen (gen/elements routes))

(def ^:private non-portfolio-route-gen
  (gen/elements (vec (remove #(str/starts-with? % "/portfolio") routes))))

(def ^:private portfolio-entry-target-gen
  (gen/elements ["/portfolio" "/portfolio/" (str "/portfolio/trader/" trader-address)]))

(defn- portfolio-ui-gen
  [tab-gen coins-gen]
  (gen/let [tab tab-gen
            coins coins-gen
            time-range (gen/elements summary-time-ranges)
            suggestions-open? gen/boolean]
    (cond-> {:chart-tab tab
             :returns-benchmark-coins coins
             :returns-benchmark-suggestions-open? suggestions-open?}
      time-range (assoc :summary-time-range time-range))))

(def ^:private coins-gen
  (gen/fmap (comp vec distinct) (gen/vector (gen/elements benchmark-coins) 0 4)))

(def ^:private state-gen
  (gen/let [current route-gen
            portfolio-ui (portfolio-ui-gen (gen/elements chart-tabs) coins-gen)]
    {:router {:path current}
     :portfolio-ui portfolio-ui}))

(def ^:private contract-state-gen
  (gen/let [current route-gen
            coins (gen/fmap (comp vec distinct)
                            (gen/vector (gen/elements (conj plain-benchmark-coins
                                                            (str "trader:" trader-address)))
                                        0 3))
            portfolio-ui (portfolio-ui-gen (gen/elements chart-tabs) (gen/return coins))]
    {:router {:path current}
     :portfolio-ui (assoc portfolio-ui :returns-benchmark-suggestions-open? false)}))

(def ^:private interleaving-state-gen
  (gen/let [current non-portfolio-route-gen
            plain (gen/fmap (comp vec distinct)
                            (gen/vector (gen/elements plain-benchmark-coins) 1 3))
            extra (gen/fmap (comp vec distinct)
                            (gen/vector (gen/elements (drop 3 benchmark-coins)) 0 2))
            portfolio-ui (portfolio-ui-gen (gen/return :returns) (gen/return []))]
    {:router {:path current}
     :portfolio-ui (assoc portfolio-ui :returns-benchmark-coins (into plain extra))}))

(defn- route-root
  [path]
  (-> path
      (str/replace #"[?#].*$" "")
      (str/replace #"^/+" "")
      (str/split #"/")
      first))

(defn- normalized-target
  [path]
  (let [stripped (str/replace (str/replace path #"[?#].*$" "") #"/+$" "")]
    (if (str/blank? stripped) "/" stripped)))

(defn- deferred-route?
  [path]
  (contains? deferred-route-roots (route-root path)))

(defn- portfolio-path?
  [path]
  (= "portfolio" (route-root path)))

(defn- optimize-path?
  [path]
  (str/includes? path "/portfolio/optimize"))

(defn- entering-portfolio?
  [current target]
  (and (portfolio-path? target)
       (not (optimize-path? target))
       (not (portfolio-path? current))))

(defn- index-where
  [pred effects]
  (first (keep-indexed (fn [i e] (when (pred e) i)) effects)))

(defn- chart-tab-save?
  [tab effect]
  (= [:effects/save-many [[[:portfolio-ui :chart-tab] tab]]] effect))

(defn- candle-fetch?
  [effect]
  (= :effects/fetch-candle-snapshot (first effect)))

(defn- projection?
  [effect]
  (contains? #{:effects/save :effects/save-many} (first effect)))

(defn- browser-effect?
  [effect]
  (contains? #{:effects/push-state :effects/replace-state} (first effect)))

(defn- route-module-load?
  [effect]
  (= :effects/load-route-module (first effect)))

(defn- expected-candle-fetch-count
  [state]
  (if (= :returns (get-in state [:portfolio-ui :chart-tab]))
    (count (filter (set plain-benchmark-coins)
                   (get-in state [:portfolio-ui :returns-benchmark-coins])))
    0))

(defn- contract-accepts?
  [action-id effects]
  (try
    (= effects (effect-order-contract/assert-action-effect-order!
                action-id effects {:phase :property}))
    (catch :default _ false)))

(defn- mobile-menu-effects
  [effects]
  (into [[:effects/save [:header-ui :mobile-menu-open?] false]] effects))

(deftest portfolio-bootstrap-emitted-only-when-entering-portfolio-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [state state-gen
                               target route-gen]
                  (let [current (get-in state [:router :path])
                        tab (get-in state [:portfolio-ui :chart-tab])
                        effects (navigation/navigate state target)
                        bootstraps (count (filter #(chart-tab-save? tab %) effects))
                        candle-fetches (count (filter candle-fetch? effects))]
                    (if (entering-portfolio? current target)
                      (and (= 1 bootstraps)
                           (= (expected-candle-fetch-count state) candle-fetches))
                      (and (zero? bootstraps)
                           (or (not (portfolio-path? target))
                               (zero? candle-fetches)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest portfolio-bootstrap-includes-every-chart-tab-effect-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [state state-gen
                               target portfolio-entry-target-gen]
                  (let [current (get-in state [:router :path])
                        tab (get-in state [:portfolio-ui :chart-tab])
                        effects (navigation/navigate state target)
                        output (set effects)
                        expected (->> (portfolio-actions/select-portfolio-chart-tab state tab)
                                      (remove #(= :effects/replace-shareable-route-query (first %))))]
                    (if (portfolio-path? current)
                      (zero? (count (filter candle-fetch? effects)))
                      (and (every? output expected)
                           (= (expected-candle-fetch-count state)
                              (count (filter candle-fetch? effects))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest portfolio-entry-projections-precede-browser-navigation-despite-bootstrap-fetches-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [state interleaving-state-gen
                               target portfolio-entry-target-gen
                               replace? gen/boolean]
                  (let [effects (vec (navigation/navigate state target {:replace? replace?}))
                        browser-idx (index-where browser-effect? effects)
                        indexed (map-indexed vector effects)
                        candle-indexes (keep (fn [[i e]] (when (candle-fetch? e) i)) indexed)]
                    (and (some? browser-idx)
                         (seq candle-indexes)
                         (every? (fn [[i e]] (or (not (projection? e)) (< i browser-idx)))
                                 indexed)
                         (every? #(< browser-idx %) candle-indexes)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest navigate-effect-order-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state state-gen
                               target route-gen
                               replace? gen/boolean]
                  (let [effects (vec (navigation/navigate state target {:replace? replace?}))
                        browser-idx (index-where browser-effect? effects)
                        module-effects (filter route-module-load? effects)
                        module-idx (index-where route-module-load? effects)
                        browser-effects (filter browser-effect? effects)
                        indexed (map-indexed vector effects)
                        follow-up-indexes (keep (fn [[i e]]
                                                  (when-not (or (projection? e)
                                                                (browser-effect? e)
                                                                (route-module-load? e))
                                                    i))
                                                indexed)]
                    (and (= :effects/save (first (first effects)))
                         (= [:router :path] (second (first effects)))
                         (= 1 (count browser-effects))
                         (= (if replace? :effects/replace-state :effects/push-state)
                            (first (nth effects browser-idx)))
                         (every? (fn [[i e]] (or (not (projection? e)) (< i browser-idx)))
                                 indexed)
                         (every? (fn [[i e]] (or (projection? e) (<= browser-idx i)))
                                 (rest indexed))
                         (if (deferred-route? target)
                           (and (= [[:effects/load-route-module (normalized-target target)]]
                                   module-effects)
                                (= (inc browser-idx) module-idx)
                                (every? #(< module-idx %) follow-up-indexes))
                           (empty? module-effects))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest navigate-satisfies-effect-order-contract-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [state contract-state-gen
                               target route-gen
                               replace? gen/boolean]
                  (let [effects (navigation/navigate state target {:replace? replace?})]
                    (and (contract-accepts? :actions/navigate effects)
                         (contract-accepts? :actions/navigate-mobile-header-menu
                                            (mobile-menu-effects effects))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest effect-order-contract-treats-route-module-load-as-heavy-io-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [state contract-state-gen
                               target (gen/elements (filterv deferred-route? routes))
                               replace? gen/boolean]
                  (let [effects (vec (navigation/navigate state target {:replace? replace?}))
                        module-effect (first (filter route-module-load? effects))
                        hoisted (into [module-effect] (remove route-module-load? effects))
                        duplicated (conj effects module-effect)]
                    (and (some? module-effect)
                         (not (contract-accepts? :actions/navigate hoisted))
                         (not (contract-accepts? :actions/navigate duplicated))
                         (not (contract-accepts? :actions/navigate-mobile-header-menu
                                                 (into [module-effect]
                                                       (mobile-menu-effects
                                                        (remove route-module-load? effects)))))
                         (not (contract-accepts? :actions/navigate-mobile-header-menu
                                                 (mobile-menu-effects duplicated)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private route-change-defer-opts-gen
  (gen/hash-map
   :defer-trade-chart? gen/boolean
   :defer-trading-indicators? gen/boolean
   :defer-account-surfaces? gen/boolean
   :defer-account-tab-modules? gen/boolean))

(deftest route-change-loads-deferred-route-module-first-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state state-gen
                               target route-gen
                               defer-opts (gen/one-of [(gen/return nil) route-change-defer-opts-gen])]
                  (let [effects (vec (if defer-opts
                                       (#'app-startup/route-change-effects state target defer-opts)
                                       (#'app-startup/route-change-effects state target)))
                        module-effects (filterv route-module-load? effects)]
                    (if (deferred-route? target)
                      (and (= [[:effects/load-route-module (normalized-target target)]]
                              module-effects)
                           (route-module-load? (first effects)))
                      (empty? module-effects)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
