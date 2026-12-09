(ns hyperopen.strategies.application.snapshots
  "Pure normalization of the venue reads a Strategies snapshot or exit step
  needs (HO-SPEC-015 sections 3, 4, 7 and 10): `metaAndAssetCtxs` plus
  `perpConciseAnnotations` into market facts, `l2Book` plus `recentTrades`
  into a live snapshot, hourly `candleSnapshot` rows into a reconstructed
  snapshot, and hourly candles into a previous-window traded notional.

  Inputs are the responses as `post-info!` resolves them, with keywordized
  keys; string keys are accepted too so a raw wire fixture reads the same.
  Venue decimal strings are parsed with a fixed dot-decimal locale, never the
  app locale. Every number comes back as a JS number or nil."
  (:require [clojure.string :as str]
            [hyperopen.asset-selector.annotations :as annotations]
            [hyperopen.trading.submit-policy :as submit-policy]
            [hyperopen.utils.parse :as parse]))

(def ^:private venue-locale "en-US")
(def ^:private bps 10000)
(def ^:private hour-ms 3600000)

(defn- field
  [m k]
  (when (map? m)
    (let [v (get m k)]
      (if (some? v) v (get m (name k))))))

(defn- finite-number
  [value]
  (cond
    (number? value) (when (js/isFinite value) value)
    (string? value) (let [n (parse/parse-localized-decimal value venue-locale)]
                      (when (and (number? n) (js/isFinite n)) n))
    :else nil))

(defn- growth-mode?
  [value]
  (or (true? value)
      (= :enabled value)
      (= "enabled" (some-> value str str/trim str/lower-case))))

(defn- full-coin
  [name dex]
  (if (or (str/includes? name ":") (str/blank? dex))
    name
    (str dex ":" name)))

(defn- market-row
  [dex idx info ctx categories]
  (let [name (field info :name)]
    (when (and (string? name) (seq name))
      {:coin (full-coin name dex)
       :category (get categories (full-coin name dex))
       :dex dex
       :idx idx
       :sz-decimals (finite-number (field info :szDecimals))
       :max-leverage (finite-number (field info :maxLeverage))
       :only-isolated? (not (submit-policy/cross-margin-allowed?
                             {:onlyIsolated (field info :onlyIsolated)
                              :marginMode (field info :marginMode)}))
       :delisted? (true? (field info :isDelisted))
       :growth-mode? (growth-mode? (field info :growthMode))
       :day-volume (finite-number (field ctx :dayNtlVlm))
       :open-interest (finite-number (field ctx :openInterest))
       :mark (finite-number (field ctx :markPx))})))

(defn annotation-categories
  "`{coin category}` from a `perpConciseAnnotations` response; coins whose
  deployer published no category are absent."
  [concise-annotations]
  (into {}
        (keep (fn [[coin annotation]]
                (when-let [category (:category annotation)]
                  [coin category])))
        (annotations/normalize-concise-payload concise-annotations)))

(defn normalize-markets
  "`{coin market}` from one dex's `metaAndAssetCtxs` response `[meta ctxs]`,
  with exactly the keys of `contracts/market-fields`. Context rows align with
  universe rows by index. `:day-volume` is the venue's USD notional and
  `:open-interest` is in contracts, both as the venue reports them. A coin
  keeps the venue's name; a bare name on a named dex gets the `dex:` prefix.
  `categories` is `annotation-categories` of the annotations read; without
  it every `:category` is nil."
  ([meta-and-asset-ctxs dex] (normalize-markets meta-and-asset-ctxs dex nil))
  ([meta-and-asset-ctxs dex categories]
  (let [[meta ctxs] (when (sequential? meta-and-asset-ctxs) meta-and-asset-ctxs)
        universe (field meta :universe)
        ctxs (vec (when (sequential? ctxs) ctxs))
        dex* (or (some-> dex str str/trim) "")]
    (if-not (sequential? universe)
      {}
      (into {}
            (keep-indexed (fn [idx info]
                            (when-let [market (market-row dex* idx info (get ctxs idx) categories)]
                              [(:coin market) market])))
            universe)))))

(defn- level-px [level] (finite-number (field level :px)))
(defn- level-sz [level] (finite-number (field level :sz)))

(defn- side-depth
  [levels in-window?]
  (reduce (fn [total level]
            (let [px (level-px level)
                  sz (level-sz level)]
              (if (and px sz (in-window? px)) (+ total sz) total)))
          0
          levels))

(defn- newest-trade-ms
  [trades]
  (when (sequential? trades)
    (let [times (keep #(finite-number (field % :time)) trades)]
      (when (seq times) (reduce max times)))))

(defn book->snapshot
  "A live snapshot from an `l2Book` response and a `recentTrades` response.
  Depth is the summed size, in contracts, of the levels on each side whose
  price is within `depth-window-bps` of the mid; `:depth-within-bps` is the
  thinner side. A book missing a side has nil mid and depths.
  `:last-trade-age-ms` is nil when there are no trades, and never negative
  (trades read after the book can postdate it)."
  [l2book recent-trades {:keys [now-ms depth-window-bps]}]
  (let [levels (field l2book :levels)
        [bids asks] (when (sequential? levels) levels)
        bids (when (sequential? bids) bids)
        asks (when (sequential? asks) asks)
        bid (some-> (first bids) level-px)
        ask (some-> (first asks) level-px)
        mid (when (and bid ask) (/ (+ bid ask) 2))
        window (finite-number depth-window-bps)
        in-window? (fn [px] (<= (js/Math.abs (- px mid)) (/ (* mid (or window 0)) bps)))
        bid-depth (when mid (side-depth bids in-window?))
        ask-depth (when mid (side-depth asks in-window?))
        newest (newest-trade-ms recent-trades)]
    {:mid mid
     :bid bid
     :ask ask
     :bid-depth-within-bps bid-depth
     :ask-depth-within-bps ask-depth
     :depth-within-bps (when (and bid-depth ask-depth) (min bid-depth ask-depth))
     :last-trade-age-ms (when (and newest (number? now-ms)) (max 0 (- now-ms newest)))
     :provenance :live}))

(defn- candle-contains?
  [candle at-ms]
  (let [open-ms (finite-number (field candle :t))
        close-ms (finite-number (field candle :T))]
    (when open-ms
      (if close-ms
        (<= open-ms at-ms close-ms)
        (and (<= open-ms at-ms) (< at-ms (+ open-ms hour-ms)))))))

(defn candle->snapshot
  "A reconstructed snapshot at `at-ms` from hourly `candleSnapshot` rows: the
  candle whose open..close span contains `at-ms` (open plus one hour when the
  close time is absent). `:mid` is that candle's open. Fields are nil when no
  candle covers the instant."
  [candles at-ms]
  (let [candle (when (and (sequential? candles) (number? at-ms))
                 (some #(when (candle-contains? % at-ms) %) candles))
        open (some-> candle (field :o) finite-number)]
    {:mid open
     :candle-open open
     :candle-volume (some-> candle (field :v) finite-number)
     :candle-trades (some-> candle (field :n) finite-number)
     :provenance :reconstructed}))

(defn candles->prior-volume
  "USD notional traded in `[from-ms, to-ms)` from hourly `candleSnapshot`
  rows: the sum of volume times close over candles opening inside the window
  (candle volume is in contracts). nil when no candle opens at or before
  `from-ms`, which means the market has no history covering the window's
  start, and when the inputs are not usable."
  [candles from-ms to-ms]
  (when (and (sequential? candles) (number? from-ms) (number? to-ms) (< from-ms to-ms))
    (let [rows (keep (fn [candle]
                       (when-let [open-ms (finite-number (field candle :t))]
                         {:t open-ms
                          :usd (* (or (finite-number (field candle :v)) 0)
                                  (or (finite-number (field candle :c)) 0))}))
                     candles)]
      (when (some #(<= (:t %) from-ms) rows)
        (reduce + 0 (keep #(when (and (<= from-ms (:t %)) (< (:t %) to-ms)) (:usd %)) rows))))))
