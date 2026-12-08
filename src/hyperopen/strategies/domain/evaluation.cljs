(ns hyperopen.strategies.domain.evaluation
  "Generic evaluation of run records against a document's `:expectation`
  (HO-SPEC-015 section 12). Written once for every strategy.

  A run record here is
  `{:id :cycle-id :provenance :state :result {:gross-return-bps :cost-bps
  :funding-bps :net-return-bps :risk-intervention-bps :realised-cost-bps
  :allocated-usd}}`. Only runs in state `:reconciled` with a numeric
  `:net-return-bps` count; skipped, aborted and unfinished runs are ignored
  everywhere. Returns are in basis points of allocated capital per run and
  cumulate by simple addition. Pure.")

(def default-band-z
  "Half-width of the expectation's confidence band, in standard errors."
  2)

(defn- finite? [x]
  (and (number? x) (js/isFinite x)))

(defn- net-bps [run]
  (get-in run [:result :net-return-bps]))

(defn counted-runs
  "Runs that count toward evaluation: state `:reconciled` with a finite
  `:net-return-bps`, sorted by `:cycle-id`."
  [runs]
  (->> runs
       (filter #(= :reconciled (:state %)))
       (filter #(finite? (net-bps %)))
       (sort-by #(str (:cycle-id %)))
       vec))

(defn- mean [xs]
  (when (seq xs) (/ (reduce + xs) (count xs))))

(defn- sample-sd [xs]
  (when (> (count xs) 1)
    (let [m (mean xs)
          ss (reduce + (map #(let [d (- % m)] (* d d)) xs))]
      (js/Math.sqrt (/ ss (dec (count xs)))))))

(defn- result-values [runs k]
  (into [] (comp (map #(get-in % [:result k])) (filter finite?)) runs))

(defn per-run-rows
  "One row per counted run, sorted by `:cycle-id`: the run's `:id`,
  `:cycle-id` and `:provenance`, every `:result` field, and
  `:cumulative-net-bps` (running sum of net bps)."
  [runs]
  (let [counted (counted-runs runs)]
    (second
     (reduce (fn [[cumulative rows] run]
               (let [next-cumulative (+ cumulative (net-bps run))]
                 [next-cumulative
                  (conj rows (merge (select-keys run [:id :cycle-id :provenance])
                                    (:result run)
                                    {:cumulative-net-bps next-cumulative}))]))
             [0 []]
             counted))))

(defn sleeve-summary
  "Summary of counted runs against `expectation`
  (`{:return-bps-per-run :volatility-bps-per-run :cost-bps-per-run}`):

  `{:runs :mean-net-bps :hit-rate :cumulative-net-bps :worst-run-bps
  :volatility-bps :mean-realised-cost-bps :assumed-cost-bps
  :share-from-risk-interventions :expected-cumulative-bps :z-score
  :inside-band?}`

  `:hit-rate` is the fraction of runs with net above zero. `:volatility-bps`
  is the sample standard deviation of net bps (nil below two runs).
  `:share-from-risk-interventions` is the summed `:risk-intervention-bps`
  over the cumulative net bps (nil when cumulative is zero).
  `:expected-cumulative-bps` is runs times the expected return per run.
  `:z-score` is `(mean - expected) / (volatility / sqrt(runs))` using the
  sample volatility, nil below two runs or with zero volatility;
  `:inside-band?` is `|z| < 2`, nil when z is nil. Means are nil with no
  runs."
  [runs expectation]
  (let [counted (counted-runs runs)
        nets (mapv net-bps counted)
        n (count nets)
        cumulative (reduce + 0 nets)
        expected (or (:return-bps-per-run expectation) 0)
        mean-net (mean nets)
        vol (sample-sd nets)
        interventions (reduce + 0 (result-values counted :risk-intervention-bps))
        z (when (and (finite? vol) (pos? vol))
            (/ (- mean-net expected) (/ vol (js/Math.sqrt n))))]
    {:runs n
     :mean-net-bps mean-net
     :hit-rate (when (pos? n) (/ (count (filter pos? nets)) n))
     :cumulative-net-bps cumulative
     :worst-run-bps (when (pos? n) (apply min nets))
     :volatility-bps vol
     :mean-realised-cost-bps (mean (result-values counted :realised-cost-bps))
     :assumed-cost-bps (:cost-bps-per-run expectation)
     :share-from-risk-interventions (when-not (zero? cumulative) (/ interventions cumulative))
     :expected-cumulative-bps (* n expected)
     :z-score z
     :inside-band? (when (some? z) (< (js/Math.abs z) default-band-z))}))

(defn paper-live-gap
  "Live minus paper, over counted runs of each: `{:mean-net-gap-bps
  :mean-realised-cost-gap-bps :paper-runs :live-runs}`. A gap is nil when
  either side has no value."
  [paper-runs live-runs]
  (let [paper (counted-runs paper-runs)
        live (counted-runs live-runs)
        gap (fn [k]
              (let [p (mean (result-values paper k))
                    l (mean (result-values live k))]
                (when (and (some? p) (some? l)) (- l p))))]
    {:mean-net-gap-bps (gap :net-return-bps)
     :mean-realised-cost-gap-bps (gap :realised-cost-bps)
     :paper-runs (count paper)
     :live-runs (count live)}))

(defn review-rule-status
  "The user's pause rule: triggered when at least `min-runs` runs counted and
  the shortfall `expected-cumulative - cumulative` is strictly above
  `max-shortfall-bps`. Returns `{:triggered? :runs :shortfall-bps
  :min-runs :max-shortfall-bps}`."
  [runs expectation {:keys [min-runs max-shortfall-bps]}]
  (let [{run-count :runs :keys [cumulative-net-bps expected-cumulative-bps]} (sleeve-summary runs expectation)
        shortfall (- expected-cumulative-bps cumulative-net-bps)]
    {:triggered? (boolean (and (finite? min-runs) (finite? max-shortfall-bps)
                               (>= run-count min-runs)
                               (> shortfall max-shortfall-bps)))
     :runs run-count
     :shortfall-bps shortfall
     :min-runs min-runs
     :max-shortfall-bps max-shortfall-bps}))

