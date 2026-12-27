(ns hyperopen.position-risk.history
  (:require [hyperopen.position-risk.trade :as trade]
            [hyperopen.position-risk.volatility :as vol]
            [hyperopen.utils.interval :as interval]))

(def grid 5000)
(def max-age 10000)
(def minute 60000)
(def intervals [:1m :3m :5m :15m])

(defn fresh? [now at]
  (and (number? at) (<= 0 (- now at) max-age)))

(defn sample [boundary [received price]]
  (when (and (fresh? boundary received) price (pos? price))
    {:at boundary :from boundary :received received :price price :source :mark}))

(defn interval-for [now start]
  (some #(when (<= (- now start) (* 4999 (interval/interval-to-milliseconds %))) %)
        intervals))

(defn candle [step {:keys [t h l c]}]
  (let [hi (trade/decimal h) lo (trade/decimal l) close (trade/decimal c)
        width (interval/interval-to-milliseconds step)]
    (when (and (number? t) (zero? (mod t width)) hi lo close (<= lo close hi) (pos? lo))
      {:at (+ t width) :from t :price close :high hi :low lo :source step})))

(defn- result [{:keys [entry q realized]} px]
  (+ realized (* q (- px entry))))

(defn- point [{:keys [q id] :as segment} {:keys [price high low] :as observation}]
  (let [best (or (if (pos? q) high low) price)
        worst (or (if (pos? q) low high) price)]
    (assoc observation :q q :segment id :entry (:entry segment) :realized (:realized segment)
           :p (result segment price)
           :best (result segment best) :worst (result segment worst)
           :notional (* (js/Math.abs q) best))))

(defn- contiguous? [a b]
  (and a (= (:segment a) (:segment b)) (= (:source a) (:source b))
       (if (= :mark (:source a))
         (<= 0 (- (:from b) (:at a)) grid)
         (= (:at a) (:from b)))))

(defn- duration [acc b]
  (let [a (:previous acc)
        dt (if (contiguous? a b) (- (:at b) (:at a)) 0)
        bridge (- dt (if (and (pos? dt) (:summary? b)) (- (:at b) (:from b)) 0))]
    {:previous b
     :observed-ms (+ (:observed-ms acc 0) bridge (:observed-ms b 0))
     :underwater-ms (+ (:underwater-ms acc 0) (:underwater-ms b 0)
                       (if (and a (neg? (:p a))) bridge 0))}))

(defn- blocks [points]
  (reduce (fn [groups p]
            (if (contiguous? (peek (peek groups)) p)
              (conj (pop groups) (conj (peek groups) p))
              (conj groups [p])))
          [] points))

(defn- summary [group]
  (let [first-p (first group) last-p (last group)
        hi (apply max-key :price (reverse group))
        lo (apply min-key :price (reverse group))]
    (merge (select-keys (reduce duration {} group) [:underwater-ms :observed-ms])
           (select-keys last-p [:at :price :segment :source :entry :q :realized])
           {:from (:at first-p) :first-price (:price first-p) :received (:received first-p)
            :high (:price hi) :high-at (:at hi) :low (:price lo) :low-at (:at lo)
            :summary? true})))

(defn compact [points before]
  (->> points
       (filter #(and (= :mark (:source %)) (not (:summary? %)) (< (:at %) before)))
       blocks
       (mapcat #(partition-by (fn [p] (quot (:at p) minute)) %))
       (mapv summary)))

(defn- missing [start end marks]
  (let [spans (blocks marks)
        starts (cons start (map #(-> % peek :at) spans))
        ends (concat (map #(-> % first :from) spans) [end])]
    (vec (keep (fn [[a b]] (when (> (- b a) max-age) [a b])) (map vector starts ends)))))

(defn- split-segments [{:keys [segments]} marks now]
  (loop [remaining (seq segments) samples (seq marks) out []]
    (if-let [{:keys [at id] :as segment} (first remaining)]
      (let [next-fill (second remaining)
            end (or (:at next-fill) now)
            [in rest*] (split-with #((if next-fill < <=) (:at %) end) samples)
            valid (->> in
                       (filter #(and (>= (:from %) at) (>= (:received %) at)
                                     (or (not (:summary? %))
                                         (and (= id (:segment %))
                                              (= (:q segment) (:q %))
                                              (= (:entry segment) (:entry %))
                                              (= (:realized segment) (:realized %))))))
                       (mapv #(point segment %)))]
        (recur (next remaining) rest*
               (cond-> out
                 (< at end) (conj {:segment segment :end end :marks valid
                                    :holes (missing at end valid)}))))
      out)))

(defn- recovery [[a b] now]
  (let [step (or (interval-for now a) :15m)
        width (interval/interval-to-milliseconds step)
        first-bar (vol/boundary (+ a (dec width)) width)
        last-end (vol/boundary (min b now) width)
        available (max first-bar (- (vol/boundary now width) (* 4998 width)))]
    {:from a :to b :step step :width width :start first-bar
     :available available :end last-end}))

(defn windows [trade marks now]
  (->> (split-segments trade marks now)
       (mapcat :holes)
       (map #(recovery % now))
       (filter #(< (:available %) (:end %)))
       (mapv (fn [{:keys [step available end width]}]
               [step end (quot (- end available) width)]))))

(defn uncached-window [candles [step end bars]]
  (let [width (interval/interval-to-milliseconds step)
        missing (remove #(contains? candles [step %]) (range (- end (* bars width)) end width))]
    (when-let [start (first missing)]
      (let [through (+ (last missing) width)]
        [step through (quot (- through start) width)]))))

(defn- recover [segment span candles now]
  (let [{:keys [start end available width step from to]} (recovery span now)
        bar-times (range available end width)
        missing-bars (remove #(get candles [step %]) bar-times)
        bars (keep #(get candles [step %]) bar-times)
        points (mapv #(point segment %) bars)
        excluded (- to from (* width (max 0 (quot (- end start) width))))]
    {:span span :points points :excluded excluded
     :gaps (cond-> (mapv #(vector % (+ % width)) missing-bars)
             (< start available) (conj [start (min to available)])
             (and (empty? points) (>= (- to from) width)) (conj span))
     :partial? (or (< start available)
                   (< (count points) (quot (- end start) width))
                   (and (empty? points) (>= (- to from) width)))}))

(defn- build-segment [candles now {:keys [segment marks holes]}]
  (let [recovered (mapv #(recover segment % candles now) holes)
        points (vec (sort-by :at (into marks (mapcat :points recovered))))]
    {:points points :partial? (or (empty? points) (some :partial? recovered))
     :excluded (reduce + 0 (map :excluded recovered))
     :gaps (vec (mapcat :gaps recovered))}))

(defn- extreme [points field better?]
  (reduce (fn [a b] (if (or (nil? a) (better? (field b) (field a))) b a)) nil points))

(defn- excursions [{:keys [coverage coverage-start peak trough]} gross]
  (let [values (merge {:mae (min 0 (:worst trough)) :mfe (max 0 (:best peak))}
                      (trade/giveback (:best peak) (:notional peak) gross))]
    (if (= :partial coverage)
      (when coverage-start {:observed values})
      values)))

(defn evaluate
  [{:keys [segments opened-at] :as trade} marks candles now current]
  (let [parts (mapv #(build-segment candles now %) (split-segments trade marks now))
        points (vec (mapcat :points parts))
        last-segment (peek segments)
        live (when current (point last-segment current))
        seed (point (first segments) {:at opened-at :from opened-at :source :open
                                      :price (:entry (first segments))})
        partial? (boolean (some :partial? parts))
        all (cond-> (if (and partial? (seq points)) points (into [seed] points)) live (conj live))
        peak (extreme all :best >)
        trough (extreme all :worst <)
        excluded (reduce + 0 (map :excluded parts))
        steps (vec (distinct (remove #{:mark} (map :source points))))
        durations (reduce duration {} points)
        coverage (cond partial? :partial (seq steps) :estimated
                       (pos? excluded) :boundary :else :sampled)
        path {:coverage coverage :steps steps :excluded-ms excluded
              :gaps (vec (mapcat :gaps parts))
              :coverage-start (:from (first points)) :as-of (:at (peek all))
              :observed-ms (:observed-ms durations 0)
              :underwater-ms (:underwater-ms durations 0)
              :peak peak :trough trough :peak-notional (:notional peak)
              :points all}]
    (merge path (excursions path (:p live)))))

(defn plot-points [points]
  (if (< (count points) 400)
    points
    (->> (partition-all (js/Math.ceil (/ (count points) 100)) points)
         (mapcat (fn [chunk]
                   (sort-by :at (distinct [(first chunk) (extreme chunk :best >)
                                           (extreme chunk :worst <) (last chunk)]))))
         vec)))

(defn with-current [path trade mark now]
  (if (and path mark)
    (let [live (point (peek (:segments trade)) {:price mark :at now :from now :source :mark})
          peak (if (> (:p live) (get-in path [:peak :best])) live (:peak path))
          trough (if (< (:p live) (get-in path [:trough :worst])) live (:trough path))
          updated (assoc path :peak peak :trough trough :as-of now :peak-notional (:notional peak)
                         :points (conj (:points path) live))]
      (merge updated (excursions updated (:p live))))
    path))

(defn without-current [path]
  (cond-> (dissoc path :giveback :giveback-pct)
    (:observed path) (update :observed dissoc :giveback :giveback-pct)))
