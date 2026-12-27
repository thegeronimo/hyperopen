(ns hyperopen.position-risk.volatility
  (:require [clojure.string :as str]
            [hyperopen.position-risk.trade :as trade]))

(def hour 3600000)
(def half-life 72)
(def decay (js/Math.pow 2 (/ -1 half-life)))

(defn- spot-coin? [coin]
  (or (= "PURR/USDC" coin) (re-matches #"@\d+" coin)))

(defn market-coin [asset {:keys [coin market-type dex idx symbol]}]
  (let [id (or coin asset)
        venue (when (and (string? dex) (not (str/blank? dex))) dex)]
    (when (and (string? asset) (seq asset) (string? id) (seq id)
               (or (= asset id) (= asset symbol) (and venue (= asset (str venue ":" id))))
               (not (re-find #"\s" id)))
      (cond
        (not (#{:perp :hip3 :spot} (or market-type :perp))) nil
        (spot-coin? id) (when (or (nil? market-type) (= :spot market-type)) id)
        (= :spot market-type) (when (and (integer? idx) (pos? idx)) (str "@" idx))
        (re-matches #"(?:outcome|question|ladder|spot|perp):.*" id) nil
        (re-matches #"[^:/@#+]+:[^:/@#+]+" id)
        (when (or (nil? venue) (str/starts-with? id (str venue ":"))) id)
        (and (trade/native? id) (not (re-find #"^[#+]" id)))
        (cond venue (str venue ":" id)
              (not= :hip3 market-type) id)))))

(defn- venue-key [coin]
  (cond (spot-coin? coin) :spot
        (str/includes? coin ":") (first (str/split coin #":" 2))
        :else :base))

(defn boundary [t step] (* step (quot t step)))

(defn ewma-step [variance r]
  (+ (* decay variance) (* (- 1 decay) r r)))

(defn- annual [v]
  (when v (* 100 (js/Math.sqrt (* 8760 v)))))

(defn- index-bar [index {:keys [t c h l o]}]
  (if (and (number? t) (zero? (mod t hour)))
    (let [price (trade/decimal c)
          bar [(when (and price (pos? price)) price) o h l]]
      (assoc index t (when (= bar (get index t bar)) bar)))
    index))

(defn- returns-at [bars end limit]
  (loop [t (- end hour) next-close nil rs ()]
    (if-let [c (first (get bars t))]
      (let [rs* (if next-close (conj rs (js/Math.log (/ next-close c))) rs)]
        (if (= limit (count rs*))
          rs*
          (recur (- t hour) c rs*)))
      rs)))

(defn- realized [n rs]
  (when (>= (count rs) n)
    (annual (/ (reduce + (map #(* % %) (take-last n rs))) n))))

(defn forecast [network coin rows now]
  (let [expected (boundary now hour)
        bars (reduce index-bar {}
                     (filter #(and (number? (:t %)) (< (:t %) expected)
                                   (= coin (:s % coin)) (= "1h" (:i % "1h"))) rows))
        origin (some->> (keys bars) (filter #(first (get bars %))) seq (apply max) (+ hour))
        end (or origin expected)
        late? (< end expected)
        stale? (and late? (> (- now expected) 120000))
        rs (returns-at bars end 2160)
        variance (when (and (not stale?) (>= (count rs) 720))
                   (reduce ewma-step (* (first rs) (first rs)) (rest rs)))
        reason (cond (nil? origin) "No completed hourly prices"
                     stale? "Stale hourly prices"
                     (< (count rs) 720) "EWMA needs 720 consecutive hourly returns"
                     late? "Waiting for the latest hourly close")]
    {:key [network (venue-key coin) coin :1h origin :ewma-v1 half-life]
     :coin coin :origin origin :last-close-at origin
     :status (cond stale? :stale variance :ready :else :unavailable)
     :reason reason :hourly-variance variance :annual (annual variance)
     :retry? (or late? (< (count rs) 2160))
     :realized-7d (realized 168 rs) :realized-30d (realized 720 rs)
     :horizons (when variance (into {} (map (fn [h] [h (* h variance)]) [1 4 24])))
     :history (mapv (fn [days]
                      (let [t (- end (* days 24 hour))]
                        [t (realized 168 (returns-at bars t 168))]))
                    (range 29 -1 -1))}))

(defn valuation [forecast q mark liquidation mode]
  (let [v (:hourly-variance forecast)
        level (trade/decimal liquidation)]
    (when (and v (pos? v) q (not (zero? q)) mark (pos? mark))
      (let [move (* mark (js/Math.sqrt v))
            gap (when (and (#{:cross :isolated} mode) level (pos? level))
                  (* (js/Math.sign q) (- mark level)))]
        {:risk (* (js/Math.abs q) move) :origin (:origin forecast)
         :mode mode :distance (when (and gap (pos? gap)) (/ gap move))
         :crossed? (and (number? gap) (not (pos? gap)))}))))
