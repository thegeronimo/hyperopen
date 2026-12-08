(ns hyperopen.vol-range.domain.report-marks-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.vol-range.contracts :as contracts]
            [hyperopen.vol-range.domain.report-marks :as marks]
            [hyperopen.vol-range.infrastructure.report-reads :as report-reads]))

(def ^:private hour 3600000)
(def ^:private margin (:mark-clock-margin-ms contracts/report-policy))

(def ^:private valid-closes ["100" "2.5" "0.0001" "81234.5"])
(def ^:private invalid-closes ["0" "-1" "abc" "" nil])

(def ^:private gen-row
  (gen/let [hour-index (gen/choose 0 8)
            aligned? (gen/frequency [[8 (gen/return true)] [1 (gen/return false)]])
            as-text? gen/boolean
            valid? (gen/frequency [[5 (gen/return true)] [1 (gen/return false)]])
            close (gen/elements (if valid? valid-closes invalid-closes))]
    (let [open (+ (* hour hour-index) (if aligned? 0 1234))]
      {:t (if (and aligned? as-text?) (str open) open) :c close
       :aligned? aligned? :open open :valid? valid?})))

(def ^:private gen-rows (gen/vector gen-row 0 8))

(def ^:private gen-requested-at
  (gen/one-of [(gen/let [h (gen/choose 0 10)
                         delta (gen/elements [-1 0 1 1000 (dec margin) margin (inc margin) hour (* 2 hour)])]
                 (+ (* h hour) hour delta))
               (gen/choose 0 (* 14 hour))]))

(defn- raw [rows] (mapv #(select-keys % [:t :c]) rows))

(defn- oracle-kept [rows requested-at]
  (let [aligned-opens (map :open (filter :aligned? rows))]
    (into {}
          (keep (fn [{:keys [aligned? valid? open c]}]
                  (when (and aligned? valid?
                             (or (some #(> % open) aligned-opens)
                                 (>= requested-at (+ open hour margin))))
                    [open c])))
          rows)))

(deftest normalize-candles-keeps-exactly-the-provably-completed-hours-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows gen-rows requested-at gen-requested-at]
                  (= (oracle-kept rows requested-at)
                     (marks/normalize-candles (raw rows) requested-at))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest newest-candle-is-never-a-mark-before-the-clock-margin-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows gen-rows requested-at gen-requested-at]
                  (let [aligned-opens (map :open (filter :aligned? rows))
                        newest (when (seq aligned-opens) (apply max aligned-opens))
                        kept (marks/normalize-candles (raw rows) requested-at)]
                    (or (nil? newest)
                        (>= requested-at (+ newest hour margin))
                        (not (contains? kept newest))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest clock-ahead-of-venue-single-candle-is-dropped-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [h (gen/choose 0 1000)
                               ahead (gen/choose 0 (dec margin))
                               close (gen/elements valid-closes)]
                  (let [open (* h hour)]
                    (and (= {} (marks/normalize-candles [{:t open :c close}] (+ open hour ahead)))
                         (= {open close}
                            (marks/normalize-candles [{:t open :c close}] (+ open hour margin)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest merge-read-never-proves-an-unfinished-hour-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows gen-rows
                               requested-at gen-requested-at
                               from-hour (gen/choose 0 4)
                               span (gen/choose 1 10)]
                  (let [from (* from-hour hour)
                        to (+ from (* span hour))
                        raw-rows (raw rows)
                        aligned-opens (map :open (filter :aligned? rows))
                        by-venue (when (seq aligned-opens) (apply max aligned-opens))
                        by-clock (inc (- requested-at hour margin))
                        bound (max (or by-venue by-clock) by-clock)
                        entry (marks/merge-read nil {:candles raw-rows :complete? true :requested-at-ms requested-at} [from to])
                        expected-end (min to bound)]
                    (and (= (if (< from expected-end) [[from expected-end]] []) (vec (:covered entry)))
                         (every? #(and (<= from %) (< % to) (< % bound)) (keys (:closes entry)))
                         (every? pos? (map js/parseFloat (vals (:closes entry))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- first-candle-request [from-ms to-ms]
  (let [requests (atom [])
        post-info! (fn [body _opts]
                     (swap! requests conj (get body "req"))
                     (js/Promise.resolve []))]
    (report-reads/read-hourly-candles! post-info! {:coin "VRT" :from-ms from-ms :to-ms to-ms
                                                   :now-ms! (constantly 0)})
    (first @requests)))

(defn- end-exclusive-venue-returns? [request open-ms]
  (and (<= (get request "startTime") open-ms)
       (< open-ms (get request "endTime"))))

(deftest first-candle-page-reaches-the-candle-opening-at-the-window-end-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [to-hour (gen/choose 1 500000)
                               span-hours (gen/choose 1 30000)
                               from-offset (gen/choose 0 (dec hour))]
                  (let [to-ms (* hour to-hour)
                        from-ms (- to-ms (* hour span-hours) from-offset)
                        request (first-candle-request from-ms to-ms)
                        end (get request "endTime")]
                    (and (= "1h" (get request "interval"))
                         (< to-ms end (+ to-ms hour))
                         (end-exclusive-venue-returns? request to-ms)
                         (end-exclusive-venue-returns? request (- to-ms hour))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
