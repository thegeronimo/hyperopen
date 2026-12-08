(ns hyperopen.strategies.infrastructure.wire
  "Exchange wire shapes for Strategies orders (HO-SPEC-015 section 6).

  Every Strategies order is an IOC limit with a client order id; closes and
  trims carry `:r true`. Prices and sizes are rendered from decimals so the
  wire never sees exponent notation. A builder-deployed perp's asset id is
  `100000 + dex-index * 10000 + universe-index`; the base dex uses the
  universe index alone."
  (:require [clojure.string :as str]
            [hyperopen.domain.trading.precision :as precision]))

(def builder-perp-asset-id-base 100000)
(def builder-perp-asset-id-stride 10000)

(defn dex-index
  "Position of `dex` in the raw `perpDexs` payload (the base dex, `nil` or
  `\"\"`, is index 0). Nil when the dex is not listed."
  [perp-dexs dex]
  (let [dex* (or (some-> dex str str/trim not-empty) "")]
    (if (= "" dex*)
      0
      (some (fn [[i entry]]
              (when (and (map? entry) (= dex* (some-> (or (:name entry) (get entry "name")) str)))
                i))
            (map-indexed vector perp-dexs)))))

(defn asset-id
  [dex-index idx]
  (when (and (integer? dex-index) (integer? idx) (>= dex-index 0) (>= idx 0))
    (if (zero? dex-index)
      idx
      (+ builder-perp-asset-id-base (* dex-index builder-perp-asset-id-stride) idx))))

(defn asset-ids
  "`{coin asset-id}` for `markets` (`{coin {:idx n}}`) on the dex at `dex-index`."
  [dex-index markets]
  (into {}
        (keep (fn [[coin market]]
                (when-let [id (asset-id dex-index (:idx market))]
                  [coin id])))
        markets))

(defn number-string
  [x]
  (when-let [d (precision/number->decimal x)]
    (when (precision/pos-dec? d)
      (precision/decimal->string d))))

(defn wire-order
  "One IOC limit for `intent` (`{:coin :side :size :limit-px :reduce-only?
  :cloid}`), or nil when anything needed is missing."
  [asset-ids intent]
  (let [a (get asset-ids (:coin intent))
        p (number-string (:limit-px intent))
        s (number-string (:size intent))
        c (:cloid intent)]
    (when (and (integer? a) p s (string? c) (seq c) (contains? #{:buy :sell} (:side intent)))
      (array-map :a a
                 :b (= :buy (:side intent))
                 :p p
                 :s s
                 :r (true? (:reduce-only? intent))
                 :t {:limit {:tif "Ioc"}}
                 :c c))))

(defn order-action
  "The `order` action for `intents`, in their order, or nil when any intent
  cannot be put on the wire (no partial action is ever sent)."
  [asset-ids intents]
  (let [orders (mapv #(wire-order asset-ids %) intents)]
    (when (and (seq orders) (every? some? orders))
      (array-map :type "order" :orders orders :grouping "na"))))

(defn- safe-oid [oid]
  (let [n (cond (number? oid) oid
                (and (string? oid) (re-matches #"\d+" oid)) (js/Number oid))]
    (when (and (number? n) (js/Number.isSafeInteger n)) n)))

(defn cancel-action
  "A `cancel` for `open-orders` (`{:coin :oid}`) whose asset and oid are
  known; nil when none qualify."
  [asset-ids open-orders]
  (let [cancels (into []
                      (keep (fn [{:keys [coin oid]}]
                              (let [a (get asset-ids coin)
                                    o (safe-oid oid)]
                                (when (and (integer? a) o)
                                  (array-map :a a :o o)))))
                      open-orders)]
    (when (seq cancels)
      (array-map :type "cancel" :cancels cancels))))
