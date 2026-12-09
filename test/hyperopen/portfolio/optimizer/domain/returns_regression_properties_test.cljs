(ns hyperopen.portfolio.optimizer.domain.returns-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.history-loader :as history-loader]
            [hyperopen.portfolio.optimizer.application.history-loader.normalization :as normalization]
            [hyperopen.portfolio.optimizer.domain.returns :as returns]))

(def ^:private year-days
  365.2425)

(def ^:private vault-id
  "vault:0x1111111111111111111111111111111111111111")

(def ^:private perp-id
  "perp:BTC")

(defn- finite-double
  [min-value max-value]
  (gen/double* {:min min-value
                :max max-value
                :NaN? false
                :infinite? false}))

(defn- interval-for-years
  [dt-years]
  {:dt-days (* dt-years year-days)
   :dt-years dt-years})

(def ^:private daily-interval
  {:dt-days 1
   :dt-years (/ 1 year-days)})

(def ^:private original-failing-observations
  [{:r 0.1 :dt-years 0.5}
   {:r 0.1 :dt-years 0.5}])

(def ^:private sparse-observation-gen
  (gen/fmap (fn [[r dt-years]]
              {:r r :dt-years dt-years})
            (gen/tuple (finite-double -0.9 2.0)
                       (finite-double 0.02 2.0))))

(def ^:private sparse-observations-gen
  (gen/frequency [[1 (gen/return original-failing-observations)]
                  [9 (gen/vector sparse-observation-gen 1 8)]]))

(def ^:private geometric-kind-gen
  (gen/elements [:historical-mean :black-litterman]))

(def ^:private any-kind-gen
  (gen/elements [:historical-mean :black-litterman :ew-mean]))

(def ^:private periods-per-year-gen
  (gen/choose 1 365))

(defn- close-relative?
  [expected actual]
  (and (number? actual)
       (<= (js/Math.abs (- expected actual))
           (* 1e-9 (max 1 (js/Math.abs expected) (js/Math.abs actual))))))

(defn- compounded-annual-rate
  [observations]
  (let [growth (reduce * 1 (map #(+ 1 (:r %)) observations))
        years (reduce + 0 (map :dt-years observations))]
    (- (js/Math.pow growth (/ 1 years)) 1)))

(defn- estimate
  [kind periods-per-year history]
  (returns/estimate-expected-returns
   {:return-model (cond-> {:kind kind}
                    (= :ew-mean kind) (assoc :alpha 0.2))
    :periods-per-year periods-per-year
    :history history}))

(defn- return-component
  [result instrument-id]
  (get-in result [:decomposition-by-instrument instrument-id :return-component]))

(defn- common-history
  [instrument-id observations]
  {:return-series-by-instrument {instrument-id (mapv :r observations)}
   :return-intervals (mapv (comp interval-for-years :dt-years) observations)})

(deftest sparse-interval-historical-mean-is-the-compounded-annual-rate-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [kind geometric-kind-gen
                               periods-per-year periods-per-year-gen
                               observations sparse-observations-gen]
                  (close-relative?
                   (compounded-annual-rate observations)
                   (return-component (estimate kind
                                               periods-per-year
                                               (common-history perp-id observations))
                                     perp-id))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- constant-rate-observations
  [annual-rate dt-years-list]
  (mapv (fn [dt-years]
          {:r (- (js/Math.pow (+ 1 annual-rate) dt-years) 1)
           :dt-years dt-years})
        dt-years-list))

(deftest constant-annual-rate-intervals-estimate-that-rate-for-every-geometric-model-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [kind geometric-kind-gen
                               periods-per-year periods-per-year-gen
                               annual-rate (finite-double -0.5 1.5)
                               dt-years-list (gen/vector (finite-double 0.02 2.0) 1 8)]
                  (let [observations (constant-rate-observations annual-rate dt-years-list)
                        estimated (return-component
                                   (estimate kind
                                             periods-per-year
                                             (common-history perp-id observations))
                                   perp-id)]
                    (and (number? estimated)
                         (< (js/Math.abs (- annual-rate estimated)) 1e-9)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- ew-linear-annual-rate
  [observations alpha]
  (let [n (count observations)
        weights (mapv #(js/Math.pow (- 1 alpha) (- (dec n) %)) (range n))]
    (/ (reduce + 0 (map (fn [{:keys [r dt-years]} weight]
                          (* weight (/ r dt-years)))
                        observations
                        weights))
       (reduce + 0 weights))))

(deftest constant-annual-rate-intervals-ew-mean-weighs-each-interval-linearly-annualized-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [periods-per-year periods-per-year-gen
                               annual-rate (finite-double -0.5 1.5)
                               dt-years-list (gen/vector (finite-double 0.02 2.0) 1 8)]
                  (let [observations (constant-rate-observations annual-rate dt-years-list)
                        estimated (return-component
                                   (estimate :ew-mean
                                             periods-per-year
                                             (common-history perp-id observations))
                                   perp-id)]
                    (close-relative? (ew-linear-annual-rate observations 0.2) estimated))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest sparse-interval-estimate-ignores-periods-per-year-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [kind any-kind-gen
                               periods-a periods-per-year-gen
                               periods-b periods-per-year-gen
                               observations sparse-observations-gen]
                  (let [history (common-history perp-id observations)]
                    (= (return-component (estimate kind periods-a history) perp-id)
                       (return-component (estimate kind periods-b history) perp-id)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest daily-interval-historical-mean-keeps-the-periods-per-year-scaled-mean-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [kind geometric-kind-gen
                               periods-per-year periods-per-year-gen
                               series (gen/vector (finite-double -0.5 0.5) 1 12)]
                  (let [history {:return-series-by-instrument {perp-id series}
                                 :return-intervals (vec (repeat (count series) daily-interval))}
                        mean (/ (reduce + 0 series) (count series))]
                    (close-relative?
                     (* periods-per-year mean)
                     (return-component (estimate kind periods-per-year history) perp-id)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private common-interval-gen
  (gen/one-of [(gen/return daily-interval)
               (gen/fmap interval-for-years (finite-double 0.001 1.5))]))

(def ^:private common-window-gen
  (gen/bind (gen/choose 1 8)
            (fn [n]
              (gen/hash-map
               :intervals (gen/vector common-interval-gen n)
               :vault-series (gen/vector (finite-double -0.5 0.5) n)
               :perp-series (gen/vector (finite-double -0.5 0.5) n)))))

(defn- override-history
  [common override-observations]
  {:return-series-by-instrument {vault-id (:vault-series common)
                                 perp-id (:perp-series common)}
   :return-intervals (:intervals common)
   :expected-return-series-by-instrument {vault-id (mapv :r override-observations)}
   :expected-return-intervals-by-instrument
   {vault-id (mapv (comp interval-for-years :dt-years) override-observations)}})

(deftest expected-return-series-override-is-the-only-source-for-its-instrument-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [kind any-kind-gen
                               periods-per-year periods-per-year-gen
                               override-observations sparse-observations-gen
                               common common-window-gen
                               other-common common-window-gen]
                  (let [history (override-history common override-observations)
                        other-history (override-history other-common override-observations)
                        estimated (return-component (estimate kind periods-per-year history)
                                                    vault-id)
                        other-estimated (return-component
                                         (estimate kind periods-per-year other-history)
                                         vault-id)]
                    (and (number? estimated)
                         (= estimated other-estimated)
                         (or (= :ew-mean kind)
                             (close-relative? (compounded-annual-rate override-observations)
                                              estimated))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest instruments-without-an-override-still-use-the-common-window-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [kind any-kind-gen
                               periods-per-year periods-per-year-gen
                               override-observations sparse-observations-gen
                               common common-window-gen]
                  (let [history (override-history common override-observations)
                        common-only (dissoc history
                                            :expected-return-series-by-instrument
                                            :expected-return-intervals-by-instrument)]
                    (= (return-component (estimate kind periods-per-year common-only) perp-id)
                       (return-component (estimate kind periods-per-year history) perp-id)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private day-ms
  (* 24 60 60 1000))

(def ^:private epoch-ms
  (.getTime (js/Date. "2024-01-01T00:00:00.000Z")))

(def ^:private vault-a
  "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(def ^:private vault-b
  "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

(defn- vault-instrument-id
  [address]
  (str "vault:" address))

(defn- day->ms
  [day]
  (+ epoch-ms (* day day-ms)))

(defn- near?
  [expected actual]
  (and (number? actual)
       (<= (js/Math.abs (- expected actual))
           (* 1e-9 (max 1 (js/Math.abs expected))))))

(defn- compounded-annual-growth-of-rows
  [rows]
  (let [first-row (first rows)
        last-row (last rows)
        span-days (/ (- (:time-ms last-row) (:time-ms first-row)) day-ms)]
    (- (js/Math.pow (/ (:close last-row) (:close first-row))
                    (/ year-days span-days))
       1)))

(defn- close-ratio-returns
  [rows]
  (mapv (fn [[previous current]]
          (- (/ (:close current) (:close previous)) 1))
        (partition 2 1 rows)))

(defn- historical-mean-return-component
  [aligned instrument-id]
  (get-in (returns/estimate-expected-returns
           {:return-model {:kind :historical-mean}
            :history aligned})
          [:decomposition-by-instrument instrument-id :return-component]))

(def ^:private day-set-gen
  (gen/fmap (fn [days] (vec (sort days)))
            (gen/set (gen/choose 0 900) {:min-elements 0 :max-elements 12})))

(def ^:private close-gen
  (gen/choose 60 150))

(def ^:private perp-universe-gen
  (gen/let [shared-days (gen/fmap (fn [days] (vec (sort days)))
                                  (gen/set (gen/choose 0 900) {:min-elements 2 :max-elements 10}))
            btc-extra day-set-gen
            eth-extra day-set-gen
            btc-closes (gen/vector close-gen 24)
            eth-closes (gen/vector close-gen 24)]
    (let [rows (fn [days closes]
                 (mapv (fn [day close]
                         {:time-ms (day->ms day)
                          :close close})
                       (sort (distinct days))
                       (cycle closes)))]
      {"BTC" (rows (concat shared-days btc-extra) btc-closes)
       "ETH" (rows (concat shared-days eth-extra) eth-closes)})))

(defn- align-perps
  [rows-by-coin]
  (history-loader/align-history-inputs
   {:universe (mapv (fn [coin]
                      {:instrument-id (str "perp:" coin)
                       :market-type :perp
                       :coin coin})
                    (keys rows-by-coin))
    :candle-history-by-coin (into {}
                                  (map (fn [[coin rows]]
                                         [coin (mapv (fn [{:keys [time-ms close]}]
                                                       {:time time-ms
                                                        :close (str close)})
                                                     rows)]))
                                  rows-by-coin)
    :as-of-ms (+ (day->ms 901) day-ms)
    :stale-after-ms (* 2 day-ms)}))

(deftest aligned-return-intervals-match-every-return-series-and-span-the-calendar-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [rows-by-coin perp-universe-gen]
                  (let [aligned (align-perps rows-by-coin)
                        calendar (:calendar aligned)
                        intervals (:return-intervals aligned)
                        span-years (/ (- (last calendar) (first calendar))
                                      (* year-days day-ms))]
                    (and (<= 2 (count calendar))
                         (every? (fn [[_ series]]
                                   (= (count series) (count intervals)))
                                 (:return-series-by-instrument aligned))
                         (= (vec (butlast calendar)) (mapv :start-ms intervals))
                         (= (vec (rest calendar)) (mapv :end-ms intervals))
                         (near? span-years (reduce + 0 (map :dt-years intervals)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest aligned-perp-historical-mean-is-its-own-compounded-annual-growth-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [rows-by-coin perp-universe-gen]
                  (let [aligned (align-perps rows-by-coin)]
                    (every? (fn [[coin rows]]
                              (near? (compounded-annual-growth-of-rows rows)
                                     (historical-mean-return-component
                                      aligned
                                      (str "perp:" coin))))
                            rows-by-coin))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- summary-from-points
  [points]
  {:accountValueHistory (mapv (fn [{:keys [time-ms pnl]}]
                                [time-ms (+ 1000 pnl)])
                              points)
   :pnlHistory (mapv (fn [{:keys [time-ms pnl]}]
                       [time-ms pnl])
                     points)})

(defn- points-on-days
  [days pnl-levels]
  (mapv (fn [day pnl]
          {:time-ms (day->ms day) :pnl pnl})
        days
        (cycle pnl-levels)))

(def ^:private pnl-steps-gen
  (gen/vector (gen/choose -20 20) 1 12))

(def ^:private dense-days-gen
  (gen/fmap (fn [[span skipped]]
              (vec (remove skipped (range (inc span)))))
            (gen/tuple (gen/choose 370 420)
                       (gen/set (gen/choose 1 369) {:max-elements 60}))))

(def ^:private sparse-days-gen
  (gen/fmap (fn [steps] (vec (reductions + 0 steps)))
            (gen/vector (gen/choose 10 30) 40 60)))

(def ^:private long-all-time-portfolio-gen
  (gen/let [all-time-days (gen/frequency [[1 dense-days-gen] [1 sparse-days-gen]])
            pnl-steps pnl-steps-gen
            recent-steps pnl-steps-gen]
    (let [last-day (last all-time-days)
          recent (fn [window-days]
                   (summary-from-points
                    (points-on-days (range (- last-day window-days) (inc last-day) (max 1 (quot window-days 4)))
                                    recent-steps)))]
      {:all-time (summary-from-points (points-on-days all-time-days pnl-steps))
       :six-month (recent 182)
       :month (recent 30)
       :week (recent 7)})))

(deftest vault-without-direct-one-year-never-falls-back-to-a-shorter-window-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [portfolio long-all-time-portfolio-gen]
                  (let [{:keys [source history]} (first (normalization/vault-history-candidates
                                                         {:portfolio portfolio}))
                        span-ms (- (:time-ms (last history)) (:time-ms (first history)))]
                    (and (not (contains? #{:direct-six-month :direct-three-month
                                           :direct-month :direct-week :direct-day}
                                         source))
                         (>= span-ms (* 365 day-ms))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private sparse-even-steps-gen
  (gen/vector (gen/elements [4 6 8]) 32 40))

(defn- sparse-lane-days
  [offset steps]
  (let [days (vec (reductions + offset steps))]
    (when (< (- (last days) (first days)) 360)
      days)))

(def ^:private disjoint-vault-portfolios-gen
  (gen/let [a-steps sparse-even-steps-gen
            b-steps sparse-even-steps-gen
            a-pnl pnl-steps-gen
            b-pnl pnl-steps-gen
            month-pnl pnl-steps-gen]
    (let [a-days (or (sparse-lane-days 0 a-steps) (sparse-lane-days 0 (take 32 (repeat 4))))
          b-days (or (sparse-lane-days 1 b-steps) (sparse-lane-days 1 (take 32 (repeat 4))))
          month-start (+ 2 (max (last a-days) (last b-days)))
          month (summary-from-points (points-on-days (range month-start (+ month-start 30) 4)
                                                     month-pnl))]
      {vault-a {:portfolio {:all-time (summary-from-points (points-on-days a-days a-pnl))
                            :month month}}
       vault-b {:portfolio {:all-time (summary-from-points (points-on-days b-days b-pnl))
                            :month month}}})))

(defn- align-vaults
  [details-by-address]
  (history-loader/align-history-inputs
   {:universe (mapv (fn [address]
                      {:instrument-id (vault-instrument-id address)
                       :market-type :vault
                       :coin (vault-instrument-id address)
                       :vault-address address})
                    (keys details-by-address))
    :vault-details-by-address details-by-address
    :as-of-ms (day->ms 2000)
    :stale-after-ms (* 2 day-ms)}))

(deftest vault-expected-returns-come-from-its-own-history-not-the-common-window-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [details-by-address disjoint-vault-portfolios-gen]
                  (let [aligned (align-vaults details-by-address)]
                    (and
                     (= {:kind :common-vault-window :window :month}
                        (select-keys (:alignment-source aligned) [:kind :window]))
                     (every? (fn [[address details]]
                              (let [id (vault-instrument-id address)
                                    own-rows (normalization/normalize-vault-history details)]
                                (and (= (close-ratio-returns own-rows)
                                        (get-in aligned [:expected-return-series-by-instrument id]))
                                     (= (mapv (fn [[previous current]]
                                                (/ (- (:time-ms current) (:time-ms previous))
                                                   day-ms))
                                              (partition 2 1 own-rows))
                                        (mapv :dt-days
                                              (get-in aligned
                                                      [:expected-return-intervals-by-instrument id])))
                                     (near? (compounded-annual-growth-of-rows own-rows)
                                            (historical-mean-return-component aligned id)))))
                             details-by-address)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
