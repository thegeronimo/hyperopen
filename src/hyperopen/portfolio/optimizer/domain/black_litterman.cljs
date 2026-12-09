(ns hyperopen.portfolio.optimizer.domain.black-litterman
  (:require [hyperopen.portfolio.optimizer.domain.math :as math]))

(def default-risk-aversion
  1)

(def default-tau
  0.05)

(def ^:private minimum-view-variance
  0.000000001)

(def ^:private minimum-confidence
  0.000001)

(def ^:private maximum-confidence
  0.999999)

(defn implied-equilibrium-returns
  [{:keys [risk-aversion covariance prior-weights]}]
  (math/scalar-vec (or risk-aversion default-risk-aversion)
                   (math/mat-vec covariance prior-weights)))

(defn- clamp
  [value low high]
  (-> value
      (max low)
      (min high)))

(defn- valid-prior-returns?
  [instrument-ids prior-returns]
  (and (= (count instrument-ids) (count prior-returns))
       (every? math/finite-number? prior-returns)))

(defn- prior-return-vector
  [{:keys [instrument-ids risk-aversion covariance prior-weights prior-returns]}]
  (if (valid-prior-returns? instrument-ids prior-returns)
    {:returns (vec prior-returns)
     :source :provided}
    {:returns (implied-equilibrium-returns
               {:risk-aversion (or risk-aversion default-risk-aversion)
                :covariance covariance
                :prior-weights prior-weights})
     :source :implied-equilibrium}))

(defn- view-row
  [instrument-ids view]
  (mapv #(or (get-in view [:weights %]) 0)
        instrument-ids))

(defn- view-rows
  [instrument-ids views]
  (mapv (partial view-row instrument-ids) views))

(defn- zero-view-row?
  [row]
  (every? zero? row))

(defn- normalized-id
  [instrument-id]
  (if (keyword? instrument-id)
    (subs (str instrument-id) 1)
    (str instrument-id)))

(defn- view-instrument-ids
  [view]
  (mapv normalized-id (keys (:weights view))))

(defn- invalid-view-row-warning
  [view]
  {:code :black-litterman-view-has-no-matching-instrument
   :view-id (:id view)
   :instrument-ids (view-instrument-ids view)})

(defn- invalid-view-row-warnings
  [views rows]
  (->> (map vector views rows)
       (keep (fn [[view row]]
               (when (zero-view-row? row)
                 (invalid-view-row-warning view))))
       vec))

(defn- view-returns
  [views]
  (mapv :return views))

(defn- legacy-confidence
  [view]
  (when (math/finite-number? (:confidence-variance view))
    (- 1 (:confidence-variance view))))

(defn- view-confidence
  [view]
  (clamp (or (when (math/finite-number? (:confidence view))
               (:confidence view))
             (legacy-confidence view)
             0.5)
         minimum-confidence
         maximum-confidence))

(defn- view-variance
  [tau-sigma view-row]
  (max minimum-view-variance
       (or (let [variance (math/dot view-row
                                    (math/mat-vec tau-sigma view-row))]
             (when (math/finite-number? variance)
               variance))
           0)))

(defn- view-omega
  [tau-sigma view view-row]
  (let [confidence (view-confidence view)]
    (* (view-variance tau-sigma view-row)
       (/ (- 1 confidence)
          confidence))))

(defn- omega
  [tau-sigma views view-rows]
  (math/diagonal-matrix
   (mapv #(view-omega tau-sigma %1 %2)
         views
         view-rows)))

(defn- straddles-universe?
  "True when a view weighs some instruments in the solve and some outside it.
  Truncating such a view to the instruments present would silently turn a
  relative view into an absolute one."
  [instrument-ids view]
  (let [present (set instrument-ids)
        ids (keep (fn [[id w]] (when (and (number? w) (not (zero? w))) (normalized-id id))) (:weights view))]
    (boolean (and (some present ids) (some (complement present) ids)))))

(defn- dropped-view-warning
  [instrument-ids view]
  {:code :black-litterman-view-names-excluded-instrument
   :view-id (:id view)
   :instrument-ids (vec (remove (set instrument-ids) (view-instrument-ids view)))
   :message "This view compares assets that are not all in the optimization, so it was left out rather than read as a view on part of it."})

(defn- inverse-or-nil
  [matrix]
  (try
    (math/inverse matrix)
    (catch :default _
      nil)))

(defn- posterior-mean
  "Posterior mean Π + τΣPᵀ(PτΣPᵀ + Ω)⁻¹(Q − PΠ), the form of the
  Black-Litterman update that inverts only the k×k view matrix. It equals
  [(τΣ)⁻¹ + PᵀΩ⁻¹P]⁻¹[(τΣ)⁻¹Π + PᵀΩ⁻¹Q] whenever τΣ is invertible, and stays
  defined when it is not: an asset with zero prior variance keeps its prior.
  nil when the view matrix cannot be inverted or the result is not finite."
  [tau-sigma omega-matrix p q pi]
  (let [tau-sigma-pt (math/mat-mul tau-sigma (math/transpose p))
        view-covariance (math/matrix-add (math/mat-mul p tau-sigma-pt) omega-matrix)
        view-gap (math/vec-add q (math/scalar-vec -1 (math/mat-vec p pi)))
        posterior (some->> (inverse-or-nil view-covariance)
                           (math/mat-mul tau-sigma-pt)
                           (#(math/mat-vec % view-gap))
                           (math/vec-add pi))]
    (when (and posterior (every? math/finite-number? posterior))
      posterior)))

(def ^:private unsolvable-posterior-warning
  {:code :black-litterman-posterior-unsolvable
   :message "The views could not be combined with this risk model, so the baseline returns were kept."})

(declare posterior-returns*)

(defn posterior-returns
  "Black-Litterman posterior over `instrument-ids`. A view that names an
  instrument outside them is dropped with a warning."
  [{:keys [instrument-ids views] :as inputs}]
  (let [{dropped true kept false} (group-by (partial straddles-universe? instrument-ids) (vec (or views [])))
        result (posterior-returns* (assoc inputs :views (vec kept)))]
    (if (seq dropped)
      (update result :warnings #(vec (concat % (map (partial dropped-view-warning instrument-ids) dropped))))
      result)))

(defn- posterior-returns*
  [{:keys [instrument-ids
           covariance
           prior-weights
           prior-returns
           risk-aversion
           tau
           views
           prior-source]}]
  (let [tau* (or tau default-tau)
        views* (vec (or views []))
        prior-return (prior-return-vector
                      {:instrument-ids instrument-ids
                       :risk-aversion (or risk-aversion default-risk-aversion)
                       :covariance covariance
                       :prior-weights prior-weights
                       :prior-returns prior-returns})
        pi (:returns prior-return)]
    (if (empty? views*)
      {:model :black-litterman
       :instrument-ids instrument-ids
       :expected-returns pi
       :expected-returns-by-instrument (zipmap instrument-ids pi)
       :diagnostics {:prior-source (or prior-source :market-cap)
                       :prior-return-source (:source prior-return)
                       :view-count 0
                       :tau tau*}}
      (let [p (view-rows instrument-ids views*)
            invalid-warnings (invalid-view-row-warnings views* p)]
        (if (seq invalid-warnings)
          {:status :invalid
           :model :black-litterman
           :instrument-ids instrument-ids
           :expected-returns pi
           :expected-returns-by-instrument (zipmap instrument-ids pi)
           :diagnostics {:prior-source (or prior-source :market-cap)
                         :prior-return-source (:source prior-return)
                         :view-count (count views*)
                         :tau tau*}
           :warnings invalid-warnings}
          (let [tau-sigma (math/scalar-matrix tau* covariance)
                posterior (posterior-mean tau-sigma
                                          (omega tau-sigma views* p)
                                          p
                                          (view-returns views*)
                                          pi)
                diagnostics {:prior-source (or prior-source :market-cap)
                             :prior-return-source (:source prior-return)
                             :view-count (count views*)
                             :tau tau*}]
            (if posterior
              {:model :black-litterman
               :instrument-ids instrument-ids
               :expected-returns posterior
               :expected-returns-by-instrument (zipmap instrument-ids posterior)
               :diagnostics diagnostics}
              {:status :invalid
               :model :black-litterman
               :instrument-ids instrument-ids
               :expected-returns pi
               :expected-returns-by-instrument (zipmap instrument-ids pi)
               :diagnostics diagnostics
               :warnings [unsolvable-posterior-warning]})))))))
