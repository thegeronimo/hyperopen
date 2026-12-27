(ns hyperopen.orderbook.net-size)

(def windows [1 5 10 20 30 60])
(def default-window 1)
(def ^:private sample-ms 100)
(def ^:private gap-ms 5000)
(def ^:private retention-ms (+ (* 1000 (peek windows)) gap-ms))

(defn window [value]
  (or (some #(when (or (= value %) (= value (str %))) %) windows)
      default-window))

(defn- side-sizes [levels]
  (when (seq levels)
    {:edge (:px-num (peek levels))
     :sizes (into {} (keep (fn [{:keys [px-num sz-num]}]
                             (when (and (pos? px-num) (number? sz-num) (js/Number.isFinite sz-num))
                               [px-num sz-num]))) levels)}))

(defn snapshot [render]
  {:bid (side-sizes (:display-bids render))
   :ask (side-sizes (:display-asks render))})

(defn- prune [samples cutoff]
  (loop [xs samples]
    (if-let [[at] (first xs)]
      (if (< at cutoff) (recur (dissoc xs at)) xs)
      xs)))

(defn observe [history scope {:keys [timestamp render]}]
  (when (and (number? timestamp) (js/Number.isFinite timestamp))
    (let [last-ms (:last-ms history)
          continuous? (and (= scope (:scope history))
                           last-ms (<= 0 (- timestamp last-ms) gap-ms))
          sampled (:sampled-ms history)]
      (if (and continuous? (< 0 (- timestamp sampled) sample-ms))
        (assoc history :last-ms timestamp)
        {:scope scope :last-ms timestamp :sampled-ms timestamp
         :samples (assoc (if continuous?
                           (prune (:samples history) (- timestamp retention-ms))
                           (sorted-map))
                         timestamp (snapshot render))}))))

(defn reference [history seconds]
  (when history
    (let [target (- (:last-ms history) (* 1000 seconds))
          [at sizes] (first (rsubseq (:samples history) <= target))]
      (when (and at (< (- target at) gap-ms))
        sizes))))

(defn previous-size [baseline side px]
  (let [{:keys [edge sizes]} (get baseline side)]
    (when (and (number? edge) (number? px)
               (if (= :bid side) (>= px edge) (<= px edge)))
      (get sizes px 0))))
