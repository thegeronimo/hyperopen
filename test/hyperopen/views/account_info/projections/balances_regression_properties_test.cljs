(ns hyperopen.views.account-info.projections.balances-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.history.surface-actions :as surface-actions]
            [hyperopen.views.account-equity.metrics :as equity-metrics]
            [hyperopen.views.account-info.projections.balances :as balances]
            [hyperopen.views.account-info.tabs.balances.shared :as balances-shared]
            [hyperopen.views.account-info.vm :as vm]))

(defn- cents->text
  [cents]
  (let [whole (quot cents 100)
        fraction (mod cents 100)]
    (str whole "." (when (< fraction 10) "0") fraction)))

(defn- render-cents
  [cents style]
  (case style
    :text (cents->text cents)
    :number (/ cents 100)))

(def ^:private render-style-gen
  (gen/elements [:text :number]))

(defn- close-to?
  ([actual expected]
   (close-to? actual expected (max 1 (js/Math.abs expected))))
  ([actual expected scale]
   (and (number? actual)
        (<= (js/Math.abs (- actual expected)) (* 1e-9 scale)))))

(def ^:private cents-gen
  (gen/choose 0 100000000))

(def ^:private positive-cents-gen
  (gen/choose 1 100000000))

(def ^:private coin-gen
  (gen/fmap (fn [[head tail]]
              (let [coin (apply str head tail)]
                (if (str/starts-with? coin "USDC") (str "X" coin) coin)))
            (gen/tuple (gen/elements (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZ"))
                       (gen/vector (gen/elements (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")) 0 6))))

(defn- row-where
  [rows k v]
  (some #(when (= v (get % k)) %) rows))

(deftest perps-usdc-available-is-account-value-minus-margin-used-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [a-cents cents-gen
                               m-cents cents-gen
                               w-cents cents-gen
                               a-style render-style-gen
                               m-style render-style-gen
                               w-style render-style-gen
                               account (gen/elements [nil {:mode :classic} {:mode :unified}])]
                  (let [webdata2 {:clearinghouseState
                                  {:marginSummary {:accountValue (render-cents a-cents a-style)
                                                   :totalMarginUsed (render-cents m-cents m-style)}
                                   :withdrawable (render-cents w-cents w-style)}}
                        rows (balances/build-balance-rows webdata2 nil account)
                        row-key (if (= :unified (:mode account)) "unified-usdc-fallback" "perps-usdc")
                        row (row-where rows :key row-key)
                        account-value (/ a-cents 100)
                        available (/ (- a-cents m-cents) 100)]
                    (if (and (zero? a-cents) (zero? m-cents))
                      (nil? row)
                      (and (some? row)
                           (close-to? (:total-balance row) account-value)
                           (close-to? (:usdc-value row) account-value)
                           (close-to? (:available-balance row) available))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private numeric-sort-columns
  {"Total Balance" :total-balance
   "Available Balance" :available-balance
   "USDC Value" :usdc-value
   "PNL (ROE %)" :pnl-value})

(def ^:private sortable-row-gen
  (gen/let [total cents-gen
            available cents-gen
            usdc cents-gen
            pnl (gen/choose -100000000 100000000)
            styles (gen/vector render-style-gen 4)]
    (let [[s1 s2 s3 s4] styles]
      {:total-balance (render-cents total s1)
       :available-balance (render-cents available s2)
       :usdc-value (render-cents usdc s3)
       :pnl-value (if (= :text s4) (str (/ pnl 100)) (/ pnl 100))})))

(deftest balances-numeric-column-sort-orders-rows-by-value-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [row-values (gen/vector sortable-row-gen 0 8)
                               column (gen/elements (keys numeric-sort-columns))
                               direction (gen/elements [:asc :desc])]
                  (let [rows (vec (map-indexed (fn [i row]
                                                 (assoc row :key (str "spot-" i) :coin (str "TK" i)))
                                               row-values))
                        sorted (balances-shared/sort-balances-by-column rows column direction)
                        values (map #(js/parseFloat (str (get % (numeric-sort-columns column)))) sorted)]
                    (and (= (set rows) (set sorted))
                         (= (count rows) (count sorted))
                         (if (= :asc direction)
                           (apply <= js/Number.NEGATIVE_INFINITY values)
                           (apply >= js/Number.POSITIVE_INFINITY values))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private usdc-row-variants
  [{:key "perps-usdc" :coin "USDC (Perps)"}
   {:key "spot-0" :coin "USDC (Spot)"}
   {:key "hyperevm-usdc" :coin "USDC" :location :hyperevm}])

(def ^:private coin-sortable-rows-gen
  (gen/let [usdc-rows (gen/fmap (fn [picks] (vec (keep-indexed #(when %2 (nth usdc-row-variants %1)) picks)))
                                (gen/vector gen/boolean 3))
            coins (gen/fmap distinct (gen/vector coin-gen 0 6))
            evm-twins (gen/vector gen/boolean 6)
            seed (gen/choose 0 1000000)]
    (let [core-rows (map (fn [coin] {:key (str "spot-" coin) :coin coin}) coins)
          evm-rows (keep (fn [[coin twin?]]
                           (when twin? {:key (str "hyperevm-" coin) :coin coin :location :hyperevm}))
                         (map vector coins evm-twins))
          rows (vec (concat usdc-rows core-rows evm-rows))]
      (vec (sort-by #(hash [seed (:key %)]) rows)))))

(defn- location-rank
  [row]
  (if (= :hyperevm (:location row)) 1 0))

(defn- expected-coin-sort-order
  [rows direction]
  (let [directed (fn [cmp] (if (= :desc direction) (- cmp) cmp))
        usdc? #(str/starts-with? (:coin %) "USDC")
        usdc-cmp (fn [a b]
                   (let [location-cmp (compare (location-rank a) (location-rank b))]
                     (if (zero? location-cmp)
                       (directed (compare (:coin a) (:coin b)))
                       location-cmp)))
        other-cmp (fn [a b]
                    (let [coin-cmp (directed (compare (:coin a) (:coin b)))]
                      (if (zero? coin-cmp)
                        (compare (location-rank a) (location-rank b))
                        coin-cmp)))]
    (concat (sort usdc-cmp (filter usdc? rows))
            (sort other-cmp (remove usdc? rows)))))

(deftest balances-coin-column-sort-orders-rows-lexically-in-direction-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows coin-sortable-rows-gen
                               direction (gen/elements [:asc :desc])]
                  (= (map :key (expected-coin-sort-order rows direction))
                     (map :key (balances-shared/sort-balances-by-column rows "Coin" direction)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private balance-sort-column-gen
  (gen/elements ["Coin" "Total Balance" "Available Balance" "USDC Value" "PNL (ROE %)"]))

(deftest balances-sort-click-toggles-direction-only-on-same-ascending-column-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [current-column (gen/one-of [(gen/return nil) balance-sort-column-gen])
                               current-direction (gen/elements [:asc :desc])
                               clicked balance-sort-column-gen]
                  (let [state {:account-info {:balances-sort {:column current-column
                                                              :direction current-direction}}}
                        expected-direction (if (and (= clicked current-column) (= :asc current-direction))
                                             :desc
                                             :asc)]
                    (= [[:effects/save [:account-info :balances-sort]
                         {:column clicked :direction expected-direction}]]
                       (surface-actions/sort-balances state clicked)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private usdc-token-ref-gen
  (gen/one-of [(gen/return nil)
               (gen/return 0)
               (gen/return "0")
               (gen/choose 0 500)
               (gen/fmap str (gen/choose 0 500))]))

(def ^:private priceless-spot-meta-gen
  (gen/frequency [[3 (gen/return nil)]
                  [2 (gen/return {})]
                  [2 (gen/return {:tokens [] :universe []})]
                  [2 (gen/return {:tokens [{:index 1 :name "HYPE"}] :universe []})]
                  [1 (gen/return {:tokens [{:index 0 :name "USDC"}] :universe []})]]))

(deftest usdc-spot-balance-is-valued-at-par-without-price-data-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [t-cents (gen/choose 0 10000000000)
                               hold-pct (gen/choose 0 100)
                               coin (gen/elements ["USDC" "USDC0"])
                               token usdc-token-ref-gen
                               spot-meta priceless-spot-meta-gen
                               market-by-key (gen/elements [nil {}])
                               account (gen/elements [nil {:mode :classic} {:mode :unified}])]
                  (let [hold-cents (quot (* t-cents hold-pct) 100)
                        spot-data {:meta spot-meta
                                   :clearinghouse-state {:balances [{:coin coin
                                                                     :token token
                                                                     :total (cents->text t-cents)
                                                                     :hold (cents->text hold-cents)}]}}
                        rows (balances/build-balance-rows {} spot-data account market-by-key)
                        row (row-where rows :selection-coin coin)]
                    (if (zero? t-cents)
                      (nil? row)
                      (and (some? row)
                           (close-to? (:usdc-value row) (/ t-cents 100)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private entry-notional-key-gen
  (gen/elements [:entryNtl :entryNotional :entryNtlUsd :entryNtlUSDC :entryValue :entry]))

(def ^:private mark-field-gen
  (gen/elements [:mark-number :mark-text :mark-raw-text]))

(defn- mark-fields
  [mark-cents field]
  (case field
    :mark-number {:mark (/ mark-cents 100)}
    :mark-text {:mark (cents->text mark-cents)}
    :mark-raw-text {:markRaw (cents->text mark-cents)}))

(defn- coin-keyed-spot-market
  [coin shape mark-cents field sz-decimals]
  (merge {:market-type :spot :szDecimals sz-decimals}
         (mark-fields mark-cents field)
         (case shape
           :base-quote {:coin (str coin "/USDC") :base coin :quote "USDC"}
           :symbol {:coin (str coin "/USDC") :symbol (str coin "/USDC")}
           :inverted-base-quote {:coin (str "USDC/" coin) :base "USDC" :quote coin}
           :inverted-symbol {:coin (str "USDC/" coin) :symbol (str "USDC/" coin)})))

(defn- shape-price
  [shape mark-cents]
  (let [mark (/ mark-cents 100)]
    (if (#{:inverted-base-quote :inverted-symbol} shape)
      (/ 1 mark)
      mark)))

(def ^:private coin-priced-case-gen
  (gen/let [coin coin-gen
            t-cents positive-cents-gen
            mark-cents (gen/choose 1 10000000)
            e-cents positive-cents-gen
            entry-key entry-notional-key-gen
            entry-style render-style-gen
            field mark-field-gen
            shape (gen/elements [:base-quote :symbol :inverted-base-quote :inverted-symbol])
            sz-decimals (gen/choose 0 8)
            token-by-name? gen/boolean]
    (let [balance (cond-> {:coin coin
                           :total (cents->text t-cents)
                           :hold "0"
                           entry-key (render-cents e-cents entry-style)}
                    token-by-name? (assoc :token coin))]
      {:coin coin
       :t (/ t-cents 100)
       :entry (/ e-cents 100)
       :price (shape-price shape mark-cents)
       :sz-decimals (when (#{:base-quote :symbol} shape) sz-decimals)
       :spot-data {:meta nil
                   :clearinghouse-state {:balances [balance]}}
       :market-by-key {(str "spot:" coin "/USDC")
                       (coin-keyed-spot-market coin shape mark-cents field sz-decimals)}})))

(defn- priced-row-matches?
  [row {:keys [t entry price]}]
  (let [usdc (* t price)
        pnl (- usdc entry)]
    (and (some? row)
         (close-to? (:usdc-value row) usdc)
         (close-to? (:pnl-value row) pnl (max 1 (js/Math.abs usdc) entry))
         (close-to? (:pnl-pct row) (* 100 (/ (:pnl-value row) entry))))))

(deftest spot-balance-priced-from-market-mark-without-asset-ctxs-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [coin spot-data market-by-key sz-decimals] :as case*} coin-priced-case-gen]
                  (let [rows (balances/build-balance-rows {} spot-data nil market-by-key)
                        row (row-where rows :selection-coin coin)]
                    (and (priced-row-matches? row case*)
                         (= (str "spot-" coin) (:key row))
                         (= sz-decimals (:amount-decimals row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest spot-balance-without-any-price-never-fabricates-value-or-pnl-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [coin spot-data]} coin-priced-case-gen
                               other-coin coin-gen]
                  (let [unrelated (if (= other-coin coin)
                                    {}
                                    {(str "spot:" other-coin "/USDC") {:market-type :spot
                                                                       :coin (str other-coin "/USDC")
                                                                       :base other-coin
                                                                       :quote "USDC"
                                                                       :mark 1}})
                        rows (balances/build-balance-rows {} spot-data nil unrelated)
                        row (row-where rows :selection-coin coin)]
                    (and (some? row)
                         (nil? (:usdc-value row))
                         (nil? (:pnl-value row))
                         (nil? (:pnl-pct row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private token-ref-format-gen
  (gen/elements [:int :text :at :padded-at :padded-text]))

(defn- token-ref
  [index fmt]
  (case fmt
    :int index
    :text (str index)
    :at (str "@" index)
    :padded-at (str " @" index " ")
    :padded-text (str "  " index " ")))

(def ^:private token-priced-case-gen
  (gen/let [coin coin-gen
            token-index (gen/choose 1 300)
            pair-index (gen/choose 0 300)
            inverted? gen/boolean
            bare-pair-name? gen/boolean
            fmt token-ref-format-gen
            t-cents positive-cents-gen
            mark-cents (gen/choose 1 10000000)
            ctx-cents (gen/choose 1 10000000)
            ctx? gen/boolean
            e-cents positive-cents-gen
            entry-key entry-notional-key-gen
            field mark-field-gen]
    (let [pair-name (if bare-pair-name? (str pair-index) (str "@" pair-index))
          pair-px (/ (if ctx? ctx-cents mark-cents) 100)]
      {:coin coin
       :token-index token-index
       :t (/ t-cents 100)
       :entry (/ e-cents 100)
       :price (if inverted? (/ 1 pair-px) pair-px)
       :webdata2 (if ctx?
                   {:spotAssetCtxs (assoc (vec (repeat (inc pair-index) nil))
                                          pair-index
                                          {:markPx (cents->text ctx-cents)})}
                   {})
       :spot-data {:meta {:tokens [{:index 0 :name "USDC"}
                                   {:index token-index :name coin}]
                          :universe [{:name pair-name :index pair-index :tokens (if inverted? [0 token-index] [token-index 0])}]}
                   :clearinghouse-state {:balances [{:coin coin
                                                     :token (token-ref token-index fmt)
                                                     :total (cents->text t-cents)
                                                     :hold "0"
                                                     entry-key (cents->text e-cents)}]}}
       :market-by-key {(str "spot:@" pair-index) (mark-fields mark-cents field)}})))

(deftest spot-balance-priced-by-token-pair-mark-with-ctx-precedence-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [coin token-index webdata2 spot-data market-by-key] :as case*} token-priced-case-gen]
                  (let [rows (balances/build-balance-rows webdata2 spot-data nil market-by-key)
                        row (row-where rows :selection-coin coin)]
                    (and (priced-row-matches? row case*)
                         (= (str "spot-" token-index) (:key row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- account-state
  [spot-data market-by-key]
  {:account-info {:selected-tab :balances}
   :asset-selector {:market-by-key market-by-key}
   :webdata2 {}
   :orders {:open-orders [] :open-orders-snapshot [] :open-orders-snapshot-by-dex {} :order-history []}
   :spot spot-data
   :account {:mode :classic}
   :perp-dex-clearinghouse {}})

(deftest account-views-value-spot-balances-from-market-catalog-property-test
  (let [result (tc/quick-check
                60
                (prop/for-all [{:keys [coin spot-data market-by-key t price] :as case*} coin-priced-case-gen]
                  (vm/reset-account-info-vm-cache!)
                  (equity-metrics/reset-account-equity-metrics-cache!)
                  (let [state (account-state spot-data market-by-key)
                        vm-row (row-where (:balance-rows (vm/account-info-vm state)) :selection-coin coin)
                        metrics (equity-metrics/account-equity-metrics state)]
                    (and (priced-row-matches? vm-row case*)
                         (close-to? (:spot-equity metrics) (* t price))))))]
    (vm/reset-account-info-vm-cache!)
    (equity-metrics/reset-account-equity-metrics-cache!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
