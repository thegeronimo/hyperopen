(ns hyperopen.pnl-share.round-trips
  "Rebuilds finished perp round trips from the account's own fills, so a closed
   position can be shared the way an open one is.

   A round trip is one coin's position from the fill that took it away from
   zero to the fill that brought it back to zero, or flipped it through zero.
   Fills are chained, not merely sorted: a fill only follows the previous one
   when its startPosition equals the running position. Any mismatch is a gap in
   the loaded history, and a round trip that spans a gap is dropped rather than
   summarised from part of its fills. A share card is public; a round trip that
   cannot be rebuilt exactly has no card at all."
  (:require [clojure.string :as str]
            [hyperopen.outcomes.names :as outcome-names]))

(def ^:private relative-epsilon
  1e-9)

(defn- parse-num
  [value]
  (let [n (cond
            (number? value) value
            (and (string? value) (not (str/blank? value))) (js/Number value)
            :else js/NaN)]
    (when (and (number? n) (js/isFinite n))
      n)))

(defn- magnitude
  [value]
  (js/Math.abs value))

(defn- tolerance
  [& magnitudes]
  (* relative-epsilon (apply max 1 (map magnitude magnitudes))))

(defn- zeroish?
  [value scale]
  (<= (magnitude value) (tolerance scale)))

(defn- same-size?
  [a b]
  (<= (magnitude (- a b)) (tolerance a b)))

(defn perp-coin?
  "Perp markets only: spot pairs (@107, PURR/USDC) and outcome tokens hold
   balances, not positions, so they have no round trip to share."
  [coin]
  (and (string? coin)
       (not (str/blank? coin))
       (not (str/starts-with? coin "@"))
       (not (str/includes? coin "/"))
       (not (outcome-names/outcome-coin? coin))))

(defn- signed-size
  [side size]
  (case side
    "B" size
    "A" (- size)
    nil))

(defn- normalize-fill
  [id-fn row]
  (let [coin (:coin row)
        size (parse-num (:sz row))
        signed (when (and size (pos? size))
                 (signed-size (:side row) size))
        start (parse-num (:startPosition row))
        price (parse-num (:px row))
        time-ms (parse-num (:time row))]
    (when (and (perp-coin? coin) signed start price (pos? price) time-ms)
      {:id (id-fn row)
       :coin coin
       :time-ms time-ms
       :price price
       :signed signed
       :start start
       :end (+ start signed)
       :closed-pnl (parse-num (:closedPnl row))})))

(defn- chain-head
  "The fill no other candidate leads into: where a run of same-millisecond
   fills starts when nothing before it says what the position was."
  [candidates]
  (first (filter (fn [fill]
                   (not-any? #(and (not (identical? % fill))
                                   (same-size? (:end %) (:start fill)))
                             candidates))
                 candidates)))

(defn- next-in-chain
  "Among fills sharing a timestamp, the one that continues the running
   position. Same-millisecond fills are common (one order sweeping several
   levels), so time alone cannot order them."
  [position candidates]
  (or (when (some? position)
        (first (filter #(same-size? (:start %) position) candidates)))
      (chain-head candidates)
      (first candidates)))

(defn- chain-order
  [fills]
  (loop [groups (partition-by :time-ms (sort-by :time-ms fills))
         position nil
         ordered []]
    (if-let [group (first groups)]
      (let [[ordered* position*]
            (loop [remaining (vec group)
                   position position
                   ordered ordered]
              (if (seq remaining)
                (let [fill (next-in-chain position remaining)]
                  (recur (filterv #(not (identical? % fill)) remaining)
                         (:end fill)
                         (conj ordered fill)))
                [ordered position]))]
        (recur (rest groups) position* ordered*))
      ordered)))

(defn- direction
  [value]
  (if (neg? value) :short :long))

(defn- open-trip
  [{:keys [coin time-ms price end]}]
  {:coin coin
   :side (direction end)
   :opened-ms time-ms
   :open-size (magnitude end)
   :open-notional (* price (magnitude end))
   :closes []})

(defn- add-to-trip
  [trip {:keys [price start end]}]
  (let [added (- (magnitude end) (magnitude start))]
    (-> trip
        (update :open-size + added)
        (update :open-notional + (* price added)))))

(defn- add-close
  [trip {:keys [id price signed start time-ms closed-pnl]}]
  (update trip :closes conj {:id id
                             :time-ms time-ms
                             :price price
                             :size (min (magnitude signed) (magnitude start))
                             :closed-pnl closed-pnl}))

(defn- summarise
  "The finished trip, or nil when its figures do not reconcile: every closing
   fill must carry a closed P&L, and what was closed must equal what was
   opened."
  [{:keys [coin side opened-ms open-size open-notional closes]}]
  (let [closed-size (reduce + 0 (map :size closes))
        exit-notional (reduce + 0 (map #(* (:price %) (:size %)) closes))
        pnls (map :closed-pnl closes)]
    (when (and (seq closes)
               (every? number? pnls)
               (pos? open-size)
               (pos? open-notional)
               (same-size? closed-size open-size))
      (let [realized (reduce + 0 pnls)]
        {:coin coin
         :side side
         :opened-ms opened-ms
         :closed-ms (:time-ms (peek closes))
         :size open-size
         :entry-px (/ open-notional open-size)
         :exit-px (/ exit-notional closed-size)
         :realized-pnl realized
         :return-percent (* 100 (/ realized open-notional))
         :close-fill-ids (mapv :id closes)}))))

(defn- step
  "Advances one coin's walk by one chained fill. `:trip` is the round trip in
   progress, or nil while the start of the current position is unknown."
  [{:keys [position trip finished]} {:keys [start end] :as fill}]
  (let [gap? (or (nil? position)
                 (not (same-size? start position)))
        trip (when-not gap? trip)
        flat-before? (zeroish? start end)
        flat-after? (zeroish? end start)
        flipped? (and (not flat-before?)
                      (not flat-after?)
                      (not= (neg? start) (neg? end)))
        increasing? (and (not flat-before?)
                         (not flipped?)
                         (> (magnitude end) (magnitude start)))]
    (cond
      flat-before?
      {:position end
       :trip (when-not flat-after? (open-trip fill))
       :finished finished}

      increasing?
      {:position end
       :trip (some-> trip (add-to-trip fill))
       :finished finished}

      (or flat-after? flipped?)
      (let [done (some-> trip (add-close fill) summarise)]
        {:position end
         :trip (when flipped? (open-trip fill))
         :finished (cond-> finished done (conj done))})

      :else
      {:position end
       :trip (some-> trip (add-close fill))
       :finished finished})))

(defn- coin-round-trips
  [fills]
  (:finished (reduce step
                     {:position 0 :trip nil :finished []}
                     (chain-order fills))))

(defn- unseen-by-id
  [id-fn rows]
  (second (reduce (fn [[seen kept] row]
                    (let [id (id-fn row)]
                      (if (contains? seen id)
                        [seen kept]
                        [(conj seen id) (conj kept row)])))
                  [#{} []]
                  rows)))

(defn closed-round-trips
  "Every finished round trip that the loaded fills rebuild exactly, oldest
   first per coin. `id-fn` names a fill; the same function must be used to
   look a table row up in the result. Rows sharing an id count once.

   The walk starts from a flat position of unknown history, so the oldest
   loaded fill must itself open from zero for its round trip to count."
  [rows id-fn]
  (->> (unseen-by-id id-fn (filter map? rows))
       (keep (partial normalize-fill id-fn))
       (group-by :coin)
       vals
       (mapcat coin-round-trips)
       vec))

(defn- trip-key
  [{:keys [coin side opened-ms closed-ms]}]
  [coin side opened-ms closed-ms])

(defn round-trip-lookup
  "Everything needed to find the round trip behind a Trade History row, built
   from several fill stores at once. Each store is walked on its own, because
   two stores can hold the same period at different granularity (REST pages
   aggregate by time, the websocket sends one row per trade) and mixing them
   would break the chain. Round trips found in more than one store count once."
  [sources id-fn]
  (let [trips (->> sources
                   (mapcat #(closed-round-trips % id-fn))
                   (reduce (fn [[seen kept] trip]
                             (let [k (trip-key trip)]
                               (if (contains? seen k)
                                 [seen kept]
                                 [(conj seen k) (conj kept trip)])))
                           [#{} []])
                   second)]
    {:by-id (reduce (fn [index trip]
                      (reduce #(assoc %1 %2 trip) index (:close-fill-ids trip)))
                    {}
                    trips)
     :by-coin (group-by :coin trips)}))

(defn- closing-fill
  "The row as a fill when it reduced, closed or flipped a position."
  [row]
  (when-let [{:keys [start end] :as fill} (normalize-fill (constantly nil) row)]
    (when (and (not (zeroish? start end))
               (or (< (magnitude end) (magnitude start))
                   (not= (neg? start) (neg? end))))
      fill)))

(defn round-trip-for
  "The finished round trip a closing fill belongs to, or nil. A row is matched
   by id first; failing that, by being a close of the same coin and side inside
   the round trip's open and close times, which is how a websocket row finds a
   round trip that was rebuilt from an aggregated REST page."
  [{:keys [by-id by-coin]} row id-fn]
  (or (get by-id (id-fn row))
      (when-let [{:keys [coin start time-ms]} (closing-fill row)]
        (let [side (direction start)]
          (first (filter (fn [{:keys [opened-ms closed-ms] :as trip}]
                           (and (= side (:side trip))
                                (<= opened-ms time-ms closed-ms)))
                         (get by-coin coin)))))))
