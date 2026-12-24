(ns hyperopen.strategies.domain.orders
  "Order intents for entry, imbalance trim and exit (HO-SPEC-015 section 6).

  Every function is pure and returns intent maps, never a signable action:

  `{:coin :side (:buy | :sell) :size :limit-px :raw-limit-px :reduce-only?
  :child-index :child-count :scheduled-offset-ms :scheduled-at-ms :cloid
  :kind (:entry | :trim | :exit) :attempt-index}`

  `:size` is the unsigned contract count. `:raw-limit-px` is the exact cap
  price `mid * (1 +/- cap / 10000)`; `:limit-px` is that price moved toward
  the mid onto a legal Hyperliquid tick (at most 5 significant figures and at
  most `6 - szDecimals` decimals, integers always legal), so the cap is never
  exceeded. `:limit-px` is nil when no positive legal price exists.

  `policy` is the document's `:order-policy` with every expression already
  resolved to a number:

  `{:slippage-cap-bps :depth-cap-fraction :depth-window-bps :window-minutes
  :imbalance-tolerance-fraction :exit-cap-step-bps}`

  A book is `{:bid :ask :mid :bid-depth-within-bps :ask-depth-within-bps}`
  where depth is base size resting within the policy's depth window; `books`
  maps coin to book. A buy consumes ask depth and a sell consumes bid depth.
  These are IOC limits: on a thin named-dex book a limit that does not reach
  the opposite touch fills nothing, which is the intended outcome of the cap."
  (:require [hyperopen.domain.trading.precision :as precision]
            [hyperopen.strategies.domain.sizing :as sizing]))

(def ^:private minute-ms 60000)

(defn- finite? [x]
  (and (number? x) (js/isFinite x)))

(defn- positive? [x]
  (and (finite? x) (pos? x)))

(defn- opposite [side]
  (if (= side :buy) :sell :buy))

(defn- dec->number [d]
  (when d (js/parseFloat (precision/decimal->string d))))

(defn- raw-cap-decimal [mid cap-bps side]
  (let [mid-dec (precision/number->decimal mid)
        sign (if (= side :buy) 1 -1)
        factor (precision/number->decimal (+ 10000 (* sign (or cap-bps 0))))]
    (when (and mid-dec factor (precision/pos-dec? mid-dec))
      (let [product (precision/mul mid-dec factor)]
        (precision/divide product (precision/int->decimal 10000) (+ (:scale product) 4) :down)))))

(defn cap-price
  "Exact cap price `mid * (1 + cap/10000)` for a buy or `mid * (1 - cap/10000)`
  for a sell, computed in decimals (so mid 102 at 10 bps is exactly 102.102).
  Nil when mid is not positive."
  [mid cap-bps side]
  (dec->number (raw-cap-decimal mid cap-bps side)))

(defn legal-limit-price
  "The cap price moved toward the mid onto a legal tick for a perp with
  `sz-decimals`: a buy rounds down, a sell rounds up. Nil when the cap price
  is not positive or no legal price exists."
  [mid cap-bps side sz-decimals]
  (let [raw (raw-cap-decimal mid cap-bps side)]
    (when (and raw (precision/pos-dec? raw))
      (dec->number (precision/quantize-price raw side {:market-type :perp
                                                       :sz-decimals sz-decimals})))))

(defn- fnv1a-32
  "32-bit FNV-1a hash of the UTF-16 code units of `s`, unsigned."
  [s]
  (loop [i 0 h 2166136261]
    (if (< i (count s))
      (recur (inc i)
             (unsigned-bit-shift-right
              (js/Math.imul (bit-xor h (.charCodeAt s i)) 16777619)
              0))
      h)))

(defn- hex8 [n]
  (.padStart (.toString n 16) 8 "0"))

(defn cloid
  "Deterministic client order id `0x` + 32 lowercase hex characters derived
  from run id, coin, kind, attempt index and child index. Pure, so a reload
  rebuilds the same id for the same intent."
  ([run-id coin kind child-index]
   (cloid run-id coin kind child-index 0))
  ([run-id coin kind child-index attempt-index]
   (let [seed (str run-id "|" coin "|" (if (keyword? kind) (name kind) kind)
                   "|" attempt-index "|" child-index)]
     (apply str "0x" (map #(hex8 (fnv1a-32 (str % "#" seed))) (range 4))))))

(defn- side-depth [book side]
  (if (= side :buy) (:ask-depth-within-bps book) (:bid-depth-within-bps book)))

(defn- lot-scale [sz-decimals]
  (js/Math.pow 10 (or sz-decimals 0)))

(defn child-sizes
  "Unsigned child sizes for an order of `size` contracts. With a positive
  depth, an order larger than `depth-cap-fraction * depth` is split into
  `ceil(size / (cap * depth))` children; nil or zero depth leaves one child.
  The count is also capped so a child is not planned below the venue minimum
  order value at `mid`, and at one child per lot. Children are equal in whole
  lots with the remainder on the last, and always sum exactly to `size`.
  Without a valid `sz-decimals` (integer 0..8) the order is returned whole."
  [size sz-decimals depth depth-cap-fraction mid]
  (let [scale (lot-scale sz-decimals)
        lots (js/Math.round (* size scale))
        cap-size (when (and (positive? depth) (positive? depth-cap-fraction))
                   (* depth depth-cap-fraction))
        by-depth (if (and cap-size (> size cap-size))
                   (js/Math.ceil (/ size cap-size))
                   1)
        by-notional (if (positive? mid)
                      (max 1 (js/Math.floor (/ (* size mid) sizing/min-order-value-usd)))
                      by-depth)
        n (max 1 (min by-depth by-notional lots))
        per (js/Math.floor (/ lots n))
        last-lots (- lots (* per (dec n)))]
    (cond
      (not (and (number? sz-decimals) (js/Number.isInteger sz-decimals) (<= 0 sz-decimals 8)))
      (if (positive? size) [size] [])

      (pos? lots)
      (conj (vec (repeat (dec n) (/ per scale))) (/ last-lots scale))

      :else [])))

(defn- child-intents
  [{:keys [coin side size mid book sz-decimals cap-bps policy kind attempt-index reduce-only?]}
   {:keys [now-ms run-id]}]
  (let [sizes (child-sizes size sz-decimals (side-depth book side) (:depth-cap-fraction policy) mid)
        n (count sizes)
        window-ms (* minute-ms (or (:window-minutes policy) 0))
        limit-px (legal-limit-price mid cap-bps side sz-decimals)
        raw-limit-px (cap-price mid cap-bps side)]
    (into []
          (map-indexed
           (fn [i child-size]
             (let [offset (js/Math.floor (/ (* i window-ms) n))]
               {:coin coin
                :side side
                :size child-size
                :limit-px limit-px
                :raw-limit-px raw-limit-px
                :reduce-only? reduce-only?
                :child-index i
                :child-count n
                :scheduled-offset-ms offset
                :scheduled-at-ms (when (finite? now-ms) (+ now-ms offset))
                :cloid (cloid run-id coin kind i attempt-index)
                :kind kind
                :attempt-index attempt-index})))
          sizes)))

(defn entry-intents
  "IOC entry intents for target rows `{:coin :target-usd :market}` (rows with
  `:dropped` are skipped; a row's own `:size` is used when present, else the
  target is sized at the book mid). Side follows the target's sign; the
  limit sits at the slippage cap from the mid on the aggressive side. Coins
  without a positive mid, or whose size rounds to zero, produce no intent."
  [rows books policy {:keys [now-ms run-id]}]
  (into []
        (comp
         (remove :dropped)
         (mapcat
          (fn [{:keys [coin target-usd market] :as row}]
            (let [book (get books coin)
                  mid (:mid book)
                  sz-decimals (:sz-decimals market)
                  signed-size (if (finite? (:size row))
                                (:size row)
                                (sizing/contracts-for-target target-usd mid sz-decimals))]
              (when (and (positive? mid) (finite? signed-size) (not (zero? signed-size)))
                (child-intents {:coin coin
                                :side (if (pos? signed-size) :buy :sell)
                                :size (js/Math.abs signed-size)
                                :mid mid
                                :book book
                                :sz-decimals sz-decimals
                                :cap-bps (:slippage-cap-bps policy)
                                :policy policy
                                :kind :entry
                                :attempt-index 0
                                :reduce-only? false}
                               {:now-ms now-ms :run-id run-id}))))))
        rows))

(defn- side-total [rows side]
  (transduce (comp (filter #(= side (:side %))) (map #(js/Math.abs (or (:filled-usd %) 0)))) + 0 rows))

(defn imbalance
  "`{:long-usd :short-usd :gap-usd}` of filled rows `{:coin :side :filled-usd}`."
  [filled-rows]
  (let [long-usd (side-total filled-rows :buy)
        short-usd (side-total filled-rows :sell)]
    {:long-usd long-usd :short-usd short-usd :gap-usd (js/Math.abs (- long-usd short-usd))}))

(defn- trim-intent [row trim-usd books policy {:keys [now-ms run-id]}]
  (let [side (opposite (:side row))
        book (get books (:coin row))
        mid (:mid book)
        sz-decimals (get-in row [:market :sz-decimals])
        size (when (positive? mid)
               (min (js/Math.abs (sizing/contracts-for-target trim-usd mid sz-decimals))
                    (or (:filled-size row) js/Infinity)))]
    (cond-> {:coin (:coin row)
             :side side
             :trim-usd trim-usd
             :reduce-only? true
             :child-index 0
             :child-count 1
             :scheduled-offset-ms 0
             :scheduled-at-ms (when (finite? now-ms) now-ms)
             :kind :trim
             :attempt-index 0}
      (some? run-id) (assoc :cloid (cloid run-id (:coin row) :trim 0 0))
      (positive? mid) (assoc :size size
                             :limit-px (legal-limit-price mid (:slippage-cap-bps policy) side sz-decimals)
                             :raw-limit-px (cap-price mid (:slippage-cap-bps policy) side)))))

(defn imbalance-trim
  "Reduce-only trims when filled longs and shorts differ by more than
  `imbalance-tolerance-fraction * gross-usd` (a gap exactly at the tolerance
  is left alone). Filled rows are `{:coin :side :filled-usd}` with
  `:filled-usd` the filled notional (sign ignored); `:buy` rows are longs.

  The larger side is trimmed back to neutral (gap zero), so rounding sizes
  down can never leave the gap above tolerance. Each position on that side
  gives up a share of the gap proportional to its filled notional, listed
  largest first. Every intent carries `:trim-usd`; when `books` has a mid for
  the coin and the row has `:market`, it also carries `:size`, at most the
  row's `:filled-size`, and the capped limit, and with `opts` `{:run-id
  :now-ms}` a `:cloid`. Returns [] when within tolerance."
  ([filled-rows policy gross-usd]
   (imbalance-trim filled-rows policy gross-usd nil nil))
  ([filled-rows policy gross-usd books opts]
   (let [{:keys [long-usd short-usd gap-usd]} (imbalance filled-rows)
         tolerance (* (or (:imbalance-tolerance-fraction policy) 0) (or gross-usd 0))
         larger (if (> long-usd short-usd) :buy :sell)
         larger-total (max long-usd short-usd)]
     (if (or (<= gap-usd tolerance) (not (pos? larger-total)))
       []
       (->> filled-rows
            (filter #(= larger (:side %)))
            (filter #(pos? (js/Math.abs (or (:filled-usd %) 0))))
            (sort-by #(- (js/Math.abs (:filled-usd %))))
            (mapv (fn [row]
                    (trim-intent row
                                 (* gap-usd (/ (js/Math.abs (:filled-usd row)) larger-total))
                                 books policy opts))))))))

(defn exit-cap-bps
  "Slippage cap for exit attempt `attempt-index` (0 is the first pass): the
  entry cap plus `attempt-index * exit-cap-step-bps`."
  [policy attempt-index]
  (+ (or (:slippage-cap-bps policy) 0)
     (* (or attempt-index 0) (or (:exit-cap-step-bps policy) 0))))

(defn exit-intents
  "Reduce-only IOC closes sized from the positions actually held:
  `positions` are `{:coin :size :market}` with `:size` the signed position
  (positive long). A long sells, a short buys, at the widened exit cap from
  the book mid, split into children by the same depth rule as entry. Flat
  positions and coins without a positive mid produce no intent; the caller
  shows those as unpriced rather than skipping the close."
  ([positions books policy attempt-index]
   (exit-intents positions books policy attempt-index nil))
  ([positions books policy attempt-index {:keys [now-ms run-id]}]
   (let [cap (exit-cap-bps policy attempt-index)]
     (into []
           (mapcat
            (fn [{:keys [coin size market]}]
              (let [book (get books coin)
                    mid (:mid book)]
                (when (and (finite? size) (not (zero? size)) (positive? mid))
                  (child-intents {:coin coin
                                  :side (if (pos? size) :sell :buy)
                                  :size (js/Math.abs size)
                                  :mid mid
                                  :book book
                                  :sz-decimals (:sz-decimals market)
                                  :cap-bps cap
                                  :policy policy
                                  :kind :exit
                                  :attempt-index attempt-index
                                  :reduce-only? true}
                                 {:now-ms now-ms :run-id run-id})))))
           positions))))
