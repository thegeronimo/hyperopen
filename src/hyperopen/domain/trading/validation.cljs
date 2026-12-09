(ns hyperopen.domain.trading.validation
  (:require [clojure.string :as str]
            [hyperopen.domain.trading.core :as core]
            [hyperopen.domain.trading.market :as market]))

(def ^:private validation-error-specs
  {:order/size-invalid {:message "Size must be greater than 0."
                        :fields [:size]}
   :order/price-required {:message "Price is required for limit orders."
                          :fields [:price]}
   :order/trigger-required {:message "Trigger price is required for stop/take orders."
                            :fields [:trigger-px]}
   :scale/inputs-invalid {:message "Scale orders need start/end prices and count between 2 and 100."
                          :fields [:scale-start :scale-end :scale-count]}
   :scale/skew-invalid {:message "Scale skew must be greater than 0 and at most 100."
                        :fields []}
   :scale/endpoint-notional-too-small {:message "Every scale order must be at least 10 in order value."
                                       :fields []}
   :twap/runtime-invalid {:message "TWAP runtime must be between 5 minutes and 7 days."
                          :fields []}
   :twap/order-notional-too-small {:message "A TWAP order must be at least 100 USDC in total order value."
                                   :fields [:size]}
   :twap/trigger-price-invalid {:message "TWAP trigger price must be greater than 0."
                                :fields []}
   :twap/stop-price-invalid {:message "TWAP max/min price must be greater than 0."
                             :fields []}
   :tpsl/tp-trigger-required {:message "TP trigger price is required when TP is enabled."
                              :fields [:tp-trigger]}
   :tpsl/sl-trigger-required {:message "SL trigger price is required when SL is enabled."
                              :fields [:sl-trigger]}
   :tpsl/tp-wrong-side {:message "Take profit trigger must be above the entry price for a buy and below it for a sell."
                        :fields [:tp-trigger]}
   :tpsl/sl-wrong-side {:message "Stop loss trigger must be below the entry price for a buy and above it for a sell."
                        :fields [:sl-trigger]}
   :spot/insufficient-usdc {:message "Not enough USDC available to buy this size."
                            :fields [:size]}
   :spot/insufficient-base-balance {:message "Not enough balance to sell this size."
                                    :fields [:size]}})

(defn- validation-error [code]
  (when-let [spec (get validation-error-specs code)]
    (assoc spec :code code)))

(defn validation-error-message [error]
  (let [code (cond
               (keyword? error) error
               (map? error) (:code error)
               :else nil)]
    (or (get-in validation-error-specs [code :message])
        "Invalid order form.")))

(defn- invalid-positive? [value]
  (or (nil? value)
      (<= value 0)))

(def ^:private complete-decimal-pattern
  #"^\+?(\d+(\.\d*)?|\.\d+)$")

(defn- parse-price-num
  "Parse a price or trigger field only when it is a complete finite decimal.
   Text that parseFloat would read only a prefix of, such as \"1,50\" or
   \"95abc\", and non-finite numbers yield nil so validation rejects them."
  [value]
  (cond
    (number? value) (when (js/isFinite value) value)
    (string? value) (let [s (str/trim value)]
                      (when (re-matches complete-decimal-pattern s)
                        (core/parse-num s)))
    :else nil))

(defn- require-size-error [{:keys [size]}]
  (cond-> []
    (invalid-positive? size)
    (conj (validation-error :order/size-invalid))))

(def ^:private trigger-entry-types
  #{:stop-market :take-market})

(defn- tpsl-entry-price
  [context form order-type trigger]
  (if (contains? trigger-entry-types order-type)
    trigger
    (market/reference-price context form)))

(defn- tpsl-side-errors
  "TP must sit on the profitable side of the entry and SL on the protective
   side, as the position TP/SL modal already requires. The entry is the limit
   price, the trigger for stop and take market orders, else the reference
   price. Skipped for spot, which carries no TP/SL legs, and when no entry
   price is known."
  [context form order-type trigger {:keys [tp-enabled? sl-enabled? tp-trigger sl-trigger]}]
  (let [entry (tpsl-entry-price context form order-type trigger)
        buy? (= :buy (:side form))]
    (if (or (core/spot-market-context? context)
            (not (and (number? entry) (pos? entry))))
      []
      (cond-> []
        (and tp-enabled? (number? tp-trigger) (pos? tp-trigger)
             (if buy? (<= tp-trigger entry) (>= tp-trigger entry)))
        (conj (validation-error :tpsl/tp-wrong-side))

        (and sl-enabled? (number? sl-trigger) (pos? sl-trigger)
             (if buy? (>= sl-trigger entry) (<= sl-trigger entry)))
        (conj (validation-error :tpsl/sl-wrong-side))))))

(defn- sub-lot-size-errors
  "A positive size that floors to zero lots at the market's szDecimals cannot be
   sent, so it is reported as an invalid size rather than reaching the builder.
   Scale ladders are checked per leg instead."
  [context order-type size type-errors]
  (let [sz-decimals (get-in context [:market :szDecimals])]
    (if (and (not= :scale order-type)
             (number? (core/parse-num sz-decimals))
             (number? size)
             (pos? size)
             (nil? (core/size->wire-text size sz-decimals))
             (not-any? #(= :order/size-invalid (:code %)) type-errors))
      [(validation-error :order/size-invalid)]
      [])))

(defn- require-price-error [{:keys [price]}]
  (cond-> []
    (invalid-positive? price)
    (conj (validation-error :order/price-required))))

(defn- require-trigger-error [{:keys [trigger]}]
  (cond-> []
    (invalid-positive? trigger)
    (conj (validation-error :order/trigger-required))))

(defn- validate-market [parsed]
  (require-size-error parsed))

(defn- validate-limit [parsed]
  (into (require-size-error parsed)
        (require-price-error parsed)))

(defn- validate-stop-market [parsed]
  (into (require-size-error parsed)
        (require-trigger-error parsed)))

(defn- validate-stop-limit [parsed]
  (into (validate-limit parsed)
        (require-trigger-error parsed)))

(defn- validate-take-market [parsed]
  (validate-stop-market parsed))

(defn- validate-take-limit [parsed]
  (validate-stop-limit parsed))

(defn- leg-wire-notional
  [context {:keys [price size]}]
  (when (and (number? price) (pos? price) (number? size) (pos? size))
    (let [wire-price (core/parse-num (market/canonical-order-price-string context price))]
      (when (number? wire-price)
        (* wire-price size)))))

(defn- scale-min-leg-wire-notional
  "Smallest leg notional of the ladder as it goes on the wire: the canonical
   (tick and significant-figure truncated) price times the floored leg size.
   Nil when any leg has no positive wire notional."
  [context legs]
  (when (seq legs)
    (let [notionals (map #(leg-wire-notional context %) legs)]
      (when (every? number? notionals)
        (apply min notionals)))))

(defn- validate-scale [{:keys [size
                               scale-start
                               scale-end
                               scale-count
                               scale-skew
                               min-leg-notional]}]
  (cond-> (require-size-error {:size size})
    (or (nil? scale-start)
        (nil? scale-end)
        (not (core/valid-scale-order-count? scale-count)))
    (conj (validation-error :scale/inputs-invalid))

    (not (core/valid-scale-skew? scale-skew))
    (conj (validation-error :scale/skew-invalid))

    (or (nil? min-leg-notional)
        (< min-leg-notional core/scale-min-endpoint-notional))
    (conj (validation-error :scale/endpoint-notional-too-small))))

(def ^:private affordability-relative-tolerance
  "Slack for comparing a size or order value against an available balance.
   Balances come from double subtraction and order values from double
   products, and the percent sizer floors with a 1e-12 relative allowance, so
   an order that fits exactly can read a few ulps over. One part in a
   billion stays far below any trading fee."
  1e-9)

(defn- exceeds-available?
  [amount available]
  (> amount (* (max 0 available) (+ 1 affordability-relative-tolerance))))

(defn- spot-affordability-errors
  "Spot affordability check, applied only to spot markets and only when spot
   balances are loaded (fail-open on missing data so the exchange remains the
   source of truth). Buys require USDC available >= order value; sells require
   base-token available >= size. Fees are not reserved here (lenient by design
   to avoid false rejects); the exchange enforces the precise margin.

   Skipped entirely for unified (portfolio-margin) accounts: there, buying power
   is the unified collateral base (the exchange auto-borrows USDC against
   collateral, and acquiring/selling the borrowed asset is how a borrow is
   repaid), so idle spot-wallet USDC / held base balance is the wrong cap and
   would false-reject legitimate borrow-repaying trades."
  [context form size]
  (or
   (when (and context
              (core/spot-market-context? context)
              (not (market/unified-account-mode? context))
              (number? size)
              (pos? size)
              (seq (get-in context [:spot :clearinghouse-state :balances])))
     (if (= :sell (:side form))
       (when (exceeds-available? size (market/spot-base-available context))
         [(validation-error :spot/insufficient-base-balance)])
       (let [ref-price (market/reference-price context form)
             order-value (when (and (number? ref-price) (pos? ref-price))
                           (* size ref-price))]
         (when (and (number? order-value)
                    (exceeds-available? order-value (market/spot-usdc-available context)))
           [(validation-error :spot/insufficient-usdc)]))))
   []))

(defn- advanced-price-invalid?
  "An optional TWAP price field is invalid only when the user typed something that is not a
   usable positive price. Blank means 'not set' and is always fine."
  [value]
  (and (some? value)
       (seq (str/trim (str value)))
       (invalid-positive? (parse-price-num value))))

(defn- validate-twap
  "TWAP validation checks the runtime window and the order's TOTAL notional.

   It deliberately does NOT check per-clip notional. Since the 2026-08-01 venue upgrade
   Hyperliquid keeps each clip above its own $10 floor by spacing clips further apart, so
   a per-clip check can only produce false rejections -- it used to block a $200 order over
   24 hours that the venue works happily as 20 clips of $10."
  [{:keys [twap-minutes twap-order-notional twap-trigger-px twap-stop-px] :as parsed}]
  (let [runtime-valid? (boolean (core/valid-twap-runtime? twap-minutes))]
    (cond-> (require-size-error parsed)
      (not runtime-valid?)
      (conj (validation-error :twap/runtime-invalid))

      (and (number? twap-order-notional)
           (< twap-order-notional core/twap-min-order-notional))
      (conj (validation-error :twap/order-notional-too-small))

      (advanced-price-invalid? twap-trigger-px)
      (conj (validation-error :twap/trigger-price-invalid))

      (advanced-price-invalid? twap-stop-px)
      (conj (validation-error :twap/stop-price-invalid)))))

(def ^:private type-validator-dispatch
  {:validate/market validate-market
   :validate/limit validate-limit
   :validate/stop-market validate-stop-market
   :validate/stop-limit validate-stop-limit
   :validate/take-market validate-take-market
   :validate/take-limit validate-take-limit
   :validate/scale validate-scale
   :validate/twap validate-twap})

(defn validate-order-form
  ([form]
   (validate-order-form nil form))
  ([context form]
   (let [order-type (core/normalize-order-type (:type form))
         size (core/parse-num (:size form))
         price (parse-price-num (:price form))
         trigger (parse-price-num (:trigger-px form))
         scale-start (parse-price-num (get-in form [:scale :start]))
         scale-end (parse-price-num (get-in form [:scale :end]))
         scale-count (core/parse-num (get-in form [:scale :count]))
         scale-skew (get-in form [:scale :skew])
         scale-sz-decimals (or (get-in context [:market :szDecimals])
                               (:sz-decimals form)
                               (get-in form [:scale :sz-decimals]))
         scale-legs (when (= :scale order-type)
                      (core/scale-order-legs size
                                             scale-count
                                             scale-skew
                                             scale-start
                                             scale-end
                                             {:sz-decimals scale-sz-decimals}))
         min-leg-notional (scale-min-leg-wire-notional context scale-legs)
         twap-minutes (core/twap-total-minutes (get-in form [:twap]))
         twap-order-notional (core/twap-order-notional size
                                                       (market/reference-price context form))
         twap-trigger-px (get-in form [:twap :trigger-px])
         twap-stop-px (get-in form [:twap :stop-px])
         tp-enabled? (get-in form [:tp :enabled?])
         sl-enabled? (get-in form [:sl :enabled?])
         tp-trigger (parse-price-num (get-in form [:tp :trigger]))
         tp-limit-invalid? (advanced-price-invalid? (get-in form [:tp :limit]))
         sl-trigger (parse-price-num (get-in form [:sl :trigger]))
         sl-limit-invalid? (advanced-price-invalid? (get-in form [:sl :limit]))
         parsed {:order-type order-type
                 :size size
                 :price price
                 :trigger trigger
                 :scale-start scale-start
                 :scale-end scale-end
                 :scale-count scale-count
                 :scale-skew scale-skew
                 :min-leg-notional min-leg-notional
                 :twap-minutes twap-minutes
                 :twap-order-notional twap-order-notional
                 :twap-trigger-px twap-trigger-px
                 :twap-stop-px twap-stop-px}
         validator-id (core/order-type-validator-id order-type)
         validator-fn (get type-validator-dispatch validator-id validate-limit)
         type-errors (validator-fn parsed)
         tpsl-errors (cond-> []
                       (and tp-enabled? (or (invalid-positive? tp-trigger) tp-limit-invalid?))
                       (conj (validation-error :tpsl/tp-trigger-required))

                       (and sl-enabled? (or (invalid-positive? sl-trigger) sl-limit-invalid?))
                       (conj (validation-error :tpsl/sl-trigger-required)))
         tpsl-errors (into tpsl-errors
                           (tpsl-side-errors context form order-type trigger
                                             {:tp-enabled? tp-enabled? :sl-enabled? sl-enabled?
                                              :tp-trigger tp-trigger :sl-trigger sl-trigger}))
         spot-errors (spot-affordability-errors context form size)
         lot-errors (sub-lot-size-errors context order-type size type-errors)]
     (into [] (concat type-errors lot-errors tpsl-errors spot-errors)))))

(def ^:private required-field-rank
  {:price 0
   :size 1
   :trigger-px 2
   :scale-start 3
   :scale-end 4
   :scale-count 5
   :twap-runtime 6
   :tp-trigger 7
   :sl-trigger 8})

(def ^:private required-field-label
  {:price "Price"
   :size "Size"
   :trigger-px "Trigger Price"
   :scale-start "Start Price"
   :scale-end "End Price"
   :scale-count "Total Orders"
   :twap-runtime "Runtime"
   :tp-trigger "TP Trigger"
   :sl-trigger "SL Trigger"})

(defn submit-required-fields
  "Map validation errors to deterministic field labels for submit guidance UI."
  [errors]
  (->> (or errors [])
       (mapcat (fn [error]
                 (let [code (cond
                              (keyword? error) error
                              (map? error) (:code error)
                              :else nil)]
                   (or (get-in validation-error-specs [code :fields]) []))))
       distinct
       (sort-by #(get required-field-rank % 999))
       (map required-field-label)
       (remove nil?)
       vec))
