(ns hyperopen.portfolio.optimizer.domain.exposure-reachability-wiring-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.draft :as draft-actions]
            [hyperopen.portfolio.optimizer.application.engine.target-selection :as target-selection]
            [hyperopen.portfolio.optimizer.application.view-model.exposure :as exposure-vm]
            [hyperopen.portfolio.optimizer.domain.constraints :as constraints]
            [hyperopen.portfolio.optimizer.domain.exposure-policy :as policy]
            [hyperopen.portfolio.optimizer.domain.objectives :as objectives]
            [hyperopen.portfolio.optimizer.infrastructure.osqp :as osqp]
            [hyperopen.views.portfolio.optimize.infeasible-remediation :as remediation]))

(def ^:private osqp-nan-sentinel
  2143289344.0)

(def ^:private absent-bound
  1.0e20)

(defn- f64
  [values]
  (js/Float64Array.from (clj->js values)))

(defn- cents
  [lo hi]
  (gen/fmap #(/ % 100) (gen/choose lo hi)))

(def ^:private dense-rows-gen
  (gen/let [n (gen/choose 1 12)
            m (gen/choose 1 6)
            matrix (gen/vector (gen/vector (gen/choose -3 3) n) m)
            lowers (gen/vector (gen/one-of [(gen/return (- absent-bound)) (cents -500 500)]) m)
            widths (gen/vector (gen/one-of [(gen/return nil) (cents 0 500)]) m)
            x (gen/vector (cents -300 300) n)]
    {:n n
     :matrix matrix
     :l (vec lowers)
     :u (mapv (fn [lower width]
                (cond
                  (nil? width) absent-bound
                  (= lower (- absent-bound)) width
                  :else (+ lower width)))
              lowers
              widths)
     :x x}))

(defn- row-amount
  [row x lower upper]
  (let [value (reduce + (map * row x))]
    (max (if (> lower (- absent-bound)) (- lower value) 0)
         (if (< upper absent-bound) (- value upper) 0)
         0)))

(deftest worst-row-violation-matches-a-dense-residual-check-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [matrix l u x]} dense-rows-gen
                               skip-flags (gen/vector gen/boolean 6)]
                  (let [unchecked (set (keep-indexed (fn [idx skip?] (when skip? idx))
                                                     (take (count matrix) skip-flags)))
                        amounts (mapv (fn [idx row lower upper]
                                        (if (contains? unchecked idx)
                                          0
                                          (row-amount row x lower upper)))
                                      (range) matrix l u)
                        worst (apply max amounts)
                        reported (osqp/worst-row-violation (osqp/dense->csc matrix {})
                                                           (f64 x) (f64 l) (f64 u)
                                                           (vec (repeat (count matrix) :row))
                                                           unchecked)]
                    (if (> worst 1.0e-5)
                      (and (some? reported)
                           (< (js/Math.abs (- worst (:amount reported))) 1e-9)
                           (< (js/Math.abs (- worst (nth amounts (:index reported)))) 1e-9))
                      (nil? reported)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest osqp-nan-sentinel-is-never-decoded-into-a-solved-book-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [n matrix l u]} dense-rows-gen
                               length-delta (gen/choose 0 40)]
                  (let [length (+ n length-delta)
                        matrix* (mapv #(into % (repeat length-delta 0)) matrix)
                        problem {:quadratic (mapv (fn [i] (mapv #(if (= i %) 1 0) (range length)))
                                                  (range length))
                                 :linear (vec (repeat length 0))}
                        classified (#'osqp/normalize-solution
                                    problem
                                    (f64 (repeat length osqp-nan-sentinel))
                                    identity
                                    {:A (osqp/dense->csc matrix* {})
                                     :l (f64 l)
                                     :u (f64 u)
                                     :row-codes (vec (repeat (count matrix*) :row))
                                     :unchecked-rows #{}})]
                    (and (= :infeasible (:status classified))
                         (= :solver-primal-infeasible (:reason classified))
                         (not (contains? classified :weights))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest finite-primal-points-outside-a-checked-row-are-never-decoded-as-solved-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [n matrix l u x]} dense-rows-gen
                               skip-flags (gen/vector gen/boolean 6)]
                  (let [unchecked (set (keep-indexed (fn [idx skip?] (when skip? idx))
                                                     (take (count matrix) skip-flags)))
                        worst (apply max (map (fn [idx row lower upper]
                                                (if (contains? unchecked idx)
                                                  0
                                                  (row-amount row x lower upper)))
                                              (range) matrix l u))
                        classified (#'osqp/normalize-solution
                                    {:quadratic (mapv (fn [i] (mapv #(if (= i %) 1 0) (range n)))
                                                      (range n))
                                     :linear (vec (repeat n 0))}
                                    (f64 x)
                                    identity
                                    {:A (osqp/dense->csc matrix {})
                                     :l (f64 l)
                                     :u (f64 u)
                                     :row-codes (vec (repeat (count matrix) :row))
                                     :unchecked-rows unchecked})]
                    (cond
                      (> worst 1.0e-4)
                      (and (= :infeasible (:status classified))
                           (= :solver-solution-outside-constraints (:reason classified))
                           (not (contains? classified :weights)))

                      (< worst 1.0e-6)
                      (and (= :solved (:status classified))
                           (= x (:weights classified)))

                      :else true))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private sided-universe-gen
  (gen/let [n (gen/choose 2 5)
            sides (gen/vector (gen/elements [:long :short]) n)]
    (mapv (fn [idx side]
            {:instrument-id (str "perp:A" idx) :market-type :perp :position-side side})
          (range n)
          sides)))

(def ^:private request-constraints-gen
  (gen/let [gross-leverage (cents 50 400)
            max-asset-weight (cents 20 100)
            floor-mode (gen/elements [:none :absolute :share-of-leverage])
            floor-absolute (cents 0 400)
            floor-share (gen/choose 50 100)
            net-kind (gen/elements [:none :pin :pin :range :min-only :max-only])
            net-a (cents -200 200)
            net-width (cents 0 200)
            band (gen/one-of [(gen/return nil) (cents 0 60)])
            turnover (gen/one-of [(gen/return nil) (cents 0 150)])]
    (cond-> {:long-only? false
             :gross-leverage gross-leverage
             :max-asset-weight max-asset-weight}
      (= :absolute floor-mode) (assoc :gross-floor floor-absolute)
      (= :share-of-leverage floor-mode) (assoc :gross-floor (* gross-leverage (/ floor-share 100)))
      (= :pin net-kind) (assoc :net-exposure {:min net-a :max net-a})
      (= :range net-kind) (assoc :net-exposure {:min net-a :max (+ net-a net-width)})
      (= :min-only net-kind) (assoc :net-exposure {:min net-a})
      (= :max-only net-kind) (assoc :net-exposure {:max net-a})
      (some? band) (assoc :net-band-pct band)
      (some? turnover) (assoc :max-turnover turnover))))

(def ^:private planning-scenario-gen
  (gen/let [universe sided-universe-gen
            request-constraints request-constraints-gen
            current (gen/vector (cents -50 50) 5)]
    (let [ids (mapv :instrument-id universe)
          n (count ids)
          encoded (constraints/encode-constraints
                   {:universe universe
                    :current-weights (zipmap ids current)
                    :constraints request-constraints})]
      {:instrument-ids (:instrument-ids encoded)
       :expected-returns (mapv #(* 0.05 (inc %)) (range n))
       :covariance (mapv (fn [i] (mapv #(if (= i %) (* 0.04 (inc i)) 0) (range n))) (range n))
       :encoded-constraints encoded
       :request {:universe universe
                 :current-weights (zipmap ids current)
                 :constraints request-constraints}})))

(def ^:private zero-tolerance
  1e-9)

(defn- zero-weights-satisfy?
  [{:keys [equalities inequalities lower-bounds upper-bounds locked-weights l1-constraints]}]
  (and (every? #(<= (js/Math.abs (:target %)) zero-tolerance) equalities)
       (every? #(and (or (nil? (:lower %)) (<= (:lower %) zero-tolerance))
                     (or (nil? (:upper %)) (>= (:upper %) (- zero-tolerance))))
               inequalities)
       (every? #(or (not (number? %)) (<= % zero-tolerance)) lower-bounds)
       (every? #(or (not (number? %)) (>= % (- zero-tolerance))) upper-bounds)
       (every? #(<= (js/Math.abs (:weight %)) zero-tolerance) locked-weights)
       (every? (fn [{:keys [code max current-weights]}]
                 (case code
                   :turnover (<= (reduce + 0 (map js/Math.abs current-weights))
                                 (+ max zero-tolerance))
                   (>= max (- zero-tolerance))))
               l1-constraints)))

(deftest minimum-risk-rejects-a-request-exactly-when-cash-satisfies-every-row-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario planning-scenario-gen]
                  (let [opts (assoc scenario :objective {:kind :minimum-variance})
                        encoded (:encoded-constraints scenario)
                        plan (objectives/build-solver-plan opts)
                        anchor (first (:problems (objectives/build-display-frontier-plan opts)))]
                    (or (not= :ok (:status encoded))
                        (seq (:conditional-violations encoded))
                        (= (zero-weights-satisfy? anchor)
                           (= :objective-collapses-to-cash (:reason plan)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest joint-reachability-rejection-applies-only-to-objectives-that-encode-net-rows-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario planning-scenario-gen
                               kind (gen/elements [:minimum-variance :target-return :max-sharpe
                                                   :target-volatility :equal-risk
                                                   :inverse-volatility])]
                  (let [encoded (:encoded-constraints scenario)
                        plan (objectives/build-solver-plan
                              (assoc scenario :objective {:kind kind :target-return 0.01
                                                          :target-volatility 0.2}))]
                    (or (not= :ok (:status encoded))
                        (if (contains? objectives/net-row-objective-kinds kind)
                          (or (empty? (:conditional-violations encoded))
                              (= :constraint-presolve (:reason plan)))
                          (not= :constraint-presolve (:reason plan)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private pinned-constraints-gen
  (gen/let [gross (cents 0 1000)
            net (cents -500 500)
            pct (gen/one-of [(gen/return nil) (cents 0 100)])]
    (cond-> {:gross-min gross :gross-max gross :net-min net :net-max net}
      (some? pct) (assoc :net-band-pct pct))))

(def ^:private pad-gesture-gen
  (gen/one-of [(gen/fmap (fn [[g n]] [:point {:gross-target g :net-target n}])
                         (gen/tuple (cents 0 1000) (cents -500 500)))
               (gen/fmap (fn [v] [:band :net v]) (cents 0 100))
               (gen/return [:band :gross 0])]))

(defn- pinned?
  [constraints]
  (and (number? (:gross-min constraints))
       (== (:gross-min constraints) (:gross-max constraints))))

(deftest pinned-gross-survives-every-pad-gesture-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [constraints pinned-constraints-gen
                               gestures (gen/vector pad-gesture-gen 1 5)]
                  (pinned?
                   (reduce (fn [c [kind & args]]
                             (case kind
                               :point (policy/apply-point c (first args))
                               :band (policy/apply-band c (first args) (second args))))
                           constraints
                           gestures))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private constraint-input-gen
  (gen/one-of [(gen/elements [nil "" " " "   " "\t"])
               (gen/fmap str (cents 0 400))]))

(deftest blanking-a-clearable-constraint-field-clears-it-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [constraint-key (gen/elements [:gross-min :max-turnover])
                               value constraint-input-gen]
                  (let [effects (draft-actions/set-portfolio-optimizer-constraint {} constraint-key value)
                        [[_ path-values]] effects
                        written (get (into {} path-values)
                                     [:portfolio :optimizer :draft :constraints constraint-key]
                                     ::absent)]
                    (if (or (nil? value) (str/blank? value))
                      (nil? written)
                      (= (js/parseFloat value) written)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest exposure-map-model-tolerates-an-absent-highlight-set-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [constraints pinned-constraints-gen
                               highlighted (gen/elements [nil #{} #{:gross-min} #{:net-max}])]
                  (let [model (exposure-vm/exposure-map-model {:constraints constraints
                                                               :highlighted-controls highlighted})]
                    (= {:gross (boolean (some #{:gross-min :gross-max} highlighted))
                        :net (boolean (some #{:net-min :net-max} highlighted))}
                       (:highlighted model)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private one-sided-row-gen
  (gen/let [n (gen/choose 1 4)
            coefficients (gen/vector (gen/choose -2 2) n)
            bound (cents -300 300)
            side (gen/elements [:lower :upper])
            code (gen/elements [:gross-floor :net-band :net-exposure :target-return])]
    {:code code :coefficients coefficients side bound}))

(deftest one-sided-row-violations-never-print-a-missing-bound-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows (gen/vector one-sided-row-gen 1 4)
                               weights (gen/vector (cents -300 300) 4)]
                  (let [n (count (:coefficients (first rows)))
                        rows* (mapv #(update % :coefficients (fn [c] (vec (take n (concat c (repeat 0))))))
                                    rows)
                        weights* (vec (take n weights))
                        violations (#'target-selection/solver-result-violations
                                    {:status :solved
                                     :weights weights*
                                     :problem {:instrument-ids (mapv str (range n))
                                               :inequalities rows*}})]
                    (every? #(not (str/includes? (:message %) "N/A")) violations))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private solver-outcome-gen
  (gen/elements [:primal-infeasible :outside-constraints :invalid-solution :error]))

(defn- solver-outcome
  [kind]
  (case kind
    :primal-infeasible {:status :infeasible :solver :osqp :reason :solver-primal-infeasible
                        :details {:violations []}}
    :outside-constraints {:status :infeasible :solver :osqp
                          :reason :solver-solution-outside-constraints
                          :details {:violations [{:code :solver-boundary-row-violation
                                                  :message "row left its bounds."}]}}
    :invalid-solution {:status :solved :solver :osqp :weights [2.0]
                       :problem {:instrument-ids ["A"] :upper-bounds [1.0] :lower-bounds [0.0]}}
    :error {:status :error :solver :osqp}))

(deftest solver-failures-are-classified-by-their-strongest-evidence-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [kinds (gen/vector solver-outcome-gen 1 6)]
                  (let [failure (#'target-selection/solver-failure {:strategy :frontier-sweep}
                                                                    (mapv solver-outcome kinds))
                        present (set kinds)]
                    (= (cond
                         (present :primal-infeasible) :constraints-unsatisfiable
                         (present :outside-constraints) :solver-solution-failed-boundary-check
                         (present :invalid-solution) :solver-returned-invalid-solution
                         :else :solver-returned-no-solution)
                       (:reason failure)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- cash-admissible?
  [{:keys [gross-min net-min net-max]}]
  (and (not (and (number? gross-min) (pos? gross-min)))
       (or (not (number? net-min)) (<= net-min 0))
       (or (not (number? net-max)) (>= net-max 0))))

(deftest no-positioning-preset-admits-the-all-cash-book-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [constraints pinned-constraints-gen
                               preset (gen/elements policy/preset-keys)]
                  (let [applied (policy/apply-preset constraints preset)]
                    (and (not (cash-admissible? applied))
                         (= preset (policy/active-preset applied))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest suggested-gross-floor-rescues-a-cash-collapsed-minimum-risk-run-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario planning-scenario-gen]
                  (let [opts (assoc scenario :objective {:kind :minimum-variance})
                        plan (objectives/build-solver-plan opts)
                        suggested (get-in plan [:details :violations 0 :suggested-gross-floor])]
                    (if (and (= :objective-collapses-to-cash (:reason plan))
                             (number? suggested))
                      (let [request (assoc-in (:request scenario)
                                              [:constraints :gross-floor] suggested)
                            encoded (constraints/encode-constraints request)
                            rescued (objectives/build-solver-plan
                                     (assoc opts :encoded-constraints encoded))]
                        (= :ok (:status rescued)))
                      true))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest the-set-gross-floor-button-rescues-a-cash-collapsed-minimum-risk-run-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario planning-scenario-gen]
                  (let [opts (assoc scenario :objective {:kind :minimum-variance})
                        plan (objectives/build-solver-plan opts)
                        suggested (get-in plan [:details :violations 0 :suggested-gross-floor])
                        suggestions (remediation/suggestions plan)
                        button (first (filter #(= :set-gross-floor (:id %)) suggestions))]
                    (cond
                      (not= :objective-collapses-to-cash (:reason plan))
                      true

                      (and (number? suggested) (>= suggested 0.01))
                      (let [[[action control value] & more] (:actions button)
                            rescued (objectives/build-solver-plan
                                     (assoc opts :encoded-constraints
                                            (constraints/encode-constraints
                                             (assoc-in (:request scenario)
                                                       [:constraints :gross-floor] value))))]
                        (and (nil? more)
                             (= :actions/set-portfolio-optimizer-constraint action)
                             (= :gross-min control)
                             (number? value)
                             (<= 0.01 value (+ suggested 1e-9))
                             (= :ok (:status rescued))))

                      :else
                      (and (seq suggestions)
                           (not-any? :actions suggestions))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
