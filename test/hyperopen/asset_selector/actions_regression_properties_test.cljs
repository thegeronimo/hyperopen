(ns hyperopen.asset-selector.actions-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.app.effects :as app-effects]
            [hyperopen.asset-selector.actions :as actions]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.orderbook.settings :as orderbook-settings]
            [hyperopen.runtime.registry-composition :as registry-composition]
            [hyperopen.schema.runtime-registration-catalog :as registration-catalog]
            [hyperopen.state.trading :as trading]
            [hyperopen.trading.order-form-transitions :as transitions]
            [hyperopen.views.active-asset.vm :as active-asset-vm]
            [hyperopen.websocket.subscriptions-runtime :as subscriptions-runtime]))

(defn- perp-market
  [coin]
  {:key (str "perp:" coin)
   :coin coin
   :symbol (str coin "-USDC")
   :base coin
   :market-type :perp})

(defn- spot-market
  [base]
  {:key (str "spot:" base "/USDC")
   :coin (str base "/USDC")
   :symbol (str base "/USDC")
   :base base
   :quote "USDC"
   :market-type :spot})

(def ^:private catalog-markets
  (vec (concat (map perp-market ["BTC" "ETH" "SOL" "HYPE" "xyz:SILVER" "xyz:GOLD"])
               (map spot-market ["HYPE" "PURR" "ETH"]))))

(def ^:private catalog
  (into {} (map (juxt :key identity)) catalog-markets))

(defn- apply-effects
  [state effects]
  (reduce (fn [acc [effect-id & args]]
            (case effect-id
              :effects/save (assoc-in acc (first args) (second args))
              :effects/save-many (reduce (fn [inner [path value]]
                                           (assoc-in inner path value))
                                         acc
                                         (first args))
              acc))
          state
          effects))

(defn- saved-paths
  [effects]
  (into #{}
        (mapcat (fn [[effect-id & args]]
                  (case effect-id
                    :effects/save [(first args)]
                    :effects/save-many (map first (first args))
                    [])))
        effects))

(defn- effect-ids
  [effects]
  (mapv first effects))

(defn- index-of
  [pred coll]
  (first (keep-indexed (fn [idx item] (when (pred item) idx)) coll)))

(defn- last-index-of
  [pred coll]
  (last (keep-indexed (fn [idx item] (when (pred item) idx)) coll)))

(def ^:private market-gen
  (gen/elements catalog-markets))

(def ^:private optional-coin-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap :coin market-gen)]))

(def ^:private select-input-kind-gen
  (gen/elements [:market-map :coin-string :market-key]))

(defn- select-input
  [kind market]
  (case kind
    :market-map market
    :coin-string (:coin market)
    :market-key (:key market)))

(def ^:private order-type-gen
  (gen/elements [:market :limit :stop-limit :stop-market]))

(def ^:private order-draft-gen
  (gen/let [order-type order-type-gen
            price (gen/elements ["" "0" "123.4" "2500" "0.0001"])
            size (gen/elements ["" "0.5" "1" "25" "0.0001"])
            size-percent (gen/choose 0 100)
            size-display (gen/elements ["" "10" "250"])
            size-source (gen/elements [:manual :percent :derived])
            focused? gen/boolean
            error (gen/elements [nil "stale error" "rejected"])]
    {:order-form {:type order-type
                  :side :buy
                  :price price
                  :size size
                  :size-percent size-percent}
     :order-form-ui {:size-input-mode :quote
                     :size-input-source size-source
                     :size-display size-display
                     :price-input-focused? focused?}
     :order-form-runtime {:submitting? false
                          :error error}}))

(defn- selection-state
  [current-coin draft extra-selector]
  (merge {:active-asset current-coin
          :asset-selector (merge {:market-by-key catalog} extra-selector)}
         draft))

(def ^:private unsubscribe-effect-ids
  #{:effects/unsubscribe-active-asset
    :effects/unsubscribe-orderbook
    :effects/unsubscribe-trades})

(def ^:private subscribe-effect-ids
  #{:effects/subscribe-active-asset
    :effects/subscribe-orderbook
    :effects/subscribe-trades})

(def ^:private immediate-selection-paths
  #{[:active-asset]
    [:selected-asset]
    [:active-market]
    [:asset-selector :visible-dropdown]
    [:orderbook-ui :price-aggregation-dropdown-visible?]
    [:orderbook-ui :size-unit-dropdown-visible?]})

(deftest select-asset-closes-dropdown-before-subscription-effects-property-test
  (let [property
        (prop/for-all [current optional-coin-gen
                       market market-gen
                       kind select-input-kind-gen
                       draft order-draft-gen]
          (let [state (selection-state current draft {:visible-dropdown :asset-selector})
                effects (actions/select-asset state (select-input kind market))
                next-state (apply-effects state effects)
                ids (effect-ids effects)
                first-effect (first effects)
                first-pairs (set (map vec (second first-effect)))
                first-state (apply-effects state [first-effect])
                later-paths (saved-paths (rest effects))
                last-unsubscribe (last-index-of unsubscribe-effect-ids ids)
                first-subscribe (index-of subscribe-effect-ids ids)
                dropdown-saves (filter (fn [[id & args]]
                                         (and (= :effects/save id)
                                              (= [:asset-selector :visible-dropdown] (first args))))
                                       effects)]
            (and (= :effects/save-many (first first-effect))
                 (contains? first-pairs [[:asset-selector :visible-dropdown] nil])
                 (contains? first-pairs [[:orderbook-ui :price-aggregation-dropdown-visible?] false])
                 (contains? first-pairs [[:orderbook-ui :size-unit-dropdown-visible?] false])
                 (empty? dropdown-saves)
                 (some? first-subscribe)
                 (or (nil? last-unsubscribe) (< last-unsubscribe first-subscribe))
                 (if (nil? current)
                   (nil? last-unsubscribe)
                   (and (some #{[:effects/unsubscribe-active-asset current]} effects)
                        (some #{[:effects/unsubscribe-orderbook current]} effects)))
                 (some #{[:effects/subscribe-active-asset (:coin market)]} effects)
                 (some #{[:effects/subscribe-orderbook (:coin market)]} effects)
                 (= (:coin market) (:active-asset first-state))
                 (= (:coin market) (:selected-asset first-state))
                 (= (:key market) (get-in first-state [:active-market :key]))
                 (empty? (filter immediate-selection-paths later-paths))
                 (nil? (get-in next-state [:asset-selector :visible-dropdown]))
                 (= (:key market) (get-in next-state [:active-market :key])))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private selection-timeframe-gen
  (gen/elements [nil :1m :15m :1h :1d]))

(deftest select-asset-leaves-candle-fetching-to-the-subscribe-handler-property-test
  (let [property
        (prop/for-all [current optional-coin-gen
                       market market-gen
                       kind select-input-kind-gen
                       draft order-draft-gen
                       timeframe selection-timeframe-gen]
          (let [state (cond-> (selection-state current draft {:visible-dropdown :asset-selector})
                        timeframe (assoc-in [:chart-options :selected-timeframe] timeframe))
                effects (actions/select-asset state (select-input kind market))
                ids (effect-ids effects)
                network-ids (remove #{:effects/save :effects/save-many} ids)]
            (and (seq effects)
                 (not-any? #{:effects/fetch-candle-snapshot} ids)
                 (= 1 (count (filter #{:effects/subscribe-active-asset} ids)))
                 (apply distinct? network-ids))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private unlisted-market-gen
  (gen/fmap (fn [n]
              {:key (str "listing:" n)
               :coin (str "LST" n)
               :symbol (str "LST" n "-USDC")
               :base (str "LST" n)
               :market-type :perp})
            (gen/choose 1 500)))

(defn- run-selection-through-subscribe-handler
  [state effects]
  (let [store (atom state)]
    (doseq [[effect-id & args :as effect] effects]
      (case effect-id
        (:effects/save :effects/save-many) (swap! store apply-effects [effect])
        :effects/subscribe-active-asset
        (subscriptions-runtime/subscribe-active-asset!
         {:store store
          :coin (first args)
          :log-fn (fn [& _] nil)
          :resolve-market-by-coin-fn markets/resolve-or-infer-market-by-coin
          :persist-active-asset! (fn [_] nil)
          :persist-active-market-display! (fn [_] nil)
          :subscribe-active-asset-ctx! (fn [_] nil)
          :sync-candle-subscription! (fn [& _] nil)
          :clear-candle-subscription! (fn [& _] nil)
          :fetch-candle-snapshot! (fn [& _] nil)})
        nil))
    @store))

(deftest subscribe-handler-keeps-the-selected-market-when-the-catalog-cannot-resolve-it-property-test
  (let [property
        (prop/for-all [current optional-coin-gen
                       market (gen/one-of [market-gen unlisted-market-gen])
                       draft order-draft-gen]
          (let [state (selection-state current draft {:visible-dropdown :asset-selector})
                final-state (run-selection-through-subscribe-handler
                             state
                             (actions/select-asset state market))]
            (and (= (:coin market) (:active-asset final-state))
                 (= (:coin market) (:selected-asset final-state))
                 (= (:key market) (get-in final-state [:active-market :key]))
                 (= (:coin market) (get-in final-state [:active-market :coin])))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest select-asset-clears-search-and-selector-position-property-test
  (let [property
        (prop/for-all [current optional-coin-gen
                       market market-gen
                       kind select-input-kind-gen
                       search-term gen/string-alphanumeric
                       scroll-top (gen/choose 0 5000)
                       render-limit (gen/choose 1 600)
                       draft order-draft-gen]
          (let [state (selection-state current draft {:search-term search-term
                                                      :scroll-top scroll-top
                                                      :render-limit render-limit
                                                      :visible-dropdown :asset-selector})
                next-state (apply-effects state (actions/select-asset state (select-input kind market)))]
            (and (= "" (get-in next-state [:asset-selector :search-term]))
                 (nil? (get-in next-state [:asset-selector :visible-dropdown]))
                 (zero? (get-in next-state [:asset-selector :scroll-top]))
                 (= actions/asset-selector-default-render-limit
                    (get-in next-state [:asset-selector :render-limit])))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest select-asset-clears-search-for-unresolvable-inputs-property-test
  (let [property
        (prop/for-all [search-term gen/string-alphanumeric
                       input (gen/one-of [(gen/return nil)
                                          (gen/return "")
                                          gen/small-integer
                                          (gen/return {})
                                          (gen/fmap #(str "ZZ" %) gen/string-alphanumeric)])]
          (let [state {:active-asset "BTC"
                       :asset-selector {:market-by-key catalog
                                        :search-term search-term}}
                next-state (apply-effects state (actions/select-asset state input))]
            (= "" (get-in next-state [:asset-selector :search-term]))))
        result (tc/quick-check 120 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest select-asset-switch-resets-order-draft-property-test
  (let [property
        (prop/for-all [current optional-coin-gen
                       market market-gen
                       kind select-input-kind-gen
                       draft order-draft-gen]
          (let [state (selection-state current draft nil)
                effects (actions/select-asset state (select-input kind market))
                paths (saved-paths effects)
                next-state (apply-effects state effects)
                switched? (not= current (:coin market))
                draft-paths #{[:order-form] [:order-form-ui] [:order-form-runtime]}]
            (if switched?
              (and (= "" (get-in next-state [:order-form :price]))
                   (= "" (get-in next-state [:order-form :size]))
                   (= 0 (get-in next-state [:order-form :size-percent]))
                   (false? (get-in next-state [:order-form-ui :price-input-focused?]))
                   (= "" (get-in next-state [:order-form-ui :size-display]))
                   (= :manual (get-in next-state [:order-form-ui :size-input-source]))
                   (= (trading/default-order-form-runtime)
                      (get-in next-state [:order-form-runtime])))
              (and (empty? (filter draft-paths paths))
                   (= (:order-form state) (:order-form next-state))
                   (= (:order-form-ui state) (:order-form-ui next-state))
                   (= (:order-form-runtime state) (:order-form-runtime next-state))))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private priced-order-state-gen
  (gen/let [mark (gen/choose 1 100000)
            spread (gen/choose 1 40)
            book? gen/boolean
            order-type order-type-gen
            entry-mode (gen/elements [:market :limit :pro])
            price (gen/elements ["" "123.4" "2500" "0.0001"])
            focused? gen/boolean]
    (cond-> {:active-asset "BTC"
             :active-market {:key "perp:BTC" :coin "BTC" :mark mark :maxLeverage 40 :szDecimals 4}
             :order-form (assoc (trading/default-order-form) :type order-type :price price)
             :order-form-ui {:entry-mode entry-mode
                             :price-input-focused? focused?}}
      book? (assoc :orderbooks {"BTC" {:bids [{:px (str mark)}]
                                       :asks [{:px (str (+ mark spread))}]}}))))

(defn- limit-like-for-entry-mode?
  [state]
  (case (get-in state [:order-form-ui :entry-mode])
    :market false
    :limit true
    :pro (= :stop-limit (get-in state [:order-form :type]))))

(deftest price-field-shows-fallback-only-while-unfocused-and-captures-it-on-focus-property-test
  (let [property
        (prop/for-all [state priced-order-state-gen]
          (let [form (trading/order-form-draft state)
                policy (trading/order-price-policy state form (trading/order-form-ui-state state))
                {:keys [raw-price display-price focused? limit-like?]} policy
                fallback (trading/effective-limit-price-string state form)
                expected-limit-like? (limit-like-for-entry-mode? state)
                focused (transitions/focus-order-price-input state)
                blurred (transitions/blur-order-price-input state)]
            (and (= expected-limit-like? limit-like?)
                 (or (not limit-like?) (not (str/blank? raw-price)) (not (str/blank? fallback)))
                 (= focused? (and limit-like? (true? (get-in state [:order-form-ui :price-input-focused?]))))
                 (= display-price
                    (cond
                      (not (str/blank? raw-price)) raw-price
                      (and limit-like? (not focused?)) fallback
                      :else ""))
                 (= expected-limit-like? (get-in focused [:order-form-ui :price-input-focused?]))
                 (= (if (and limit-like? (str/blank? raw-price)) fallback raw-price)
                    (get-in focused [:order-form :price]))
                 (false? (get-in blurred [:order-form-ui :price-input-focused?]))
                 (not (contains? blurred :order-form)))))
        result (tc/quick-check 150 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private effect-sources
  [(fn [current market]
     (actions/select-asset (selection-state current {} nil) market))
   (fn [current market]
     (actions/select-asset (selection-state current {} nil) (:coin market)))
   (fn [_current market]
     (orderbook-settings/select-orderbook-price-aggregation {:active-asset (:coin market)} :full))])

(deftest every-emitted-effect-has-a-registered-handler-property-test
  (let [effect-id->handler-key (into {}
                                     (map (juxt first second))
                                     (registration-catalog/effect-binding-rows))
        handlers (registry-composition/runtime-effect-handlers (app-effects/runtime-effect-deps))
        property
        (prop/for-all [current optional-coin-gen
                       market market-gen
                       source (gen/elements effect-sources)]
          (every? (fn [[effect-id]]
                    (let [handler-key (get effect-id->handler-key effect-id)]
                      (and (some? handler-key)
                           (fn? (get handlers handler-key)))))
                  (source current market)))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private partial-market-gen
  (gen/let [coin (gen/elements ["BTC" "ETH" "xyz:GOLD" "HYPE/USDC"])
            keep-coin? gen/boolean
            keep-symbol? gen/boolean
            keep-base? gen/boolean]
    {:ctx-coin coin
     :market (cond-> {}
               keep-coin? (assoc :coin coin)
               keep-symbol? (assoc :symbol (str coin "-X"))
               keep-base? (assoc :base coin))}))

(deftest active-asset-icon-market-always-carries-coin-and-symbol-property-test
  (let [property
        (prop/for-all [{:keys [ctx-coin market]} partial-market-gen]
          (let [row-vm (active-asset-vm/active-asset-row-vm {:coin ctx-coin} market {} {})
                icon-market (:icon-market row-vm)]
            (and (seq (:coin icon-market))
                 (seq (:symbol icon-market))
                 (= ctx-coin (:coin icon-market))
                 (= (or (:symbol market) ctx-coin) (:symbol icon-market)))))
        result (tc/quick-check 100 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
