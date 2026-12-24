(ns hyperopen.portfolio.optimizer.application.execution
  (:require [hyperopen.api.gateway.orders.commands :as order-commands]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.domain.trading :as trading-domain]
            [hyperopen.portfolio.optimizer.application.execution-follow-up :as follow-up]
            [hyperopen.portfolio.optimizer.application.execution-order-type :as execution-order-type]
            [hyperopen.portfolio.optimizer.application.execution-recovery :as execution-recovery]
            [hyperopen.portfolio.optimizer.application.execution-sizing :as execution-sizing]
            [hyperopen.portfolio.optimizer.application.orderbook-loader :as orderbook-loader]
            [hyperopen.portfolio.optimizer.coercion :as coercion]
            [hyperopen.portfolio.optimizer.domain.rebalance :as rebalance]
            [hyperopen.portfolio.optimizer.ids :as ids]))

(def ^:private finite-positive? coercion/positive-number?)

(def min-order-notional-usd execution-sizing/min-order-notional-usd)

(defn- parse-int-value
  [value]
  (let [num (cond
              (number? value) value
              (string? value) (js/parseInt value 10)
              :else js/NaN)]
    (when (and (number? num)
               (not (js/isNaN num)))
      (js/Math.floor num))))

(def ^:private non-blank-text coercion/non-blank-text)

(defn- ready-row?
  "A row is executable when it is :ready, has a tradeable instrument type, a positive
  lot quantity, a directional side, and a non-zero delta. Both perp and spot legs
  execute on Hyperliquid; the gateway routes by the market metadata (spot markets carry
  the 10000+idx wire asset-id and force reduce-only false)."
  [row]
  (and (= :ready (:status row))
       (contains? #{:perp :spot} (:instrument-type row))
       (finite-positive? (:quantity row))
       (not= :none (:side row))
       (not (zero? (or (:delta-notional-usd row) 0)))))

(defn- intent-for-row
  [execution-assumptions row]
  {:kind (if (= :spot (:instrument-type row)) :spot-order :perp-order)
   :instrument-id (:instrument-id row)
   :side (:side row)
   :quantity (:quantity row)
   :order-type (or (:default-order-type execution-assumptions) :market)
   :reduce-only? (execution-sizing/reduce-only-leg? row)})

(defn- execution-row
  [execution-assumptions preview-row]
  (let [row (execution-sizing/sized-row preview-row)
        instrument-id (:instrument-id row)
        position-effect (execution-sizing/position-effect row)
        base-row (cond-> {:row-id instrument-id
                          :instrument-id instrument-id
                          :instrument-type (:instrument-type row)
                          :side (:side row)
                          :quantity (:quantity row)
                          :order-type (or (:default-order-type execution-assumptions) :market)
                          :delta-notional-usd (:delta-notional-usd row)
                          :cost (:cost row)}
                   (some? (:coin row)) (assoc :coin (:coin row))
                   (some? (:price row)) (assoc :price (:price row))
                   (some? position-effect) (assoc :position-effect position-effect))]
    (cond
      (ready-row? row)
      (assoc base-row
             :status :ready
             :intent (intent-for-row execution-assumptions row))

      (and (= :ready (:status row))
           (not (finite-positive? (:quantity row))))
      (assoc base-row
             :status :blocked
             :reason :quantity-below-lot)

      (and (= :ready (:status row))
           (or (= :none (:side row))
               (zero? (or (:delta-notional-usd row) 0))))
      (assoc base-row
             :status :blocked
             :reason :zero-delta-notional)

      (= :within-tolerance (:status row))
      (cond-> (assoc base-row
                     :status :skipped
                     :reason :within-tolerance)
        (some? (:tolerance row)) (assoc :tolerance (:tolerance row)))

      (= :excluded (:status row))
      (assoc base-row
             :status :skipped
             :reason (or (:reason row) :excluded-from-optimization))

      (= :blocked (:status row))
      (assoc base-row
             :status :blocked
             :reason (:reason row))

      (= :ready (:status row))
      (assoc base-row
             :status :blocked
             :reason :unsupported-market-type)

      :else
      (assoc base-row
             :status :blocked
             :reason :unsupported-row-status))))

(defn build-execution-plan
  [{:keys [scenario-id
           rebalance-preview
           execution-assumptions
           mutations-blocked-message]}]
  (let [rows (mapv #(execution-row execution-assumptions %)
                   (:rows rebalance-preview))
        ready-rows (filter #(= :ready (:status %)) rows)
        blocked-rows (filter #(= :blocked (:status %)) rows)
        skipped-rows (filter #(= :skipped (:status %)) rows)
        disabled-message (non-blank-text mutations-blocked-message)]
    {:scenario-id scenario-id
     :status (follow-up/plan-status (count ready-rows) (count blocked-rows))
     :execution-disabled? (boolean disabled-message)
     :disabled-reason (when disabled-message :read-only)
     :disabled-message disabled-message
     :summary {:ready-count (count ready-rows)
               :blocked-count (count blocked-rows)
               :skipped-count (count skipped-rows)
               :gross-ready-notional-usd
               (reduce + 0 (map #(js/Math.abs (:delta-notional-usd %))
                                ready-rows))
               :estimated-fees-usd (get-in rebalance-preview
                                            [:summary :estimated-fees-usd])
               :estimated-slippage-usd (get-in rebalance-preview
                                                [:summary :estimated-slippage-usd])
               :margin (get-in rebalance-preview [:summary :margin])}
     :rows rows}))

(defn apply-order-type-selections
  "Re-resolves each ready row's order type + params from the live staging selections
  ({:default-order-type :overrides :params}) and stamps them onto the row's :intent
  (and top-level :order-type), so the submitted order matches what the user selected on
  the Execution tab. Non-ready rows are left untouched. Called at confirm time because
  the staged plan is built before the user picks types, and the order form is only
  materialized later (in the effect adapter) from the row's :intent."
  [plan selections]
  (if-not (map? selections)
    plan
    (update plan :rows
            (fn [rows]
              (mapv (fn [row]
                      (if (= :ready (:status row))
                        (let [order-type (execution-order-type/effective-type selections row)
                              params (execution-order-type/row-params selections row)]
                          (-> row
                              (assoc :order-type order-type)
                              (update :intent assoc
                                      :order-type order-type
                                      :limit-bps (:limit-bps params)
                                      :twap-min (:twap-min params))))
                        row))
                    (or rows []))))))

(def coin-for-row ids/exchange-coin)

(defn row-market
  "Catalog market entry for a row (instrument-id key, then coin fallback). A token never
  gets the market of the perp with the same name. Public for the amend flow, which
  re-resolves szDecimals + the live native mark at amend time."
  [market-by-key row]
  (let [coin (coin-for-row row)]
    (or (get market-by-key (:instrument-id row))
        (if (= :spot (:instrument-type row))
          (markets/resolve-spot-market-by-coin market-by-key coin)
          (markets/resolve-or-infer-market-by-coin market-by-key coin)))))

(defn traded-coin
  "What the exchange calls the asset that an order for `row` trades on `market`."
  [market row]
  (or (non-blank-text (:coin market))
      (coin-for-row row)))

(defn market-asset-idx
  "Wire asset index of a catalog market entry, or nil."
  [market]
  (some parse-int-value [(:asset-id market)
                         (:assetId market)
                         (:idx market)]))

(defn- offset-price
  "Mark price adjusted by a signed bps offset. The limit-bps default rests away from the
  market (buy -2 below mark, sell +2 above), so the resting order does not cross."
  [mark bps]
  (when (finite-positive? mark)
    (* mark (+ 1 (/ (or bps 0) 10000.0)))))

(defn- passive-price
  "Post-only (ALO) limit price that is guaranteed to REST rather than cross. Hyperliquid
  rejects a post-only order that would immediately match (\"Post only order would have
  immediately matched\"), and the mark-relative offset is unreliable for thin HIP-3 perps
  whose native mark sits outside the live BBO -- a 2bp nudge below a mark that is already above
  the best ask still crosses. When the live touch is known (and the book is not crossed), rest
  at the near touch of the order's OWN maker side: a buy joins the best bid, a sell joins the
  best ask -- neither can immediately match. Falls back to the mark-relative offset only when
  the book/touch is unavailable (no worse than the prior behavior)."
  [side mark best-bid best-ask limit-bps]
  (let [touch (case side
                :buy best-bid
                :sell best-ask
                nil)]
    (if (and (finite-positive? best-bid)
             (finite-positive? best-ask)
             (< best-bid best-ask)
             (finite-positive? touch))
      touch
      (offset-price mark limit-bps))))

(defn- marketable-price
  "Aggressive IOC price that actually CROSSES the book: start from the OPPOSITE-side
  touch when the live book is known (buy -> best ask, sell -> best bid — the manual
  ticket's apply-market-price), else the mark, and pad by the default market slippage
  tolerance. A bare-mark IOC on a thin named-dex book whose touch sits outside the
  mark matches nothing and Hyperliquid rejects it ('Order could not immediately match
  against any resting orders') — cancelling the row's original order for nothing when
  the market order came from an amend."
  [side mark best-bid best-ask]
  (let [touch (case side
                :buy best-ask
                :sell best-bid
                nil)
        reference (if (finite-positive? touch) touch mark)
        pad (/ trading-domain/default-market-slippage-pct 100)
        adj (if (= :buy side) (+ 1 pad) (- 1 pad))]
    (when (finite-positive? reference)
      (* reference adj))))

(defn- order-form-for-row
  "Translates a ready row's resolved :intent into the order-gateway form. The four UI
  types map onto the gateway as: :market -> marketable IOC priced to cross (opposite-side
  touch, or mark, padded by the market slippage tolerance); :limit -> resting
  GTC at mark +/- limit-bps; :passive -> post-only (ALO) limit priced to rest at the live
  book's own-side touch (so it never crosses); :twap -> twapOrder over twap-min minutes. Any
  unmapped type falls back to :market so it can never leak to build-order-request and become a
  stray resting GTC limit. `bbo` carries the live {:best-bid :best-ask} for the passive and
  marketable prices."
  [row bbo]
  (let [intent (:intent row)
        order-type (or (:order-type intent) :market)
        mark (:price row)
        base {:side (:side intent)
              :size (:quantity intent)
              :reduce-only (boolean (:reduce-only? intent))
              :margin-mode :cross}]
    (case order-type
      :limit (assoc base
                    :type :limit
                    :tif :gtc
                    :price (offset-price mark (:limit-bps intent)))
      :passive (assoc base
                      :type :limit
                      :post-only true
                      :price (passive-price (:side intent) mark
                                            (:best-bid bbo) (:best-ask bbo)
                                            (:limit-bps intent)))
      :twap (assoc base
                   :type :twap
                   :twap {:minutes (max 5 (or (:twap-min intent) 10))
                          :randomize true})
      (assoc base :type :market
             :price (marketable-price (:side intent) mark
                                      (:best-bid bbo) (:best-ask bbo))))))

(defn- wire-size-string
  "Floors the order quantity to the catalog market's szDecimals and formats it as a clean
  wire decimal string (mirrors the manual order form's base-size-string). The optimizer
  derives quantity = |notional| / price as a raw float, so without this the wire :s carries
  14-17 sig figs (e.g. SILVER szDecimals 2 -> \"1.089665624397716\"); Hyperliquid deserializes
  :s into a precision-bounded decimal and rejects an over-precise size with \"Failed to
  deserialize the JSON body into the target type\". Returns nil when the size floors below one
  lot (non-positive)."
  [market size]
  (trading-domain/base-size-string {:market market} (coercion/parse-float-number size)))

(defn- order-request-for-row
  [{:keys [market-by-key orderbooks cloid-fn]} row]
  (let [market (row-market market-by-key row)
        coin (traded-coin market row)
        asset-idx (market-asset-idx market)]
    (cond
      (nil? market)
      {:blocked-reason :market-metadata-missing}

      (nil? asset-idx)
      {:blocked-reason :market-metadata-missing}

      (not (finite-positive? (:price row)))
      {:blocked-reason :missing-price}

      :else
      (let [book (get orderbooks coin)
            bbo {:best-bid (orderbook-loader/best-bid-price book)
                 :best-ask (orderbook-loader/best-ask-price book)}
            command-context {:active-asset coin
                             :asset-idx asset-idx
                             :market market
                             :orderbook book}
            form (order-form-for-row row bbo)
            size-text (wire-size-string market (:size form))
            wire-notional (* (or (coercion/parse-float-number size-text) 0) (:price row))
            cloid (or (non-blank-text (:cloid row))
                      (when cloid-fn (cloid-fn)))]
        (cond
          (not (non-blank-text size-text))
          {:blocked-reason :quantity-below-lot}

          (< wire-notional min-order-notional-usd)
          {:blocked-reason :below-min-notional}

          (and (= :twap (:type form))
               (< wire-notional trading-domain/twap-min-order-notional))
          {:blocked-reason :below-twap-minimum}

          :else
          (let [request (order-commands/build-order-request
                         command-context
                         (cond-> (assoc form :size size-text)
                           (non-blank-text cloid) (assoc :cloid cloid)))]
            (if (map? request)
              {:request request}
              {:blocked-reason :request-unavailable})))))))

(defn- attempt-row
  [opts row]
  (if (= :ready (:status row))
    (let [{:keys [request blocked-reason]} (order-request-for-row opts row)]
      (if (map? request)
        (assoc row :request request)
        (-> row
            (assoc :status :blocked
                   :reason blocked-reason)
            (dissoc :intent))))
    row))

(defn build-execution-attempt
  [{:keys [plan market-by-key orderbooks cloid-fn]}]
  (let [rows (mapv #(attempt-row {:market-by-key (or market-by-key {})
                                  :orderbooks (or orderbooks {})
                                  :cloid-fn cloid-fn}
                                 %)
                   (:rows plan))
        ready-count (count (filter #(= :ready (:status %)) rows))
        blocked-count (count (filter #(= :blocked (:status %)) rows))
        skipped-count (count (filter #(= :skipped (:status %)) rows))]
    (assoc plan
           :status (follow-up/plan-status ready-count blocked-count)
           :summary (assoc (:summary plan)
                           :ready-count ready-count
                           :blocked-count blocked-count
                           :skipped-count skipped-count)
           :rows rows)))

(def response-statuses execution-recovery/response-statuses)

(defn response-ok?
  [resp]
  (and (= "ok" (:status resp))
       (not-any? #(and (map? %)
                       (contains? % :error))
                 (response-statuses resp))))

(defn- status-entry-has?
  [resp status-key]
  (some #(and (map? %) (contains? % status-key))
        (response-statuses resp)))

(def ^:private post-only-cross-bbo-re
  #"would have immediately matched.*?bbo was\s+([0-9]+(?:\.[0-9]+)?)@([0-9]+(?:\.[0-9]+)?)")

(defn post-only-cross-bbo
  "When `resp` is a Hyperliquid post-only (ALO) rejection for crossing, returns the live touch
   {:bid <string> :ask <string>} parsed from its 'bbo was <bid>@<ask>' message; nil otherwise.
   The strings are canonical exchange prices, usable verbatim as a wire `:p`."
  [resp]
  (let [error (some-> (first (response-statuses resp)) :error str)
        match (when (non-blank-text error)
                (re-find post-only-cross-bbo-re error))]
    (when match
      {:bid (nth match 1)
       :ask (nth match 2)})))

(defn reprice-post-only-action
  "Reprices a rejected single-order post-only action to REST at the live touch from the
   rejection bbo -- a buy joins the bid, a sell joins the ask -- so a resubmit no longer crosses.
   The book can move between price computation and submission, so the freshest source of the
   touch is the rejection itself. Returns the repriced action, or nil when it is not a single
   repriceable post-only order. The bbo strings are canonical exchange prices, used verbatim."
  [action {:keys [bid ask]}]
  (let [orders (:orders action)
        order (first orders)
        post-only? (= "Alo" (get-in order [:t :limit :tif]))
        rest-price (if (:b order) bid ask)]
    (when (and (= 1 (count orders))
               post-only?
               (non-blank-text rest-price))
      (assoc-in action [:orders 0 :p] rest-price))))

(defn settled-row-status
  "Terminal row status for an OK order response (callers gate on `response-ok?` first).

   Hyperliquid reports per-order outcomes in [:response :data :statuses]: a `:filled` entry
   means the order crossed and (fully or partially) executed; a `:resting` entry means it was
   accepted and is sitting on the book as an open order, NOT filled. A passive/post-only limit
   order that does not cross returns `:resting` only — so it must read as resting, never as a
   fill. A twapOrder response reports `{:running {:twapId N}}`: the TWAP is still working, so
   it also reads as :resting (working, not filled). An OK response with none of these
   (legacy/empty status shape, e.g. the string \"success\") falls back to :submitted so
   immediate-cross orders keep their prior behavior."
  [resp]
  (cond
    (status-entry-has? resp :filled) :submitted
    (status-entry-has? resp :resting) :resting
    (status-entry-has? resp :running) :resting
    :else :submitted))

(defn realized-from-avg
  "Realized fill map from a known average fill price + filled quantity, measured against
   (:price row). Shared by the settled-response path (`realized-fill`) and the live-fill
   reconciliation overlay (which derives avg-px/qty from [:orders :fills]) so both produce an
   identical :realized shape. Returns nil when no average fill price is available."
  [row avg-px filled-qty]
  (when (coercion/positive-number? avg-px)
    (let [bps (rebalance/realized-slippage-bps (:side row) (:price row) avg-px)
          ref-px (:price row)
          filled-notional (if (and (coercion/positive-number? filled-qty)
                                   (coercion/positive-number? ref-px))
                            (* filled-qty ref-px)
                            (js/Math.abs (or (:delta-notional-usd row) 0)))]
      (cond-> {:avg-px avg-px}
        (some? bps) (assoc :slippage-bps bps
                           :slippage-usd (* filled-notional (/ bps 10000)))))))

(defn realized-fill
  "Realized average fill + slippage from a settled order response, measured against
   (:price row) -- the same reference the slippage ESTIMATE used. One order is submitted
   per row, so the single status entry is at index 0. A post-only order that only rests has
   no :filled entry, so realized stays pending (nil) rather than reading as 0. Returns nil
   when no average fill price is available."
  [row resp]
  (let [status-entry (first (response-statuses resp))
        avg-px (some-> (get-in status-entry [:filled :avgPx])
                       coercion/parse-float-number)
        filled-qty (some-> (get-in status-entry [:filled :totalSz])
                           coercion/parse-float-number)]
    (realized-from-avg row avg-px filled-qty)))

(defn resting-oid
  "The exchange order id of a row that rested on the book (status :resting), read from the
   settled response at [:response :data :statuses 0 :resting :oid]. nil for any non-resting row
   or a row whose response carries no resting entry. The id is the key the live order/fill feeds
   ([:orders :open-orders] / [:orders :fills]) use, so it links a frozen ledger row to its live
   fate."
  [row]
  (when (= :resting (execution-recovery/run-status row))
    (get-in (first (response-statuses (:response row))) [:resting :oid])))

(defn final-ledger-status
  [rows]
  (let [{filled-count :filled
         resting-count :resting
         failed-count :failed
         blocked-count :blocked
         paused-count :paused} (execution-recovery/fill-counts rows)
        accepted-count (+ filled-count resting-count)]
    (cond
      (and (pos? (+ failed-count paused-count)) (pos? accepted-count)) :partially-executed
      (pos? failed-count) :failed
      (pos? paused-count) :blocked
      (and (pos? filled-count) (zero? resting-count)) :executed
      (pos? accepted-count) :resting
      (pos? blocked-count) :blocked
      :else :no-op)))

(def build-resume-plan follow-up/build-resume-plan)
(def build-revert-plan follow-up/build-revert-plan)
(def build-restaged-plan follow-up/build-restaged-plan)
