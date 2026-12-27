(ns hyperopen.websocket.orderbook-l2
  "Pure policy for Hyperliquid's incremental `l2` order book channel.

  The documented `l2Book` channel is throttled server-side. The `l2` channel
  carries the same book as one full snapshot followed by compressed deltas.

   Wire shapes (`:data` of an `l2` frame):
     snapshot  {:s {:coin \"BTC\" :time 1787316486464 :levels [[bid ...] [ask ...]]}}
     delta     {:c \"<base64 raw-DEFLATE>\"}

   A decoded delta uses short keys:
     {:c \"BTC\" :t 1787316532470
      :l [[{:p \"77392.0\" :s \"5.74322\"} ...] [...]]
      :r [[19] [1]]}

   `:l` upserts levels by price, `:r` removes levels by INDEX into the current
   sorted side. Removals are indexed against the pre-upsert ordering, so they
   must be applied first -- see `apply-delta`.

   This namespace is pure: no network, DOM, timers, or atoms."
  (:require [hyperopen.websocket.orderbook-policy :as policy]))

(def channel "l2")

(def ^:private bid-side 0)
(def ^:private ask-side 1)
(def ^:private grouped-significant-figures #{2 3 4 5})

(defn build-subscription
  "The `l2` channel requires the short key `:c`. Sending `:coin` is rejected by
   the server with a JSON parse error."
  ([coin]
   (build-subscription coin nil))
  ([coin aggregation-config]
   (let [n-sig-figs (:nSigFigs (policy/normalize-aggregation-config aggregation-config))]
     (cond-> {:type channel :c coin}
       (some? n-sig-figs) (assoc :s n-sig-figs)))))

(defn eligible?
  "True when the fast `l2` channel can serve this aggregation config.

   The provider accepts the same normalized 2--5 significant-figure modes as
   `l2Book`; unsupported values normalize to the full-precision subscription."
  [_aggregation-config]
  true)

(defn grouped-significant-figures?
  [value]
  (contains? grouped-significant-figures value))

(defn- level-price-number
  "A level's price as a positive number, or nil when it does not carry one."
  [level]
  (let [value (when (map? level)
                (or (:px level) (:p level) (:price level)))]
    (when (or (string? value) (number? value))
      (let [price (js/Number value)]
        (when (and (js/isFinite price) (pos? price))
          price)))))

(defn- decade
  "Power of ten of the leading digit: 1 for 89, -1 for 0.99."
  [price]
  (let [text (.toExponential price)]
    (js/parseInt (subs text (inc (.indexOf text "e"))) 10)))

(def ^:private step-tolerance 1e-6)

(def ^:private just-under
  (- 1 1e-9))

(defn- on-price-step?
  "Whether every price is a whole number of steps, where a step is the last of
   `significant-figures` figures at the lower of the two best prices. Asks are
   rounded up to a step, so a lone best ask of 100 can stand for 99.5 and is
   read with the finer step."
  [significant-figures bids asks]
  (let [best-prices (cond-> []
                      (seq bids) (conj (apply max bids))
                      (seq asks) (conj (* just-under (apply min asks))))]
    (or (empty? best-prices)
        (let [steps-per-unit (js/Math.pow 10 (- (dec significant-figures)
                                                (decade (apply min best-prices))))
              whole-steps? (fn [price]
                             (let [steps (* price steps-per-unit)]
                               (< (js/Math.abs (- steps (js/Math.round steps)))
                                  step-tolerance)))]
          (and (every? whole-steps? bids)
               (every? whole-steps? asks))))))

(defn grouped-levels-compatible?
  "Whether a whole book `[bids asks]` fits the grouping it was requested with.

   The provider picks one price step per book from the price it trades at, so a
   two-figure book at 89 steps by 1 and still lists 100 and 101. Counting the
   figures of each level on its own rejects such books."
  [significant-figures levels]
  (or (not (grouped-significant-figures? significant-figures))
      (and (sequential? levels)
           (= 2 (count levels))
           (every? sequential? levels)
           (let [[bids asks] (mapv #(mapv level-price-number %) levels)]
             (and (every? some? bids)
                  (every? some? asks)
                  (on-price-step? significant-figures bids asks))))))

(defn snapshot-payload
  "The snapshot map from an `l2` frame's `:data`, or nil when the frame is a delta."
  [data]
  (when (map? data)
    (let [snapshot (:s data)]
      (when (map? snapshot) snapshot))))

(defn delta-blob
  "The base64 raw-DEFLATE payload from an `l2` frame's `:data`, or nil when the
   frame is a snapshot. Note `:c` means the compressed blob on the wire frame but
   the coin inside the decoded delta -- they are different keys at different depths."
  [data]
  (when (map? data)
    (let [blob (:c data)]
      (when (and (string? blob) (seq blob)) blob))))

(defn- side-at [levels index]
  (vec (or (get levels index) [])))

(defn- sort-side
  "Canonical order: bids best-first (descending price), asks best-first (ascending).
   Delta removal indices are expressed against exactly this ordering."
  [levels side]
  (vec (sort-by #(or (policy/level-price %) 0)
                (if (= side bid-side) > <)
                levels)))

(defn snapshot-sides
  "`[bids asks]` from a decoded `l2` snapshot, in the level shape `l2Book` uses,
   canonically sorted (bids descending, asks ascending)."
  [snapshot]
  (let [levels (:levels snapshot)]
    [(sort-side (side-at levels bid-side) bid-side)
     (sort-side (side-at levels ask-side) ask-side)]))

(defn- normalize-upserts [side-levels]
  (into []
        (keep (fn [level]
                (when (map? level)
                  (let [px (:p level)
                        sz (:s level)]
                    (when (and (some? px) (some? sz))
                      {:px px :sz sz})))))
        (or side-levels [])))

(defn- normalize-removals [side-indices]
  (into []
        (keep (fn [index]
                (when (int? index) index)))
        (or side-indices [])))

(defn- normalize-delta [raw]
  (when (map? raw)
    {:coin (:c raw)
     :time (:t raw)
     :upserts [(normalize-upserts (get-in raw [:l bid-side]))
               (normalize-upserts (get-in raw [:l ask-side]))]
     :removals [(normalize-removals (get-in raw [:r bid-side]))
                (normalize-removals (get-in raw [:r ask-side]))]}))

(defn uncompressed-delta
  "The decoded diff nested under `:u`, or nil when this is not an uncompressed diff."
  [data]
  (when (map? data)
    (normalize-delta (:u data))))

(defn parse-delta
  "Decoded-delta JSON text -> `{:coin :time :upserts [[bid ...] [ask ...]]
   :removals [[idx ...] [idx ...]]}`. Returns nil when the text is not a delta."
  [json-text]
  (when (and (string? json-text) (seq json-text))
    (normalize-delta (js->clj (js/JSON.parse json-text) :keywordize-keys true))))

(defn- remove-indices [levels indices]
  (if (empty? indices)
    levels
    (let [dropped (set indices)]
      (into []
            (keep-indexed (fn [index level]
                            (when-not (contains? dropped index) level)))
            levels))))

(defn- index-of-price [levels price]
  (first (keep-indexed (fn [index level]
                         (when (= price (policy/level-price level)) index))
                       levels)))

(defn- upsert-levels [levels upserts]
  (if (empty? upserts)
    levels
    (reduce (fn [acc {:keys [px sz]}]
              (let [next-level {:px px :sz sz}]
                (if-let [index (index-of-price acc (policy/parse-number px))]
                  (assoc acc index next-level)
                  (conj acc next-level))))
            (vec levels)
            upserts)))

(defn- apply-side [levels removals upserts side]
  (-> (vec levels)
      (remove-indices removals)
      (upsert-levels upserts)
      (sort-side side)))

(defn apply-delta
  "Apply a parsed delta to canonically sorted `[bids asks]`.

   Removals run before upserts because `:r` indexes the pre-upsert ordering.
   Verified against `l2Book` snapshots at identical `time` values: remove-first
   matched 19/19 across BTC and ETH, upsert-first matched 2/19."
  [sides delta]
  (let [{:keys [upserts removals]} delta]
    [(apply-side (get sides bid-side)
                 (get removals bid-side)
                 (get upserts bid-side)
                 bid-side)
     (apply-side (get sides ask-side)
                 (get removals ask-side)
                 (get upserts ask-side)
                 ask-side)]))
