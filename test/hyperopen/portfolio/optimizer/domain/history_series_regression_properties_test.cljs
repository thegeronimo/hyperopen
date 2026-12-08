(ns hyperopen.portfolio.optimizer.domain.history-series-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.history-loader.api-v2.alignment :as alignment]
            [hyperopen.portfolio.optimizer.application.history-loader.calendar :as calendar]
            [hyperopen.portfolio.optimizer.domain.diagnostics :as diagnostics]
            [hyperopen.portfolio.optimizer.domain.history-series :as history-series]
            [hyperopen.portfolio.optimizer.domain.risk :as risk]
            [hyperopen.portfolio.optimizer.domain.risk-ledoit-wolf :as ledoit-wolf]))

(def ^:private day-ms
  (* 24 60 60 1000))

(def ^:private spike-gap
  4)

(defn- isolate-positions
  [positions]
  (reduce (fn [kept position]
            (if (or (empty? kept) (>= (- position (peek kept)) spike-gap))
              (conj kept position)
              kept))
          []
          (sort (distinct positions))))

(def ^:private spike-factor-gen
  (gen/one-of [(gen/choose 50 1000)
               (gen/fmap #(/ 1 %) (gen/choose 50 1000))]))

(def ^:private corrupted-closes-gen
  (gen/let [n (gen/choose 3 40)
            base (gen/choose 1 1000)
            steps (gen/vector (gen/choose -5 5) n)
            raw-positions (gen/vector (gen/choose 1 (max 1 (- n 2))) 0 4)
            factors (gen/vector spike-factor-gen 4)]
    (let [clean (reductions (fn [close step] (* close (+ 1 (/ step 100))))
                            base
                            (rest steps))
          positions (if (< n 3) [] (isolate-positions raw-positions))
          spikes (zipmap positions factors)]
      {:closes (vec (map-indexed (fn [idx close]
                                   (* close (get spikes idx 1)))
                                 clean))
       :spike-rows (set positions)})))

(defn- price-rows
  [closes]
  (mapv (fn [idx close] {:time-ms (* idx day-ms) :close close})
        (range)
        closes))

(defn- naive-return
  [closes [from to]]
  (- (/ (nth closes to) (nth closes from)) 1))

(defn- distance-to-spike
  [spike-rows row]
  (if (empty? spike-rows)
    js/Number.POSITIVE_INFINITY
    (apply min (map #(js/Math.abs (- row %)) spike-rows))))

(deftest return-series-drops-every-return-touching-a-corrupt-close-and-keeps-clean-ones-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [closes spike-rows]} corrupted-closes-gen]
                  (let [rows (price-rows closes)
                        returns (history-series/simple-return-series rows)
                        kept-pairs (mapv (fn [{:keys [start-ms end-ms]}]
                                           [(/ start-ms day-ms) (/ end-ms day-ms)])
                                         (history-series/return-intervals rows))
                        all-pairs (map (fn [i] [i (inc i)]) (range (dec (count closes))))
                        far? (fn [[from to]]
                               (and (>= (distance-to-spike spike-rows from) 2)
                                    (>= (distance-to-spike spike-rows to) 2)))
                        touches? (fn [[from to]]
                                   (or (contains? spike-rows from)
                                       (contains? spike-rows to)))
                        kept (set kept-pairs)]
                    (and (every? #(< (js/Math.abs %) 2) returns)
                         (= (mapv #(naive-return closes %) kept-pairs) returns)
                         (not-any? touches? kept-pairs)
                         (every? kept (filter far? all-pairs))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private upward-spike-closes-gen
  (gen/let [n (gen/choose 3 40)
            base (gen/choose 1 1000)
            steps (gen/vector (gen/choose -5 5) n)
            raw-positions (gen/vector (gen/choose 1 (max 1 (- n 2))) 0 4)
            factors (gen/vector (gen/choose 50 1000) 4)]
    (let [clean (reductions (fn [close step] (* close (+ 1 (/ step 100))))
                            base
                            (rest steps))
          positions (isolate-positions raw-positions)
          spikes (zipmap positions factors)]
      {:closes (vec (map-indexed (fn [idx close] (* close (get spikes idx 1))) clean))
       :spike-rows (set positions)})))

(defn- point-rows
  [closes]
  (mapv (fn [row]
          {:time-ms (* row day-ms)
           :return (naive-return closes [(dec row) row])})
        (range 1 (count closes))))

(deftest point-level-returns-drop-an-upward-price-spike-and-its-revert-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [closes spike-rows]} upward-spike-closes-gen]
                  (let [kept (calendar/point-return-map (point-rows closes))
                        kept-rows (set (map #(/ % day-ms) (keys kept)))
                        touches? (fn [row]
                                   (or (contains? spike-rows row)
                                       (contains? spike-rows (dec row))))]
                    (and (every? #(< (js/Math.abs %) 2) (vals kept))
                         (not-any? touches? kept-rows)
                         (every? kept-rows
                                 (filter #(and (not (touches? %))
                                               (not (touches? (dec %)))
                                               (not (touches? (inc %))))
                                         (range 1 (count closes))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private aligned-returns-gen
  (gen/let [n (gen/choose 2 30)
            returns (gen/vector (gen/fmap #(/ % 100) (gen/choose -90 150)) n)
            corrupt-at (gen/one-of [(gen/return nil) (gen/choose 0 (dec n))])
            corrupt-value (gen/one-of [(gen/fmap #(/ % 10) (gen/choose 20 5000))
                                       (gen/fmap #(- (/ % 10)) (gen/choose 20 5000))])]
    {:calendar (mapv #(* % day-ms) (range n))
     :returns (if corrupt-at (assoc returns corrupt-at corrupt-value) returns)}))

(deftest aligned-backend-returns-with-an-implausible-bar-demote-to-point-level-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [calendar returns]} aligned-returns-gen]
                  (= (every? #(< (js/Math.abs %) 2) returns)
                     (boolean
                      (#'alignment/usable-aligned-returns?
                       {:return-calendar calendar
                        :aligned-returns-by-instrument {"asset" {:returns returns}}}
                       "asset"
                       2)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private return-panel-gen
  (gen/let [assets (gen/choose 2 5)
            observations (gen/choose 6 30)
            panel (gen/vector (gen/vector (gen/fmap #(/ % 1000) (gen/choose -60 60))
                                          observations)
                              assets)
            spike (gen/one-of [(gen/return nil)
                               (gen/tuple (gen/choose 0 (dec assets))
                                          (gen/choose 0 (dec observations))
                                          (gen/fmap #(/ % 10) (gen/choose 3 3000)))])]
    (if-let [[asset idx value] spike]
      (assoc-in panel [asset idx] value)
      panel)))

(defn- warning-codes
  [result]
  (set (map :code (:warnings result))))

(deftest saturated-ledoit-wolf-shrinkage-is-always-reported-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [panel return-panel-gen]
                  (let [estimate (ledoit-wolf/estimate {:series panel :periods-per-year 365})
                        shrinkage (get-in estimate [:shrinkage :shrinkage])]
                    (= (>= shrinkage 0.99)
                       (contains? (warning-codes estimate) :risk-shrinkage-saturated)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest ragged-history-never-yields-a-silent-zero-covariance-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [panel return-panel-gen
                               short-asset gen/nat
                               dropped (gen/choose 1 3)]
                  (let [short-idx (mod short-asset (count panel))
                        ragged (update panel short-idx #(vec (drop-last dropped %)))
                        ids (mapv #(str "asset-" %) (range (count ragged)))
                        model (risk/estimate-risk-model
                               {:risk-model {:kind :ledoit-wolf-dense}
                                :periods-per-year 365
                                :history {:return-series-by-instrument (zipmap ids ragged)}})
                        covariance (:covariance model)
                        varying? (fn [series] (apply not= series))]
                    (and (contains? (warning-codes (ledoit-wolf/estimate {:series ragged
                                                                          :periods-per-year 365}))
                                    :ragged-return-series)
                         (contains? (warning-codes model) :ragged-return-series)
                         (every? (fn [i]
                                   (or (not (varying? (get (zipmap ids ragged) (nth (:instrument-ids model) i))))
                                       (pos? (get-in covariance [i i]))))
                                 (range (count ids)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private variance-gen
  (gen/one-of [(gen/fmap #(/ % 100) (gen/choose 0 2400))
               (gen/fmap #(/ % 10) (gen/choose 250 100000))]))

(deftest portfolio-diagnostics-name-every-implausible-volatility-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [variances (gen/vector variance-gen 1 6)]
                  (let [n (count variances)
                        ids (mapv #(str "asset-" %) (range n))
                        covariance (mapv (fn [i] (mapv #(if (= i %) (nth variances i) 0) (range n)))
                                         (range n))
                        plausibility (:covariance-plausibility
                                      (diagnostics/portfolio-diagnostics
                                       {:instrument-ids ids
                                        :current-weights (vec (repeat n 0))
                                        :target-weights (vec (repeat n (/ 1 n)))
                                        :lower-bounds (vec (repeat n 0))
                                        :upper-bounds (vec (repeat n 1))
                                        :covariance covariance}))
                        implausible (vec (keep (fn [[id variance]]
                                                 (when (>= (js/Math.sqrt variance) 5) id))
                                               (map vector ids variances)))]
                    (and (= implausible (:implausible-instrument-ids plausibility))
                         (= (if (seq implausible) :implausible :ok) (:status plausibility))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest every-discarded-point-return-is-named-in-a-warning-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [closes]} corrupted-closes-gen]
                  (let [points (point-rows closes)
                        warnings (calendar/plausibility-warnings
                                  [{:instrument-id "perp:TEST" :series {:points points}}])
                        rejected (filter #(= :implausible-return-observation (:code %)) warnings)]
                    (and (= (set (keep (fn [{:keys [time-ms return]}]
                                         (when (>= (js/Math.abs return) 2) [time-ms return]))
                                       points))
                            (set (map (juxt :time-ms :return) rejected)))
                         (every? #(= "perp:TEST" (:instrument-id %)) warnings)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
