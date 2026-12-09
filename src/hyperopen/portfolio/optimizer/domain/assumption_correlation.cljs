(ns hyperopen.portfolio.optimizer.domain.assumption-correlation
  "Correlations for an asset whose risk is assumed rather than measured.

  A conservative history assumption asks for one correlation against every
  other asset. Against a correlation matrix C, a requested row c can be added
  only when cᵀC⁺c ≤ 1; otherwise no matrix holds both C and c. Loading the
  diagonal until the result is positive semidefinite inflates every asset's
  variance, measured ones included. Scaling c down uniformly keeps the
  variances but, against a nearly singular C, collapses c to almost nothing
  and turns a risky asset into a free diversifier.

  `closest-feasible-row` keeps C and every variance, and moves c only as far
  as C requires: it is the nearest row, in Euclidean distance, with
  c'ᵀC⁺c' ≤ 1 - `slack`. The minimizer is c' = C (C + λI)⁻¹ c for the λ ≥ 0
  that puts the quadratic form on the boundary, found by bisection over one
  eigendecomposition of C. A row that
  is already feasible comes back unchanged."
  (:require [hyperopen.portfolio.optimizer.domain.math :as math]))

(def slack
  "Margin kept below the feasibility boundary, so the extended matrix stays
  positive semidefinite through rounding."
  1e-6)

(def lowered-tolerance
  "A correlation moved by less than this is reported as kept."
  1e-6)

(def ^:private bisection-steps 60)

(def ^:private max-doublings 80)

(def ^:private jacobi-sweeps 50)

(defn- symmetric-eigen
  "Eigenvalues and eigenvectors of a symmetric matrix by cyclic Jacobi
  rotations on typed arrays. Returns {:values [...] :vectors [...]}, where
  vector k is the k-th eigenvector."
  [matrix]
  (let [n (count matrix)
        a (js/Float64Array. (* n n))
        v (js/Float64Array. (* n n))
        at (fn [arr r c] (aget arr (+ (* r n) c)))
        put! (fn [arr r c x] (aset arr (+ (* r n) c) x))]
    (dotimes [r n]
      (put! v r r 1)
      (dotimes [c n]
        (put! a r c (get-in matrix [r c]))))
    (loop [sweep 0]
      (let [off (volatile! 0)]
        (dotimes [p n]
          (loop [q (inc p)]
            (when (< q n)
              (let [apq (at a p q)]
                (when (> (js/Math.abs apq) 1e-15)
                  (vswap! off + (* apq apq))
                  (let [app (at a p p)
                        aqq (at a q q)
                        theta (/ (- aqq app) (* 2 apq))
                        t (/ (if (neg? theta) -1 1)
                             (+ (js/Math.abs theta) (js/Math.sqrt (+ 1 (* theta theta)))))
                        cs (/ 1 (js/Math.sqrt (+ 1 (* t t))))
                        sn (* t cs)]
                    (dotimes [k n]
                      (let [akp (at a k p) akq (at a k q)]
                        (put! a k p (- (* cs akp) (* sn akq)))
                        (put! a k q (+ (* sn akp) (* cs akq)))))
                    (dotimes [k n]
                      (let [apk (at a p k) aqk (at a q k)]
                        (put! a p k (- (* cs apk) (* sn aqk)))
                        (put! a q k (+ (* sn apk) (* cs aqk)))))
                    (dotimes [k n]
                      (let [vkp (at v k p) vkq (at v k q)]
                        (put! v k p (- (* cs vkp) (* sn vkq)))
                        (put! v k q (+ (* sn vkp) (* cs vkq))))))))
              (recur (inc q)))))
        (when (and (> @off 1e-24) (< sweep jacobi-sweeps))
          (recur (inc sweep)))))
    {:values (mapv #(at a % %) (range n))
     :vectors (mapv (fn [k] (mapv #(at v % k) (range n))) (range n))}))

(defn- spectral-form
  "The requested row in the eigenbasis of the correlation matrix: for each
  eigenpair, its eigenvalue d (negatives read as 0) and the row's coordinate
  b. A zero eigenvalue is a direction the matrix cannot reach."
  [correlation requested]
  (let [{:keys [values vectors]} (symmetric-eigen correlation)
        scale (max 1 (apply max (map js/Math.abs values)))]
    (mapv (fn [d u]
            {:d (if (> d (* 1e-12 scale)) d 0)
             :b (math/dot u requested)
             :u u})
          values
          vectors)))

(defn- quadratic-form
  "c'ᵀC⁺c' for c' = C (C + λI)⁻¹ c. At λ = 0 this is the form of the row's
  reachable part."
  [spectrum lambda]
  (reduce (fn [acc {:keys [d b]}]
            (if (pos? d) (+ acc (/ (* d b b) (* (+ d lambda) (+ d lambda)))) acc))
          0
          spectrum))

(defn- unreachable-mass
  [spectrum]
  (reduce (fn [acc {:keys [d b]}] (if (pos? d) acc (+ acc (* b b)))) 0 spectrum))

(defn- shrunk-row
  [spectrum n lambda]
  (reduce (fn [row {:keys [d b u]}]
            (if (pos? d)
              (let [k (/ (* d b) (+ d lambda))]
                (mapv (fn [x ui] (+ x (* k ui))) row u))
              row))
          (vec (repeat n 0))
          spectrum))

(defn- feasible-lambda
  [spectrum]
  (let [target (- 1 slack)]
    (if (<= (quadratic-form spectrum 0) target)
      0
      (loop [lo 0 hi 1 doublings 0]
        (cond
          (> (quadratic-form spectrum hi) target)
          (when (< doublings max-doublings) (recur hi (* 2 hi) (inc doublings)))

          :else
          (loop [lo lo hi hi step 0]
            (if (>= step bisection-steps)
              hi
              (let [mid (/ (+ lo hi) 2)]
                (if (<= (quadratic-form spectrum mid) target)
                  (recur lo mid (inc step))
                  (recur mid hi (inc step)))))))))))

(defn closest-feasible-row
  "The correlations of a new asset against the assets of `correlation`, a
  positive semidefinite correlation matrix, closest to `requested`. Returns
  {:row [...] :lowered? bool}; `:lowered?` is true when any correlation fell
  below its request. Nil when no feasible row was found, which a positive
  semidefinite `correlation` rules out."
  [correlation requested]
  (let [requested (vec requested)
        n (count requested)]
    (if (zero? n)
      {:row requested :lowered? false}
      (let [spectrum (spectral-form correlation requested)
            lambda (feasible-lambda spectrum)]
        (cond
          (nil? lambda) nil

          (and (zero? lambda)
               (<= (unreachable-mass spectrum) (* 1e-18 (max 1 (math/dot requested requested)))))
          {:row requested :lowered? false}

          :else
          (let [row (shrunk-row spectrum n lambda)]
            {:row row
             :lowered? (boolean (some (fn [[c c*]] (< c* (- c lowered-tolerance)))
                                      (map vector requested row)))}))))))

(defn extend-correlation
  "Appends one asset to `correlation` per entry of `additions`, in order. Each
  addition is {:id id :requested (fn [placed-id] correlation)}, asked of every
  asset already placed, earlier additions included. `placed-ids` names the
  rows of `correlation`.

  Returns {:ids [...] :correlation [...] :lowered [{:id :requested :min-correlation}]},
  where `:lowered` lists the additions whose correlations had to come down. A
  row that cannot be placed (non-finite input) is kept as requested, for the
  caller's positive-semidefinite repair to catch."
  [placed-ids correlation additions]
  (reduce (fn [{:keys [ids correlation] :as acc} {:keys [id requested]}]
            (let [wanted (mapv requested ids)
                  {:keys [row lowered?]} (or (closest-feasible-row correlation wanted)
                                             {:row wanted :lowered? false})
                  extended (conj (mapv conj correlation row) (conj row 1))]
              (cond-> (assoc acc :ids (conj ids id) :correlation extended)
                lowered?
                (update :lowered conj {:id id
                                       :requested (apply max wanted)
                                       :min-correlation (apply min row)}))))
          {:ids (vec placed-ids) :correlation (vec correlation) :lowered []}
          additions))
