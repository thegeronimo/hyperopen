(ns hyperopen.position-risk.trade
  (:require [clojure.string :as str]
            [hyperopen.domain.trading.precision :as precision]
            [hyperopen.pnl-share.round-trips :as trips]))

(def decimal trips/parse-num)

(defn native? [coin]
  (and (trips/perp-coin? coin) (not (str/includes? coin ":"))))

(defn venue [coin]
  (cond (not (trips/perp-coin? coin)) :spot
        (str/includes? coin ":") (first (str/split coin #":" 2))
        :else :base))

(defn- normalize [quote row]
  (when-let [fill (trips/normalize-fill :tid row)]
    (when (and (some? (:id fill)) (pos? (:time-ms fill)))
      (let [token (some-> (:feeToken row) str/trim)
            amount (decimal (:fee row))]
        (-> fill
            (dissoc :closed-pnl)
            (assoc :fee (when (and quote (= quote token)) amount)
                   :fee-token token :fee-amount amount))))))

(defn- same-size? [a b]
  (< (js/Math.abs (- a b)) 1e-9))

(defn- unique-fills [quote rows]
  (reduce (fn [by-id row]
            (let [{:keys [id] :as fill} (normalize quote row)]
              (if (and fill (= fill (get by-id id fill)))
                (assoc by-id id fill)
                (reduced nil))))
          {} rows))

(defn- opening-chain [fills size]
  (loop [groups (seq (partition-by :time-ms (sort-by :time-ms > fills)))
         target size
         chain ()]
    (when-let [group (first groups)]
      (let [matches (filter #(same-size? (:end %) target) group)
            {:keys [start end] :as fill} (first matches)]
        (when (and fill (nil? (second matches)))
          (let [chain* (conj chain fill)
                remaining (remove #(= (:id %) (:id fill)) group)]
            (if (or (zero? start) (neg? (* start end)))
              chain*
              (recur (cond-> (next groups) (seq remaining) (conj remaining))
                     start chain*))))))))

(defn- apply-fill [{:keys [entry realized fees fee-totals]}
                   {:keys [start end signed price fee time-ms id fee-token fee-amount]}]
  (let [opening? (nil? entry)
        add? (pos? (* start signed))
        amount (js/Math.abs signed)
        share (if opening? (/ (js/Math.abs end) amount) 1)
        allocated (when fee (* fee share))]
    {:at time-ms :id id :q end
     :fee-totals (cond-> (or fee-totals {})
                   (and fee-token fee-amount)
                   (update fee-token (fnil + 0) (* share fee-amount)))
     :entry (cond opening? price
                  add? (/ (+ (* (js/Math.abs start) entry) (* amount price))
                          (js/Math.abs end))
                  :else entry)
     :realized (cond opening? 0
                     add? realized
                     :else (+ realized (* amount (js/Math.sign start) (- price entry))))
     :fees (when (and allocated (or opening? fees)) (+ (or fees 0) allocated))}))

(defn- entry-matches? [reported replayed size-decimals chain]
  (let [difference (abs (- reported replayed))
        decimals (precision/max-price-decimals :perp size-decimals)]
    (if (some? decimals)
      (let [unit (js/Math.pow 10 (- decimals))
            epsilon (* 8 js/Number.EPSILON (max 1 reported))]
        (or (<= difference epsilon)
            (and (< (+ difference epsilon) unit)
                 (some #(pos? (* (:start %) (:signed %))) (rest chain)))))
      (<= difference (max 0.000001 (* reported 1e-7))))))

(defn reconcile
  "Rows are a complete individual-fill suffix for one effective account.
   Only an identical overlapping execution can extend that suffix backwards."
  [scope {:keys [coin szi entryPx quote szDecimals]} rows checkpoint]
  (let [q (decimal szi)
        quote (or quote (when (native? coin) "USDC"))
        entry (decimal entryPx)
        fresh (unique-fills quote (filter #(= coin (:coin %)) rows))
        prior (when (and (= scope (:scope checkpoint)) (= coin (:coin checkpoint)))
                (:chain checkpoint))
        oldest (when (seq fresh) (apply min (map :time-ms (vals fresh))))
        overlap? (some #(= % (get fresh (:id %))) prior)
        fills (cond-> (vals fresh)
                overlap? (concat (filter #(< (:time-ms %) oldest) prior)))
        chain (when (and (trips/perp-coin? coin) q (not (zero? q)) entry (pos? entry) (seq fresh))
                (opening-chain fills q))]
    (when (seq chain)
      (let [segments (vec (rest (reductions apply-fill nil chain)))
            final (peek segments)
            opening (first chain)]
        (when (entry-matches? entry (:entry final) szDecimals chain)
          (merge final
                 {:scope scope :coin coin :quote quote :opened-at (:time-ms opening)
                  :key (conj scope (venue coin) coin (:id opening) (if (pos? q) :long :short))
                  :flip? (not (zero? (:start opening)))
                  :chain (vec chain) :segments segments}))))))

(defn includes? [{:keys [at segments]} {:keys [tid time]}]
  (or (and at (number? time) (< time at))
      (boolean (some #(= tid (:id %)) segments))))

(defn ledger-value [{:keys [coin opened-at q]} {:keys [from through rows]} now]
  (when (and from (<= from opened-at) through
             (= (quot through 3600000) (quot now 3600000)))
    (let [events (filter #(and (= coin (:coin %)) (<= opened-at (:time-ms %) through)) rows)
          hours (map #(quot (:time-ms %) 3600000) events)
          due (range (inc (quot opened-at 3600000)) (inc (quot through 3600000)))]
      (when (and (= (count hours) (count due)) (= (set hours) (set due))
                 (every? #(and (> (:time-ms %) opened-at)
                               (pos? (* q (:position-size-raw %)))
                               (number? (:payment-usdc-raw %))) events))
        (reduce + 0 (map :payment-usdc-raw events))))))

(defn totals [{:keys [q entry realized fees flip?] :as trade} position ledger mark now]
  (let [cost (decimal (get-in position [:cumFunding :sinceOpen]))
        verified (when (= "USDC" (:quote trade "USDC")) (ledger-value trade ledger now))
        funding (cond (some? verified) verified
                      (and cost (not flip?)) (- cost))
        unrealized (when mark (* q (- mark entry)))
        gross (when unrealized (+ realized unrealized))]
    {:gross gross :realized realized :unrealized unrealized :fees fees :funding funding
     :net (when (and gross fees funding) (- (+ gross funding) fees))}))

(defn giveback [peak peak-notional gross]
  (when (and peak gross)
    (let [amount (- peak gross)]
      {:giveback amount
       :giveback-pct (when (and peak-notional (> peak (* 0.0005 peak-notional)))
                       (* 100 (/ amount peak)))})))
