(ns hyperopen.domain.trading.market-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.domain.trading.core :as core]
            [hyperopen.domain.trading.market :as market]
            [hyperopen.order.submit-answer :as submit-answer]
            [hyperopen.state.trading :as trading]
            [hyperopen.views.account-info.projections.balances :as balances]))

(defn- pow10 [n]
  (js/Math.pow 10 n))

(defn- fraction-digit-count [s]
  (if-let [idx (str/index-of s ".")]
    (- (count s) idx 1)
    0))

(defn- exact-decimal-text [mantissa exponent]
  (let [digits (str mantissa)
        padded (str (apply str (repeat (max 0 (- (inc exponent) (count digits))) "0")) digits)
        split-at-idx (- (count padded) exponent)]
    [(subs padded 0 split-at-idx) (subs padded split-at-idx)]))

(defn- truncated-decimal-oracle [mantissa exponent decimals]
  (let [[whole fraction] (exact-decimal-text mantissa exponent)
        kept-fraction (str/replace (subs fraction 0 (min decimals (count fraction))) #"0+$" "")
        kept-whole (let [trimmed (str/replace whole #"^0+" "")]
                     (if (seq trimmed) trimmed "0"))]
    (when-not (and (= "0" kept-whole) (empty? kept-fraction))
      (if (seq kept-fraction)
        (str kept-whole "." kept-fraction)
        kept-whole))))

(def ^:private sz-decimals-gen
  (gen/choose 0 8))

(def ^:private exact-size-input-gen
  (gen/bind (gen/tuple sz-decimals-gen (gen/large-integer* {:min 1 :max 9999999999}))
            (fn [[decimals mantissa]]
              (gen/tuple (gen/return decimals)
                         (gen/return mantissa)
                         (gen/choose (max 0 (- (count (str mantissa)) (- 12 decimals))) 12)))))

(deftest base-size-string-truncates-to-sz-decimals-never-rounds-up-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[decimals mantissa exponent] exact-size-input-gen]
                  (let [value (/ mantissa (pow10 exponent))
                        context {:market {:szDecimals decimals}}]
                    (= (truncated-decimal-oracle mantissa exponent decimals)
                       (market/base-size-string context value)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private positive-price-gen
  (gen/one-of
   [(gen/fmap (fn [[mantissa exponent]]
                (* mantissa (pow10 exponent)))
              (gen/tuple (gen/double* {:min 1 :max 9.999 :NaN? false :infinite? false})
                         (gen/choose -6 6)))
    (gen/fmap (fn [n] (/ n 100)) (gen/choose 1 20000))
    (gen/choose 1 200000)]))

(def ^:private perp-sizing-case-gen
  (gen/hash-map :decimals (gen/choose 0 8)
                :available (gen/double* {:min 1 :max 1000000 :NaN? false :infinite? false})
                :price positive-price-gen
                :leverage (gen/choose 1 40)
                :percent (gen/choose 1 100)
                :side (gen/elements [:buy :sell])))

(defn- perp-sizing-context [{:keys [decimals available price]}]
  {:active-asset "BTC"
   :market {:coin "BTC" :market-type :perp :szDecimals decimals :maxLeverage 40}
   :orderbook {:bids [{:px (str price) :sz "1"}]
               :asks [{:px (str price) :sz "1"}]}
   :clearinghouse {:withdrawable (str available)}})

(def ^:private float-forgiveness-relative-overshoot 3e-12)

(def ^:private double-spacing-relative-allowance (* 2 js/Number.EPSILON))

(defn- within-truncation-of? [requested decimals size-text]
  (let [tick (pow10 (- decimals))
        size (core/parse-num size-text)]
    (and (string? size-text)
         (<= (fraction-digit-count size-text) decimals)
         (pos? size)
         (<= size (* requested (+ 1 float-forgiveness-relative-overshoot)))
         (< (- requested size) (+ (* tick (+ 1 1e-9))
                                  (* requested double-spacing-relative-allowance))))))

(deftest base-size-string-never-exceeds-value-beyond-float-forgiveness-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [decimals sz-decimals-gen
                               value (gen/double* {:min 1e-9 :max 1000000 :NaN? false :infinite? false})]
                  (let [tick (pow10 (- decimals))
                        size-text (market/base-size-string {:market {:szDecimals decimals}} value)]
                    (cond
                      (< value (* tick (- 1 1e-9))) (nil? size-text)
                      (< value (* tick (+ 1 1e-9))) true
                      :else (within-truncation-of? value decimals size-text)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- notional-text-matches? [expected-notional size-display]
  (let [display (core/parse-num size-display)]
    (and (number? display)
         (<= (fraction-digit-count size-display) 2)
         (<= (js/Math.abs (- display expected-notional))
             (+ 0.005 (* expected-notional 1e-9))))))

(deftest apply-size-percent-quantizes-without-exceeding-requested-size-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [decimals available leverage percent side] :as sizing-case} perp-sizing-case-gen]
                  (let [context (perp-sizing-context sizing-case)
                        form {:type :market
                              :side side
                              :ui-leverage (core/normalize-ui-leverage context leverage)}
                        intended (market/size-from-percent context form percent)
                        tick (pow10 (- decimals))
                        next-form (market/apply-size-percent context form percent)]
                    (or (not (number? intended))
                        (< intended (* tick (+ 1 1e-9)))
                        (and (within-truncation-of? intended decimals (:size next-form))
                             (notional-text-matches? (* available leverage (/ percent 100))
                                                     (:size-display next-form)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest apply-size-percent-zero-clears-size-and-notional-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [leverage side] :as sizing-case} perp-sizing-case-gen
                               stale-size (gen/fmap str (gen/choose 1 1000))]
                  (let [context (perp-sizing-context sizing-case)
                        form {:type :market
                              :side side
                              :size stale-size
                              :size-display stale-size
                              :ui-leverage leverage}
                        next-form (market/apply-size-percent context form 0)]
                    (and (= "" (:size next-form))
                         (= "" (:size-display next-form))
                         (= 0 (:size-percent next-form))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private junk-level-gen
  (gen/elements [{:px "abc"} {:px "0"} {:px "-3.5"} {:px nil} {} {:px ""} {:px "  "}]))

(def ^:private priced-levels-gen
  (gen/bind (gen/tuple (gen/vector positive-price-gen 0 6)
                       (gen/vector junk-level-gen 0 3))
            (fn [[prices junk]]
              (gen/fmap (fn [levels] [prices levels])
                        (gen/shuffle (into (mapv (fn [px] {:px (str px) :sz "1"}) prices)
                                           junk))))))

(defn- book-context [bid-levels ask-levels]
  {:active-asset "BTC"
   :market {:coin "BTC" :market-type :perp :szDecimals 4}
   :orderbook {:bids bid-levels :asks ask-levels}})

(deftest best-bid-and-ask-are-book-extremes-regardless-of-level-order-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[bid-prices bid-levels] priced-levels-gen
                               [ask-prices ask-levels] priced-levels-gen]
                  (let [context (book-context bid-levels ask-levels)]
                    (and (= (when (seq bid-prices) (apply max bid-prices))
                            (market/best-bid-price context))
                         (= (when (seq ask-prices) (apply min ask-prices))
                            (market/best-ask-price context))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- tick-valid-mid?
  "`text` is the midpoint `expected` cut down to a price the venue accepts: at
   most `decimals` places and five significant figures, never above the
   midpoint and less than one tick or significant step below it. nil only when
   the midpoint is under one tick."
  [text expected decimals]
  (let [tick (js/Math.pow 10 (- decimals))
        px (some-> text core/parse-num)]
    (if (number? px)
      (and (<= px (* expected (+ 1 1e-12)))
           (< (- expected px) (+ (max tick (* expected 1e-4)) (* expected 1e-12))))
      (< expected tick))))

(deftest mid-price-string-is-midpoint-of-best-quotes-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[bid-prices bid-levels] priced-levels-gen
                               [ask-prices ask-levels] priced-levels-gen
                               side (gen/elements [:buy :sell])]
                  (let [context (book-context bid-levels ask-levels)
                        mid-text (market/mid-price-string context {:type :limit :side side})]
                    (if (and (seq bid-prices) (seq ask-prices))
                      (let [expected (/ (+ (apply max bid-prices) (apply min ask-prices)) 2)]
                        (and (or (string? mid-text) (nil? mid-text))
                             (tick-valid-mid? mid-text expected 2)))
                      (nil? mid-text)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private amount-gen
  (gen/double* {:min -500 :max 100000 :NaN? false :infinite? false}))

(def ^:private amount-value-gen
  (gen/one-of [amount-gen (gen/fmap str amount-gen)]))

(def ^:private usdc-balance-gen
  (gen/hash-map :coin (gen/elements ["USDC" "USDC" "USDCx"])
                :total amount-value-gen
                :hold (gen/one-of [(gen/return nil) amount-value-gen])
                :available (gen/one-of [(gen/return nil) (gen/return nil) amount-value-gen])))

(def ^:private other-balance-gen
  (gen/hash-map :coin (gen/elements ["HYPE" "UBTC" "PURR" "USDT0" "USDE"])
                :total amount-value-gen
                :hold amount-value-gen))

(def ^:private account-funds-gen
  (gen/hash-map :mode (gen/elements [:unified :classic nil])
                :usdc-balance (gen/one-of [(gen/return nil) usdc-balance-gen])
                :others-before (gen/vector other-balance-gen 0 3)
                :others-after (gen/vector other-balance-gen 0 2)
                :withdrawable (gen/one-of [(gen/return nil) amount-value-gen])
                :account-value amount-value-gen
                :margin-used amount-value-gen))

(defn- funds-balances [{:keys [usdc-balance others-before others-after]}]
  (vec (concat others-before
               (when usdc-balance [(into {} (remove (comp nil? val)) usdc-balance)])
               others-after)))

(defn- funds-clearinghouse [{:keys [withdrawable account-value margin-used]}]
  (cond-> {:marginSummary {:accountValue account-value
                           :totalMarginUsed margin-used}}
    (some? withdrawable) (assoc :withdrawable withdrawable)))

(defn- as-number [value]
  (if (string? value) (js/parseFloat value) value))

(defn- expected-available-to-trade
  [{:keys [mode usdc-balance withdrawable account-value margin-used]}]
  (let [spot-usdc (when (and (= :unified mode) usdc-balance)
                    (if (some? (:available usdc-balance))
                      (as-number (:available usdc-balance))
                      (- (as-number (:total usdc-balance))
                         (or (as-number (:hold usdc-balance)) 0))))]
    (max 0 (cond
             (some? spot-usdc) spot-usdc
             (some? withdrawable) (as-number withdrawable)
             :else (- (as-number account-value) (as-number margin-used))))))

(defn- approx= [a b]
  (<= (js/Math.abs (- a b)) (* 1e-9 (max 1 (js/Math.abs a) (js/Math.abs b)))))

(deftest available-to-trade-unified-mode-reads-spot-usdc-balance-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [funds account-funds-gen]
                  (let [context {:active-asset "BTC"
                                 :market {:coin "BTC" :market-type :perp}
                                 :account {:mode (:mode funds)}
                                 :spot {:clearinghouse-state {:balances (funds-balances funds)}}
                                 :clearinghouse (funds-clearinghouse funds)}
                        available (market/available-to-trade context)]
                    (and (>= available 0)
                         (approx= (expected-available-to-trade funds) available)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest state-available-to-trade-threads-account-and-spot-into-context-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [funds account-funds-gen]
                  (let [state {:active-asset "BTC"
                               :active-market {:coin "BTC" :market-type :perp :szDecimals 4 :maxLeverage 40}
                               :account {:mode (:mode funds)}
                               :spot {:clearinghouse-state {:balances (funds-balances funds)}}
                               :webdata2 {:clearinghouseState (funds-clearinghouse funds)}}]
                    (approx= (expected-available-to-trade funds)
                             (trading/available-to-trade state)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private usdc-valuation-case-gen
  (gen/hash-map :usdc-index (gen/choose 0 5)
                :with-universe? gen/boolean
                :with-asset-ctxs? gen/boolean
                :unified? gen/boolean
                :total (gen/double* {:min 0.01 :max 1000000 :NaN? false :infinite? false})))

(deftest usdc-spot-balance-is-valued-at-par-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [usdc-index with-universe? with-asset-ctxs? unified? total]} usdc-valuation-case-gen]
                  (let [hype-index (+ usdc-index 1)
                        spot-meta (cond-> {:tokens [{:name "USDC" :index usdc-index :weiDecimals 8}
                                                    {:name "HYPE" :index hype-index :weiDecimals 8}]}
                                    with-universe? (assoc :universe [{:name "@1" :tokens [hype-index usdc-index] :index 0}]))
                        webdata2 (cond-> {}
                                   with-asset-ctxs? (assoc :spotAssetCtxs [{:markPx "25"}]))
                        spot-data {:meta spot-meta
                                   :clearinghouse-state {:balances [{:coin "USDC" :token usdc-index
                                                                     :total (str total) :hold "0"}]}}
                        rows (balances/build-balance-rows webdata2 spot-data (when unified? {:mode :unified}))
                        usdc-row (some #(when (= "USDC" (:selection-coin %)) %) rows)]
                    (and (some? usdc-row)
                         (approx= total (:usdc-value usdc-row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private slippage-input-gen
  (gen/one-of
   [(gen/return [:missing nil])
    (gen/elements [[:blank ""] [:blank "   "] [:junk "abc"]])
    (gen/fmap (fn [n] [:number n])
              (gen/double* {:min -50 :max 150 :NaN? false :infinite? false}))
    (gen/fmap (fn [n] [:number (str n)])
              (gen/double* {:min -50 :max 150 :NaN? false :infinite? false}))]))

(def ^:private market-order-default-slippage-pct 5)

(defn- effective-slippage-pct [[kind value]]
  (if (= :number kind)
    (-> (as-number value) (max 0) (min 100))
    market-order-default-slippage-pct))

(defn- significant-digit-count [price-text]
  (let [digits (str/replace price-text "." "")
        without-leading (str/replace digits #"^0+" "")]
    (count (if (str/includes? price-text ".")
             without-leading
             (str/replace without-leading #"0+$" "")))))

(def ^:private market-order-case-gen
  (gen/hash-map :decimals (gen/choose 0 5)
                :market-type (gen/elements [:perp :spot])
                :side (gen/elements [:buy :sell])
                :best-price positive-price-gen
                :slippage slippage-input-gen))

(defn- market-order-context [{:keys [decimals market-type best-price]}]
  {:active-asset "BTC"
   :market {:coin "BTC" :market-type market-type :szDecimals decimals}
   :orderbook {:bids [{:px (str best-price) :sz "1"}]
               :asks [{:px (str best-price) :sz "1"}]}})

(defn- market-price-within-venue-rules?
  [{:keys [decimals market-type side best-price]} slippage-pct price-text]
  (let [max-decimals (max 0 (- (if (= :spot market-type) 8 6) decimals))
        tick (pow10 (- max-decimals))
        adjusted (* best-price (if (= :buy side)
                                 (+ 1 (/ slippage-pct 100))
                                 (- 1 (/ slippage-pct 100))))]
    (if (nil? price-text)
      (< adjusted (* tick (+ 1 1e-6)))
      (let [price (core/parse-num price-text)]
        (and (pos? price)
             (<= (fraction-digit-count price-text) max-decimals)
             (if (= adjusted (js/Math.trunc adjusted))
               (= price adjusted)
               (<= (significant-digit-count price-text) 5))
             (<= price (* adjusted (+ 1 1e-11)))
             (>= price (- (* (- adjusted tick) (- 1 1e-4))
                          (* adjusted 1e-11))))))))

(deftest apply-market-price-truncates-to-tick-and-sig-figs-within-slippage-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [side slippage] :as order-case} market-order-case-gen]
                  (let [[kind value] slippage
                        form (cond-> {:type :market :side side}
                               (not= :missing kind) (assoc :slippage value))
                        next-form (market/apply-market-price (market-order-context order-case) form)]
                    (market-price-within-venue-rules? order-case
                                                      (effective-slippage-pct slippage)
                                                      (:price next-form)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest apply-market-price-keeps-every-digit-of-integer-prices-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [integer-price (gen/choose 100000 9999999)
                               decimals (gen/choose 0 5)
                               market-type (gen/elements [:perp :spot])
                               side (gen/elements [:buy :sell])
                               zero-slippage (gen/one-of [(gen/elements [0 "0" "0.0"])
                                                          (gen/choose -50 -1)])]
                  (let [context (market-order-context {:decimals decimals
                                                       :market-type market-type
                                                       :best-price integer-price})
                        next-form (market/apply-market-price context {:type :market
                                                                      :side side
                                                                      :slippage zero-slippage})]
                    (= (str integer-price) (:price next-form)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest default-ticket-slippage-is-the-market-default-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [order-case market-order-case-gen]
                  (let [form (assoc (trading/default-order-form)
                                    :type :market
                                    :side (:side order-case))
                        next-form (market/apply-market-price (market-order-context order-case) form)]
                    (market-price-within-venue-rules? order-case
                                                      market-order-default-slippage-pct
                                                      (:price next-form)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private submit-status-gen
  (gen/one-of
   [(gen/return [:ok "success"])
    (gen/fmap (fn [oid] [:ok {:resting {:oid oid}}]) gen/nat)
    (gen/fmap (fn [oid] [:ok {:filled {:totalSz "1" :avgPx "10" :oid oid}}]) gen/nat)
    (gen/return [:ok {:error "   "}])
    (gen/elements [[:error {:error "Insufficient margin"}]
                   [:error {:error {:message "Order price too far from oracle"}}]
                   [:error {:error {:code 7}}]])]))

(def ^:private submit-response-shape-gen
  (gen/one-of
   [(gen/fmap (fn [tagged] [:statuses tagged]) (gen/vector submit-status-gen 0 6))
    (gen/fmap (fn [entry] [:status [entry]]) submit-status-gen)
    (gen/return [:none []])]))

(defn- submit-response [top-level-ok? [shape tagged]]
  {:status (if top-level-ok? "ok" "err")
   :response {:data (case shape
                      :statuses {:statuses (mapv second tagged)}
                      :status {:status (second (first tagged))}
                      :none {})}})

(deftest submit-outcome-reports-per-order-errors-property-test
  (let [request {:action {:type "order" :grouping "na"}}
        result (tc/quick-check
                200
                (prop/for-all [[_ tagged :as shaped] submit-response-shape-gen
                               top-level-ok? gen/boolean]
                  (let [resp (submit-response top-level-ok? shaped)
                        error-positions (keep-indexed (fn [idx [kind _]]
                                                        (when (= :error kind) (inc idx)))
                                                      tagged)
                        error-count (count error-positions)
                        expected-success-count (- (count tagged) error-count)
                        {:keys [ok? success-count error-text toast-message]}
                        (submit-answer/outcome (fn [_] "exchange rejected") request resp)]
                    (cond
                      (not top-level-ok?)
                      (and (false? ok?) (zero? success-count))

                      (zero? error-count)
                      (and (true? ok?)
                           (= expected-success-count success-count))

                      :else
                      (and (false? ok?)
                           (= expected-success-count success-count)
                           (every? (fn [position]
                                     (str/includes? (str error-text) (str "Order " position ": ")))
                                   error-positions)
                           (= (if (pos? expected-success-count)
                                "Order partially placed"
                                "Order not placed")
                              (:headline toast-message)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
