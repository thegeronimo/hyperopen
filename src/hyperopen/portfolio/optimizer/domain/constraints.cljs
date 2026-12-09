(ns hyperopen.portfolio.optimizer.domain.constraints
  (:require [hyperopen.portfolio.optimizer.coercion :as coercion]
            [hyperopen.portfolio.optimizer.domain.exposure-policy :as exposure-policy]
            [hyperopen.portfolio.optimizer.domain.exposure-reachability :as reachability]
            [hyperopen.portfolio.optimizer.domain.history-series :as history-series]))

(def default-max-asset-weight
  1)

(def unknown-sparse-history-max-weight
  0.2)

(def ^:private finite-number? coercion/finite-number?)

(defn- finite-nonnegative?
  [value]
  (and (finite-number? value)
       (not (neg? value))))

(defn- sparse-safety-max-weight
  [interval-count]
  (cond
    (not (number? interval-count)) nil
    (< interval-count 2) 0
    (< interval-count 8) 0.05
    (< interval-count 30) 0.1
    (< interval-count 60) 0.2
    :else nil))

(defn- instrument-id
  [instrument]
  (:instrument-id instrument))

(defn- normalized-market-type
  [instrument]
  (coercion/normalize-keyword-like
   (or (:instrument-type instrument)
       (:market-type instrument)
       (:optimizer-history/instrument-kind instrument))))

(defn- spot-instrument?
  [instrument]
  (let [id (instrument-id instrument)]
    (or (= :spot (normalized-market-type instrument))
        (and (string? id)
             (or (.startsWith id "spot:")
                 (.startsWith id "hl:spot:"))))))

(defn- vault-like-instrument?
  [instrument]
  (let [id (instrument-id instrument)
        market-type (normalized-market-type instrument)]
    (or (= :vault market-type)
        (some? (:vault-address instrument))
        (and (string? id)
             (.startsWith id "vault:")))))

(defn- id-set
  [values]
  (cond
    (nil? values) nil
    (set? values) values
    (sequential? values) (set values)
    :else #{values}))

(defn normalize-universe
  [universe constraints]
  (let [allowlist (id-set (:allowlist constraints))
        blocklist (or (id-set (:blocklist constraints)) #{})
        include-spot? (true? (:include-spot? constraints))]
    (->> universe
         (filter (fn [instrument]
                   (let [id (instrument-id instrument)]
                     (and (or (nil? allowlist)
                              (contains? allowlist id))
                          (not (contains? blocklist id))
                          (or include-spot?
                              (not (spot-instrument? instrument)))))))
         vec)))

(defn- cap-value
  [value]
  (when (finite-nonnegative? value)
    value))

(defn- cap-from
  [m specific-key fallback-keys]
  (some cap-value
        (map #(get m %) (cons specific-key fallback-keys))))

(defn- global-cap
  [constraints specific-key]
  (or (cap-from constraints specific-key [:max-weight :max-asset-weight])
      default-max-asset-weight))

(defn- scoped-cap
  [m specific-key]
  (cap-from m specific-key [:max-weight :max-asset-weight]))

(defn- min-caps
  [& caps]
  (apply min (filter finite-nonnegative? caps)))

(defn- max-long-weight-for
  [constraints instrument-id]
  (min-caps (global-cap constraints :max-long-weight)
            (scoped-cap (get-in constraints [:per-asset-overrides instrument-id])
                        :max-long-weight)
            (scoped-cap (get-in constraints [:per-perp-leverage-caps instrument-id])
                        :max-long-weight)))

(defn- max-short-weight-for
  [constraints instrument-id]
  (min-caps (global-cap constraints :max-short-weight)
            (scoped-cap (get-in constraints [:per-asset-overrides instrument-id])
                        :max-short-weight)
            (scoped-cap (get-in constraints [:per-perp-leverage-caps instrument-id])
                        :max-short-weight)))

(defn- instrument-shortable?
  [constraints instrument]
  (let [id (instrument-id instrument)
        override (get-in constraints [:per-asset-overrides id])]
    (cond
      (contains? (or override {}) :shortable?)
      (true? (:shortable? override))

      (contains? instrument :shortable?)
      (true? (:shortable? instrument))

      (vault-like-instrument? instrument)
      false

      (= :perp (normalized-market-type instrument))
      true

      :else
      false)))

(defn- position-side
  [instrument]
  (when (contains? instrument :position-side)
    (case (coercion/normalize-keyword-like (:position-side instrument))
      :short :short
      :long)))

(defn- native-cadence-for
  [history instrument-id]
  (or (get-in history [:cadence-by-instrument instrument-id])
      (when-let [rows (seq (get-in history [:raw-price-series-by-instrument instrument-id]))]
        (history-series/cadence-summary rows))))

(defn- aligned-cadence-for
  [history instrument-id]
  (when-let [rows (seq (get-in history [:price-series-by-instrument instrument-id]))]
    (history-series/cadence-summary rows)))

(defn- cadence-for
  [history instrument]
  (let [instrument-id (instrument-id instrument)]
    (or (native-cadence-for history instrument-id)
        (when (vault-like-instrument? instrument)
          {:kind :sparse
           :sparse? true
           :reason :missing-native-history-metadata})
        (aligned-cadence-for history instrument-id))))

(defn merge-max-weight-override
  [override max-weight]
  (let [override* (or override {})
        merge-cap (fn [existing]
                    (if (finite-nonnegative? existing)
                      (min existing max-weight)
                      max-weight))]
    (cond-> (assoc override*
                   :max-weight (merge-cap (:max-weight override*)))
      (contains? override* :max-long-weight)
      (update :max-long-weight merge-cap)

      (contains? override* :max-short-weight)
      (update :max-short-weight merge-cap))))

(defn- sparse-cap-warning
  [{:keys [instrument-id interval-count max-weight reason off-calendar?]}]
  {:code :sparse-history-weight-cap-applied
   :instrument-id instrument-id
   :interval-count interval-count
   :max-weight max-weight
   :message (cond
              (= :missing-native-history-metadata reason)
              (str "sparse history weight cap applied at "
                   (js/Math.round (* 100 max-weight))
                   "% because native cadence metadata is unavailable.")

              off-calendar?
              (str "sparse history weight cap applied at "
                   (js/Math.round (* 100 max-weight))
                   "% because its samples are too far apart to join the shared "
                   "daily window.")

              :else
              (str "sparse history weight cap applied at "
                   (js/Math.round (* 100 max-weight))
                   "% based on "
                   interval-count
                   " native intervals."))})

(defn- sparse-max-weight
  "Cap for one sparse member. `sparse-safety-max-weight`'s ladder terminates in
  nil at >= 60 intervals, which is correct for an on-calendar member (it shares
  the dense window, so its covariance is measured against everyone) but wrong for
  an OFF-CALENDAR one: that member's covariance comes from pairwise interval
  aggregation, and `risk-mixed-frequency/pair-estimate` returns exactly 0 for any
  pair with fewer than 2 shared intervals. Uncapped plus apparently-uncorrelated
  is what a max-Sharpe objective concentrates into, so an off-calendar member
  always carries at least the unknown-cadence cap."
  [{:keys [reason interval-count off-calendar?]}]
  (if (= :missing-native-history-metadata reason)
    unknown-sparse-history-max-weight
    (let [ladder (sparse-safety-max-weight interval-count)]
      (if (and off-calendar? (not (number? ladder)))
        unknown-sparse-history-max-weight
        ladder))))

(defn- runtime-sparse-caps
  [history universe]
  (->> universe
       (keep (fn [instrument]
               (let [instrument-id (instrument-id instrument)
                     cadence (cadence-for history instrument)
                     max-weight (when (:sparse? cadence)
                                  (sparse-max-weight cadence))]
                 (when (number? max-weight)
                   {:instrument-id instrument-id
                    :interval-count (:interval-count cadence)
                    :max-weight max-weight
                    :reason (:reason cadence)
                    :off-calendar? (boolean (:off-calendar? cadence))}))))
       vec))

(defn- locked?
  [constraints instrument-id]
  (contains? (or (id-set (:held-position-locks constraints)) #{})
             instrument-id))

(defn- current-weight
  [current-weights instrument-id]
  (or (get current-weights instrument-id) 0))

(defn- bounds-for
  [constraints current-weights instrument]
  (let [id (instrument-id instrument)
        max-long-weight (max-long-weight-for constraints id)
        max-short-weight (max-short-weight-for constraints id)
        shortable? (instrument-shortable? constraints instrument)
        side (position-side instrument)]
    (if (locked? constraints id)
      (let [weight (current-weight current-weights id)]
        {:lower weight
         :upper weight
         :locked {:instrument-id id
                  :weight weight}
         :locked-validation {:instrument-id id
                             :weight weight
                             :shortable? shortable?}})
      (if (:long-only? constraints)
        (cond-> {:lower 0
                 :upper max-long-weight}
          (= :short side) (assoc :long-only-short id))
        (case side
          :long
          {:lower 0
           :upper max-long-weight}

          :short
          (if shortable?
            {:lower (- max-short-weight)
             :upper 0}
            {:lower 0
             :upper max-long-weight})

          {:lower (if shortable? (- max-short-weight) 0)
           :upper max-long-weight})))))

(defn- target-net
  [constraints]
  (if (:long-only? constraints)
    1
    nil))

(defn- finite-net-limits
  [constraints]
  (let [target-net* (target-net constraints)
        net-exposure (:net-exposure constraints)
        net-min (:min net-exposure)
        net-max (:max net-exposure)]
    (if (finite-number? target-net*)
      {:min target-net*
       :max target-net*
       :target target-net*}
      (cond-> {}
        (finite-number? net-min)
        (assoc :min net-min)

        (finite-number? net-max)
        (assoc :max net-max)))))

(defn- minimum-required-gross
  [{net-min :min net-max :max target :target}]
  (cond
    (finite-number? target)
    (js/Math.abs target)

    (and (finite-number? net-min)
         (finite-number? net-max)
         (<= net-min 0 net-max))
    0

    (and (finite-number? net-min)
         (finite-number? net-max))
    (min (js/Math.abs net-min)
         (js/Math.abs net-max))

    (and (finite-number? net-min)
         (pos? net-min))
    net-min

    (and (finite-number? net-max)
         (neg? net-max))
    (js/Math.abs net-max)

    :else
    nil))

(defn- locked-gross
  [locked-weights]
  (reduce + 0 (map #(js/Math.abs (:weight %)) locked-weights)))

(defn- invalid-cap-violation
  [scope instrument-id field value]
  (cond-> {:code :invalid-weight-cap
           :scope scope
           :field field
           :value value}
    instrument-id
    (assoc :instrument-id instrument-id)))

(defn- invalid-cap-violations-for-map
  [scope instrument-id m]
  (->> [:max-long-weight :max-short-weight :max-weight :max-asset-weight]
       (keep (fn [field]
               (let [value (get m field)]
                 (when (and (contains? (or m {}) field)
                            (not (finite-nonnegative? value)))
                   (invalid-cap-violation scope instrument-id field value)))))
       vec))

(defn- invalid-cap-violations
  [constraints]
  (vec (concat
        (invalid-cap-violations-for-map :constraints nil constraints)
        (mapcat (fn [[instrument-id override]]
                  (invalid-cap-violations-for-map :per-asset-overrides
                                                  instrument-id
                                                  override))
                (:per-asset-overrides constraints))
        (mapcat (fn [[instrument-id cap]]
                  (invalid-cap-violations-for-map :per-perp-leverage-caps
                                                  instrument-id
                                                  cap))
                (:per-perp-leverage-caps constraints)))))

(defn- locked-short-violations
  [locked-weights long-only?]
  (->> locked-weights
       (keep (fn [{:keys [instrument-id weight shortable?]}]
               (when (and (finite-number? weight) (neg? weight))
                 (cond
                   (not shortable?) {:code :locked-short-non-shortable
                                     :instrument-id instrument-id
                                     :weight weight}
                   long-only? {:code :locked-short-long-only
                               :instrument-id instrument-id
                               :weight weight
                               :message (str instrument-id " is locked at its current short position, "
                                             "but Long only is on. Unlock it or turn off Long only.")}))))
       vec))

(defn- long-only-short-violations
  [bounds]
  (when-let [ids (seq (keep :long-only-short bounds))]
    [{:code :long-only-short-requested
      :instrument-ids (vec ids)
      :message (str (count ids)
                    (if (= 1 (count ids)) " asset is" " assets are")
                    " set Short, but Long only is on. Set "
                    (if (= 1 (count ids)) "it" "them")
                    " Long or turn off Long only.")}]))

(def ^:private gross-comparison-slack
  "Float slack for comparing a gross floor against the gross max and the box
  capacity. A capacity summed from caps lands an ulp below the cent-rounded
  floor remediation writes (ten 0.1 caps sum to 0.9999999999999999), and the
  reachability check that suggested that floor already allows 1e-9."
  1e-9)

(defn- violations
  "{:hard [...] :conditional [...]}.

  :hard are the SINGLE-constraint codes. Every one of them is unconditionally
  true of the request and sets :status :infeasible. The codes derived from the
  stored net range alone (domain.objectives/net-range-violation-codes) bind only
  objectives that encode net rows, or any objective under a finite net target;
  domain.objectives drops them for the rest.

  :conditional carries the joint net/gross reachability code. It is derived from
  the NET rows, and two objectives deliberately never encode net rows at all
  (equal_risk_plan/subproblem-template and inverse_volatility_plan build their
  region from the signed-gross target and the box only). Setting :status from it
  therefore blocked Equal Risk and Risk-weighted sizing on the DEFAULT draft net
  pin plus any gross band - a false positive on a request those objectives solve
  fine. domain.objectives promotes it to :infeasible only for the objective
  kinds that actually emit net rows; nothing else may read it as a status."
  [{:keys [ids lower-bounds upper-bounds bounds constraints floor-spec band-spec
           signs]}]
  (let [target-net* (target-net constraints)
        net-limits (finite-net-limits constraints)
        capacity (reachability/gross-capacity lower-bounds upper-bounds)
        band-pct (or (:pct band-spec) 0.0)
        band-slack (* band-pct capacity)
        net-min (when (finite-number? (:min net-limits))
                  (- (:min net-limits) band-slack))
        net-max (when (finite-number? (:max net-limits))
                  (+ (:max net-limits) band-slack))
        sum-lower (reduce + 0 lower-bounds)
        sum-upper (reduce + 0 upper-bounds)
        gross-max (:gross-leverage constraints)
        min-required-gross (when-let [g (minimum-required-gross net-limits)]
                             (/ g (+ 1.0 band-pct)))
        locked-weights (vec (keep :locked-validation bounds))
        locked-gross* (locked-gross locked-weights)
        base (vec (concat
                  (invalid-cap-violations constraints)
                  (when (and (number? target-net*)
                             (> sum-lower target-net*))
                    [{:code :sum-lower-above-target
                      :sum-lower sum-lower
                      :target-net target-net*}])
                  (when (and (number? target-net*)
                             (< sum-upper target-net*))
                    [{:code :sum-upper-below-target
                      :sum-upper sum-upper
                      :target-net target-net*}])
                  (when (and (not (number? target-net*))
                             (finite-number? net-max)
                             (> sum-lower net-max))
                    [{:code :sum-lower-above-net-max
                      :sum-lower sum-lower
                      :net-max net-max}])
                  (when (and (not (number? target-net*))
                             (finite-number? net-min)
                             (< sum-upper net-min))
                    [{:code :sum-upper-below-net-min
                      :sum-upper sum-upper
                      :net-min net-min}])
                  (when (and (contains? constraints :gross-leverage)
                             (not (finite-number? gross-max)))
                    [{:code :invalid-gross-max
                      :gross-max gross-max}])
                  (when (and (finite-number? gross-max)
                             (neg? gross-max))
                    [{:code :gross-max-negative
                      :gross-max gross-max}])
                  (when (and (finite-number? gross-max)
                             (finite-number? min-required-gross)
                             (< gross-max min-required-gross))
                    [{:code :gross-below-required-net
                      :gross-max gross-max
                      :minimum-required-gross min-required-gross
                      :net-min net-min
                      :net-max net-max}])
                  (when (and (finite-number? gross-max)
                             (> locked-gross* gross-max))
                    [{:code :locked-gross-above-gross-max
                      :locked-gross locked-gross*
                      :gross-max gross-max}])
                  (when (and floor-spec
                             (finite-number? gross-max)
                             (> (:min floor-spec) (+ gross-max gross-comparison-slack)))
                    [{:code :gross-floor-above-gross-max
                      :gross-floor (:min floor-spec)
                      :gross-max gross-max}])
                  (when (and floor-spec
                             (> (:min floor-spec) (+ capacity gross-comparison-slack)))
                    [{:code :gross-floor-exceeds-capacity
                      :gross-floor (:min floor-spec)
                      :gross-capacity capacity}])
                  (locked-short-violations locked-weights (:long-only? constraints))
                  (long-only-short-violations bounds)))]
    {:hard base
     :conditional (if (seq base)
                    []
                    (reachability/violations
                     {:instrument-ids ids
                      :lower-bounds lower-bounds
                      :upper-bounds upper-bounds
                      :net-limits net-limits
                      :net-band-pct band-pct
                      :gross-floor (:min floor-spec)
                      :gross-max gross-max
                      :gross-capacity capacity
                      :long-only? (boolean (:long-only? constraints))
                      :net-band-encodable? (reachability/net-band-encodable?
                                            constraints
                                            signs)}))}))

(defn- apply-runtime-caps
  [constraints sparse-caps]
  (if (seq sparse-caps)
    (update constraints
            :per-asset-overrides
            (fn [overrides]
              (reduce (fn [acc {:keys [instrument-id max-weight]}]
                        (update acc
                                instrument-id
                                merge-max-weight-override
                                max-weight))
                      (or overrides {})
                      sparse-caps)))
    constraints))

(defn- side-metadata
  "Requested side + shortability per instrument, in universe order. Equal Risk
  presolve rejects a Short request on an asset that cannot be shorted; under
  Long only every Short request is already a hard violation."
  [constraints universe]
  (mapv (fn [instrument]
          {:instrument-id (instrument-id instrument)
           :requested-side (position-side instrument)
           :shortable? (instrument-shortable? constraints instrument)})
        universe))

(defn- encoded-result
  [constraints universe current-weights]
  (let [ids (mapv instrument-id universe)
        bounds (mapv (partial bounds-for constraints current-weights)
                     universe)
        lower-bounds (mapv :lower bounds)
        upper-bounds (mapv :upper bounds)
        signs (reachability/gross-floor-signs lower-bounds upper-bounds)
        floor-spec (reachability/gross-floor-spec constraints signs)
        band-spec (reachability/net-band-spec constraints signs)
        {hard-violations :hard
         conditional-violations :conditional} (violations
                                               {:ids ids
                                                :lower-bounds lower-bounds
                                                :upper-bounds upper-bounds
                                                :bounds bounds
                                                :constraints constraints
                                                :floor-spec floor-spec
                                                :band-spec band-spec
                                                :signs signs})]
    {:status (if (seq hard-violations) :infeasible :ok)
     :long-only? (:long-only? constraints)
     :net-target (target-net constraints)
     :instrument-ids ids
     :current-weights (mapv #(current-weight current-weights %) ids)
     :lower-bounds lower-bounds
     :upper-bounds upper-bounds
     :locked-weights (vec (keep :locked bounds))
     :gross-exposure {:max (:gross-leverage constraints)}
     :gross-floor floor-spec
     :gross-capacity (reachability/gross-capacity lower-bounds upper-bounds)
     :net-exposure (:net-exposure constraints)
     :net-band-spec band-spec
     :net-band-warnings (reachability/net-band-warnings constraints signs)
     :exposure-targets (exposure-policy/engine-constraints->policy constraints)
     :side-metadata (side-metadata constraints universe)
     :max-turnover (:max-turnover constraints)
     :rebalance-tolerance (:rebalance-tolerance constraints)
     :violations hard-violations
     :conditional-violations conditional-violations}))

(defn encode-constraints
  [{:keys [universe current-weights constraints history]}]
  (let [base-constraints (merge {:long-only? false
                                 :include-spot? false}
                                (or constraints {}))
        universe* (normalize-universe (or universe []) base-constraints)
        current-weights* (or current-weights {})
        sparse-caps (runtime-sparse-caps history universe*)
        base-encoded (encoded-result base-constraints
                                     universe*
                                     current-weights*)
        capped-constraints (apply-runtime-caps base-constraints sparse-caps)
        capped-encoded (encoded-result capped-constraints
                                       universe*
                                       current-weights*)]
    (cond
      (empty? sparse-caps)
      (assoc base-encoded :warnings (vec (:net-band-warnings base-encoded)))

      :else
      (assoc capped-encoded
             :warnings (into (mapv sparse-cap-warning sparse-caps)
                             (:net-band-warnings capped-encoded))))))
