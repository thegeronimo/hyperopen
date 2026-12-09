(ns hyperopen.strategies.domain.expressions
  "Evaluator for the closed strategy expression language (HO-SPEC-015 13.2).

  An expression is a literal (number, boolean, string, keyword or nil) or a
  vector headed by an operator in `hyperopen.strategies.contracts/expression-operators`.
  Evaluation is pure and never throws.

  Exclusion: division by zero, `:ln` of a non-positive number, a nil or
  non-finite arithmetic operand, a parameter key that is not in the parameter
  map, a field outside the contract's snapshot or market field sets, and an
  unknown operator all yield the sentinel `excluded`. A legal field with no
  value reads as nil, so `[:some? x]` is false for it. `excluded` propagates
  through arithmetic, comparisons and `:not`. `[:some? excluded]` is false.
  `:and` and `:or` treat `excluded` as falsy but propagating: when another
  argument determines the result (a falsy one for `:and`, a truthy one for
  `:or`) that result is returned, otherwise the result is `excluded`. `:and`
  and `:or` return booleans."
  (:require [hyperopen.strategies.contracts :as contracts]))

(def excluded ::excluded)

(defn excluded?
  [value]
  (keyword-identical? value excluded))

(def arities
  "Allowed argument counts per operator as `[min max]`; a nil max is variadic."
  {:+ [1 nil] :- [1 nil] :* [1 nil] :/ [1 nil]
   :ln [1 1] :abs [1 1] :max [1 nil] :min [1 nil] :clamp [3 3]
   :< [2 2] :<= [2 2] :> [2 2] :>= [2 2] := [2 2]
   :and [1 nil] :or [1 nil] :not [1 1] :in [2 2] :some? [1 1]
   :param [1 1] :snapshot [2 2] :market [1 1]})

(defn arity-ok?
  "True when `op` is a known operator and `n` arguments suit it."
  [op n]
  (when-let [[lo hi] (get arities op)]
    (and (>= n lo) (or (nil? hi) (<= n hi)))))

(defn- finite?
  [value]
  (and (number? value) (js/isFinite value)))

(defn- number-result
  [value]
  (if (finite? value) value excluded))

(declare evaluate)

(defn- evaluate-args
  [args context]
  (mapv #(evaluate % context) args))

(defn- numeric-op
  [values f]
  (if (every? finite? values)
    (number-result (f values))
    excluded))

(defn- subtract
  [values]
  (if (= 1 (count values))
    (- (first values))
    (reduce - values)))

(defn- safe-divide
  [values]
  (let [values (if (= 1 (count values)) (cons 1 values) values)]
    (if (some zero? (rest values))
      js/NaN
      (reduce / values))))

(defn- natural-log
  [[x]]
  (if (pos? x) (js/Math.log x) js/NaN))

(defn- clamp
  [[x lo hi]]
  (max lo (min x hi)))

(def ^:private arithmetic
  {:+ #(reduce + 0 %)
   :- subtract
   :* #(reduce * 1 %)
   :/ safe-divide
   :ln natural-log
   :abs #(js/Math.abs (first %))
   :max #(apply max %)
   :min #(apply min %)
   :clamp clamp})

(def ^:private orderings
  {:< < :<= <= :> > :>= >=})

(defn- compare-values
  [op [a b]]
  (cond
    (or (excluded? a) (excluded? b)) excluded
    (= op :=) (= a b)
    (and (finite? a) (finite? b)) ((get orderings op) a b)
    :else excluded))

(defn- evaluate-and
  [args context]
  (loop [args args
         saw-excluded? false]
    (if-let [[arg & more] (seq args)]
      (let [value (evaluate arg context)]
        (cond
          (excluded? value) (recur more true)
          (not value) false
          :else (recur more saw-excluded?)))
      (if saw-excluded? excluded true))))

(defn- evaluate-or
  [args context]
  (loop [args args
         saw-excluded? false]
    (if-let [[arg & more] (seq args)]
      (let [value (evaluate arg context)]
        (cond
          (excluded? value) (recur more true)
          value true
          :else (recur more saw-excluded?)))
      (if saw-excluded? excluded false))))

(defn- evaluate-not
  [[arg] context]
  (let [value (evaluate arg context)]
    (if (excluded? value) excluded (not value))))

(defn- evaluate-in
  [[x coll] context]
  (let [value (evaluate x context)
        coll (evaluate coll context)]
    (cond
      (or (excluded? value) (excluded? coll)) excluded
      (or (sequential? coll) (set? coll)) (boolean (some #(= value %) coll))
      :else excluded)))

(defn- evaluate-some?
  [[x] context]
  (let [value (evaluate x context)]
    (and (some? value) (not (excluded? value)))))

(defn- read-param
  [[k] {:keys [params]}]
  (if (contains? params k) (get params k) excluded))

(defn- read-snapshot
  [[step field] {:keys [row]}]
  (if (contains? contracts/snapshot-fields field)
    (get-in row [:snapshots step field])
    excluded))

(defn- read-market
  [[field] {:keys [row]}]
  (if (contains? contracts/market-fields field)
    (get-in row [:market field])
    excluded))

(defn- evaluate-operator
  [op args context]
  (cond
    (contains? arithmetic op) (numeric-op (evaluate-args args context) (get arithmetic op))
    (or (= op :=) (contains? orderings op)) (compare-values op (evaluate-args args context))
    :else (case op
            :and (evaluate-and args context)
            :or (evaluate-or args context)
            :not (evaluate-not args context)
            :in (evaluate-in args context)
            :some? (evaluate-some? args context)
            :param (read-param args context)
            :snapshot (read-snapshot args context)
            :market (read-market args context)
            excluded)))

(defn evaluate
  "Evaluate `expr` against `{:row row :params params}`. Returns the value or
  `excluded`. See the namespace docstring for exclusion rules."
  [expr context]
  (cond
    (vector? expr) (let [[op & args] expr]
                     (if (and (contains? contracts/expression-operators op)
                              (arity-ok? op (count args)))
                       (evaluate-operator op (vec args) context)
                       excluded))
    (or (number? expr) (boolean? expr) (string? expr) (keyword? expr) (nil? expr)) expr
    :else excluded))

(defn- passes?
  [value]
  (and (not (excluded? value)) (boolean value)))

(defn evaluate-universe
  "Markets whose `(:filter (:universe document))` holds when evaluated with
  row `{:market m}`. A market whose filter is excluded is dropped."
  [document markets params]
  (let [expr (get-in document [:universe :filter])]
    (filterv #(passes? (evaluate expr {:row {:market %} :params params})) markets)))

(defn- failed-predicate
  [predicates row params]
  (some (fn [{:keys [id test]}]
          (when-not (passes? (evaluate test {:row row :params params}))
            id))
        predicates))

(defn evaluate-eligibility
  "Split `rows` into eligible rows and exclusions. A row fails on the first
  predicate that is false or excluded and its `:reason` is that predicate's
  `:id`. Returns `{:eligible :excluded :minimum-count :enough?}`."
  [document rows params]
  (let [{:keys [predicates minimum-count]} (:eligibility document)
        checked (map (fn [row] [row (failed-predicate predicates row params)]) rows)
        eligible (into [] (comp (remove second) (map first)) checked)
        excluded-rows (into []
                            (comp (filter second)
                                  (map (fn [[row reason]] {:coin (:coin row) :reason reason})))
                            checked)
        minimum (evaluate minimum-count {:row nil :params params})]
    {:eligible eligible
     :excluded excluded-rows
     :minimum-count minimum
     :enough? (and (finite? minimum) (>= (count eligible) minimum))}))

(defn- mean
  [xs]
  (if (seq xs) (/ (reduce + xs) (count xs)) 0))

(defn- demean
  [xs]
  (let [m (mean xs)]
    (mapv #(- % m) xs)))

(defn- population-sd
  [xs]
  (let [m (mean xs)]
    (if (seq xs)
      (js/Math.sqrt (/ (reduce + (map #(let [d (- % m)] (* d d)) xs)) (count xs)))
      0)))

(defn centred-ranks
  "Ranks 1..N (ties share their average rank) minus (N+1)/2, in input order."
  [xs]
  (let [n (count xs)
        positions (reduce (fn [acc [i v]] (update acc v (fnil conj []) (inc i)))
                          {}
                          (map-indexed vector (sort xs)))
        rank-of (fn [x] (mean (get positions x)))]
    (mapv #(- (rank-of %) (/ (inc n) 2)) xs)))

(defn- percentile
  [sorted p]
  (let [n (count sorted)
        position (* p (dec n))
        lo (js/Math.floor position)
        hi (js/Math.ceil position)
        fraction (- position lo)]
    (+ (nth sorted lo) (* fraction (- (nth sorted hi) (nth sorted lo))))))

(defn- winsorize
  [xs]
  (if (seq xs)
    (let [sorted (vec (sort xs))
          lo (percentile sorted 0.05)
          hi (percentile sorted 0.95)]
      (demean (mapv #(max lo (min % hi)) xs)))
    []))

(defn- zscore
  [xs]
  (let [sd (population-sd xs)
        m (mean xs)]
    (if (zero? sd)
      (mapv (constantly 0) xs)
      (mapv #(/ (- % m) sd) xs))))

(defn transform-scores
  "Apply a cross-sectional transform to a vector of finite scores."
  [transform xs]
  (case transform
    :demean (demean xs)
    :rank (centred-ranks xs)
    :zscore (zscore xs)
    :winsorize (winsorize xs)
    (vec xs)))

(defn- neutralise
  [neutral? xs]
  (if (and neutral? (> (js/Math.abs (reduce + 0 xs)) 1e-9))
    (demean xs)
    xs))

(defn- signum
  [x]
  (cond (pos? x) 1 (neg? x) -1 :else 0))

(defn- signed-weights
  "Signed weight per market. Its sign is the direction before `:sign` is
  applied and its magnitude sets the share. Under `:rank` weighting both come
  from the centred rank of the transformed value, so the book stays
  dollar-neutral even where a rank and its transformed value disagree in sign."
  [weighting ts]
  (case weighting
    :rank (centred-ranks ts)
    :equal (mapv signum ts)
    (vec ts)))

(defn- score-row
  [score-expr params index row]
  (let [score (evaluate score-expr {:row row :params params})]
    {:index index :row row :score (when (finite? score) score)}))

(def max-cap-passes
  "Most clip, rebalance and renormalise passes the per-market cap may take."
  50)

(def ^:private cap-tolerance
  "How far past the cap a share may sit and still count as within it: one
  basis point of gross, $10 on a $100,000 book. Clipping and rebalancing
  approaches the cap geometrically and slowly near the minimum market count,
  so an exact bound is often not reached in 50 passes."
  1e-4)

(defn cap-shares
  "Signed shares of gross (absolute values summing to 1) with no share above
  `cap` in absolute value. Each pass clips every share to `[-cap, cap]`,
  subtracts the average share when `neutral?` so longs and shorts balance
  again, and divides by the sum of absolute values so they add up to 1
  again; passes repeat until no share exceeds the cap or `max-cap-passes`
  have run. Returns `{:shares :passes :met?}`; `:met?` is false when the cap
  could not be reached, as with fewer than `1 / cap` markets."
  [shares cap neutral?]
  (loop [xs (vec shares)
         passes 0]
    (let [within? (every? #(<= (js/Math.abs %) (+ cap cap-tolerance)) xs)]
      (if (or within? (>= passes max-cap-passes))
        {:shares xs :passes passes :met? within?}
        (let [clipped (mapv #(max (- cap) (min cap %)) xs)
              centred (if neutral? (demean clipped) clipped)
              total (reduce + 0 (map #(js/Math.abs %) centred))]
          (recur (if (pos? total) (mapv #(/ % total) centred) centred)
                 (inc passes)))))))

(defn evaluate-target-set
  "Dollar targets for eligible `rows` with the cap's outcome:
  `{:targets [...] :cap {:share :passes :met? :binding? :largest-share}}`, `:cap` nil when
  the document declares no `:cap-share` or it does not evaluate to a number
  in (0, 1]. Rows whose score is not a finite number come back as
  `{:coin c :excluded :score-undefined}`; every other row as `{:coin :score
  :transformed :share-uncapped :share :target-usd}`, in input order, where
  `:share-uncapped` is the row's share of gross before the cap and `:share`
  after it. Shares sum to 1 unless every weight is zero, in which case every
  target is 0."
  [document rows gross-usd params]
  (let [{:keys [score transform weighting sign neutral? cap-share]} (:targets document)
        scored (vec (map-indexed #(score-row score params %1 %2) rows))
        valid (filterv :score scored)
        ts (neutralise neutral? (transform-scores transform (mapv :score valid)))
        ws (signed-weights weighting ts)
        total (reduce + 0 (map #(js/Math.abs %) ws))
        direction (if (= sign :fade) -1 1)
        gross (double (or gross-usd 0))
        uncapped (mapv (fn [w] (if (pos? total) (* direction (/ w total)) 0)) ws)
        cap (when (some? cap-share) (evaluate cap-share {:row nil :params params}))
        cap (when (and (finite? cap) (pos? cap) (<= cap 1)) cap)
        capped (when (and cap (pos? total)) (cap-shares uncapped cap neutral?))
        shares (or (:shares capped) uncapped)
        targets (mapv (fn [{:keys [row score]} t before after]
                        {:coin (:coin row)
                         :score score
                         :transformed t
                         :share-uncapped (js/Math.abs before)
                         :share (js/Math.abs after)
                         :target-usd (* after gross)})
                      valid ts uncapped shares)
        by-index (zipmap (map :index valid) targets)]
    {:targets (mapv (fn [{:keys [index row score]}]
                      (if score
                        (get by-index index)
                        {:coin (:coin row) :excluded :score-undefined}))
                    scored)
     :cap (when cap
            {:share cap
             :passes (or (:passes capped) 0)
             :met? (if capped (:met? capped) true)
             :largest-share (reduce max 0 (map :share targets))
             :binding? (pos? (or (:passes capped) 0))})}))

(defn evaluate-targets
  "The `:targets` of `evaluate-target-set`."
  [document rows gross-usd params]
  (:targets (evaluate-target-set document rows gross-usd params)))
