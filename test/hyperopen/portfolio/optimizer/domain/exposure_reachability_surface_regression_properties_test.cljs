(ns hyperopen.portfolio.optimizer.domain.exposure-reachability-surface-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.engine.payload :as payload]
            [hyperopen.portfolio.optimizer.application.engine.target-selection :as target-selection]
            [hyperopen.portfolio.optimizer.domain.exposure-reachability :as reachability]
            [hyperopen.portfolio.optimizer.infrastructure.osqp :as osqp]
            [hyperopen.views.portfolio.optimize.infeasible-panel :as infeasible-panel]
            [hyperopen.views.portfolio.optimize.infeasible-remediation :as remediation]
            [hyperopen.views.portfolio.optimize.setup-exposure-map :as setup-exposure-map]))

(defn- cents
  [lo hi]
  (gen/fmap #(/ % 100) (gen/choose lo hi)))

(def ^:private labelled-instrument-gen
  (gen/let [kind (gen/elements [:perp-with-coin :spot-with-base :perp-without-label
                                :spot-without-label :outside-universe])
            tag (gen/choose 100 999)]
    (let [id (if (#{:spot-with-base :spot-without-label} kind)
               (str "spot:@" tag)
               (str "perp:" (name kind) tag))]
      {:instrument-id id
       :label (case kind
                :perp-with-coin (str "COIN" tag)
                :spot-with-base (str "BASE" tag)
                nil)
       :instrument (case kind
                     :perp-with-coin {:instrument-id id :market-type :perp :coin (str "COIN" tag)}
                     :spot-with-base {:instrument-id id :market-type :spot :base (str "BASE" tag)}
                     :perp-without-label {:instrument-id id :market-type :perp}
                     :spot-without-label {:instrument-id id :market-type :spot}
                     nil)})))

(def ^:private labelled-plan-gen
  (gen/let [instruments (gen/vector-distinct-by :instrument-id labelled-instrument-gen
                                                {:min-elements 1 :max-elements 6})
            row-picks (gen/vector (gen/vector (gen/choose 0 5) 0 4) 1 3)
            capacities (gen/vector (cents 0 100) 4)
            with-rows (gen/vector gen/boolean 3)]
    {:instruments instruments
     :violations (mapv (fn [picks with-rows?]
                         (cond-> {:code :net-unreachable-given-sides
                                  :direction :net-above-band
                                  :gross-floor 2}
                           with-rows?
                           (assoc :binding-capacity
                                  (mapv (fn [pick capacity]
                                          {:instrument-id (:instrument-id
                                                           (nth instruments
                                                                (mod pick (count instruments))))
                                           :capacity capacity})
                                        picks
                                        capacities))))
                       row-picks
                       with-rows)}))

(deftest infeasible-payload-labels-binding-capacity-rows-with-universe-symbols-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [instruments violations]} labelled-plan-gen]
                  (let [labels (into {} (map (juxt :instrument-id :label)) instruments)
                        delivered (payload/infeasible-payload
                                   {:scenario-id "scenario-1"
                                    :universe (vec (keep :instrument instruments))}
                                   {:instrument-ids (mapv :instrument-id instruments)}
                                   {}
                                   {:status :infeasible
                                    :reason :constraint-presolve
                                    :details {:violations violations}})
                        expected (mapv (fn [violation]
                                         (cond-> violation
                                           (contains? violation :binding-capacity)
                                           (update :binding-capacity
                                                   (fn [rows]
                                                     (mapv (fn [row]
                                                             (if-let [label (labels (:instrument-id row))]
                                                               (assoc row :display-symbol label)
                                                               row))
                                                           rows)))))
                                       violations)]
                    (and (= expected (get-in delivered [:details :violations]))
                         (= "scenario-1" (:scenario-id delivered))
                         (= :constraint-presolve (:reason delivered))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private forced-net-scenario-gen
  (gen/let [dominant-caps (gen/vector (cents 20 100) 2 6)
            thin-caps (gen/vector (cents 0 5) 1 2)
            floor-share (gen/choose 60 99)
            ceiling-slack (cents 0 100)
            band-gap-share (gen/choose 5 90)
            band-width (gen/one-of [(gen/return nil) (cents 0 100)])
            q (gen/one-of [(gen/return 0) (cents 0 10)])
            dominant-side (gen/elements [:long :short])]
    (let [thin-capacity (reduce + thin-caps)
          gross-floor (+ (* (reduce + dominant-caps) (/ floor-share 100)) thin-capacity)
          band-edge (* (- gross-floor (* 2 thin-capacity)) (- 1 (/ band-gap-share 100)))
          long-caps (if (= :long dominant-side) dominant-caps thin-caps)
          short-caps (if (= :long dominant-side) thin-caps dominant-caps)]
      {:dominant-side dominant-side
       :box (vec (concat (map (fn [cap] {:lower 0 :upper cap}) long-caps)
                         (map (fn [cap] {:lower (- cap) :upper 0}) short-caps)))
       :limits (merge {:gross-floor gross-floor
                       :gross-max (+ gross-floor ceiling-slack)
                       :q q}
                      (if (= :long dominant-side)
                        {:net-max band-edge
                         :net-min (when band-width (- band-edge band-width))}
                        {:net-min (- band-edge)
                         :net-max (when band-width (+ (- band-edge) band-width))}))})))

(defn- presolve
  [box {:keys [net-min net-max q gross-floor gross-max]}]
  (reachability/violations
   {:instrument-ids (mapv #(str "asset-" %) (range (count box)))
    :lower-bounds (mapv :lower box)
    :upper-bounds (mapv :upper box)
    :net-limits (cond-> {}
                  (some? net-min) (assoc :min net-min)
                  (some? net-max) (assoc :max net-max))
    :net-band-pct q
    :gross-floor gross-floor
    :gross-max gross-max
    :long-only? false
    :net-band-encodable? true}))

(def ^:private limit-written-by-control
  {:net-min :net-min
   :net-max :net-max
   :gross-min :gross-floor
   :net-band-pct :q})

(defn- click
  [limits actions]
  (reduce (fn [limits* [action control value]]
            (if (and (= :actions/set-portfolio-optimizer-constraint action)
                     (contains? limit-written-by-control control))
              (assoc limits* (limit-written-by-control control) value)
              (reduced nil)))
          limits
          actions))

(deftest every-infeasible-banner-fix-button-clears-the-presolve-it-was-offered-for-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [box limits dominant-side]} forced-net-scenario-gen]
                  (let [violations (presolve box limits)
                        buttons (filter :actions
                                        (remediation/suggestions
                                         {:status :infeasible
                                          :reason :constraint-presolve
                                          :details {:violations violations}}))
                        net-button-id (if (= :long dominant-side)
                                        :raise-net-target
                                        :lower-net-target)]
                    (if (empty? violations)
                      (pos? (:q limits))
                      (and (or (nil? (:reachable-net-display (first violations)))
                               (some #(= net-button-id (:id %)) buttons))
                           (every? (fn [{:keys [actions label]}]
                                     (let [fixed (click limits actions)]
                                       (and (not (str/blank? label))
                                            (some? fixed)
                                            (= [] (presolve box fixed)))))
                                   buttons))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private nonzero-leg-junk-gen
  (gen/one-of [(cents 5 100) (cents -100 -5)]))

(def ^:private raw-primal-scenario-gen
  (gen/let [n (gen/choose 1 6)
            caps (gen/vector (cents 10 100) n)
            fractions (gen/vector (gen/choose -100 100) n)
            leg-junk (gen/vector nonzero-leg-junk-gen n)
            turnover-junk (gen/vector nonzero-leg-junk-gen (* 2 n))
            current (gen/vector (cents -100 100) n)
            layout (gen/elements [:unsplit :gross :gross-and-turnover])
            breach (gen/one-of [(gen/return nil)
                                (gen/tuple (gen/choose 0 (dec n)) (cents 1 50))])]
    (let [weights (mapv (fn [cap fraction] (* cap (/ fraction 100))) caps fractions)
          weights* (if-let [[idx amount] breach]
                     (assoc weights idx (+ (nth caps idx) amount))
                     weights)
          legs (concat (map (fn [w junk] (+ (max w 0) junk)) weights* leg-junk)
                       (map (fn [w junk] (+ (max (- w) 0) junk)) weights* leg-junk))]
      {:problem {:instrument-ids (mapv #(str "asset-" %) (range n))
                 :quadratic (mapv (fn [i] (mapv #(if (= i %) 1 0) (range n))) (range n))
                 :linear (vec (repeat n 0))
                 :lower-bounds (mapv - caps)
                 :upper-bounds caps
                 :equalities []
                 :inequalities []
                 :l1-constraints
                 (case layout
                   :unsplit []
                   :gross [{:code :gross-exposure
                            :max (reduce + (map js/Math.abs weights*))
                            :requires-split-variables? true}]
                   :gross-and-turnover [{:code :gross-exposure
                                         :max (reduce + (map js/Math.abs weights*))
                                         :requires-split-variables? true}
                                        {:code :turnover
                                         :max 0
                                         :current-weights current
                                         :requires-split-variables? true}])}
       :layout layout
       :breached? (some? breach)
       :weights weights*
       :raw (case layout
              :unsplit weights*
              :gross (vec legs)
              :gross-and-turnover (vec (concat legs turnover-junk)))})))

(deftest only-rows-with-a-downstream-counterpart-can-reject-a-raw-solver-point-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [problem layout breached? weights raw]} raw-primal-scenario-gen]
                  (let [parts (osqp/build-static-parts-uncached problem)
                        classified (#'osqp/normalize-solution
                                    problem
                                    (js/Float64Array.from (clj->js raw))
                                    (:decode parts)
                                    parts)]
                    (if breached?
                      (and (= :solver-solution-outside-constraints (:reason classified))
                           (not (contains? classified :weights))
                           (= (if (= :unsplit layout) :weight-bound :weight-upper-bound)
                              (get-in classified [:details :violations 0 :constraint-code])))
                      (and (= :solved (:status classified))
                           (every? #(< (js/Math.abs %) 1e-9)
                                   (map - weights (:weights classified))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private self-reported-violation-gen
  (gen/one-of [(gen/fmap (fn [n] {:code :solver-boundary-row-violation
                                  :message (str "row " n " left its bounds.")})
                         (gen/choose 0 99))
               (gen/return {:code :weight-violation :index 0 :bound 1})
               (gen/return {:code :weight-violation :message "   "})
               (gen/return {:code :weight-violation :message nil})
               (gen/return "not a violation map")
               (gen/return nil)]))

(def ^:private undecoded-result-gen
  (gen/let [status (gen/elements [:infeasible :error :unsupported])
            violations (gen/one-of [(gen/return nil)
                                    (gen/return {:code :not-a-sequence
                                                 :message "map in place of a list"})
                                    (gen/vector self-reported-violation-gen 0 4)])
            details? gen/boolean]
    (cond-> {:status status :solver :osqp}
      details? (assoc :details {:violations violations}))))

(defn- readable?
  [violation]
  (and (map? violation)
       (string? (:message violation))
       (not (str/blank? (:message violation)))))

(deftest a-run-failure-carries-exactly-the-readable-violations-solvers-reported-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [results (gen/vector undecoded-result-gen 1 5)]
                  (let [failure (#'target-selection/solver-failure {:strategy :single-qp} results)
                        per-result (mapv (fn [result]
                                           (let [violations (get-in result [:details :violations])]
                                             (if (sequential? violations)
                                               (filterv readable? violations)
                                               [])))
                                         results)
                        all (vec (apply concat per-result))]
                    (and (= all (get-in failure [:details :violations]))
                         (= per-result
                            (mapv :violations (get-in failure [:details :rejected-results])))
                         (= (if (seq all)
                              :solver-returned-invalid-solution
                              :solver-returned-no-solution)
                            (:reason failure))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private uncomputable-row-gen
  (gen/let [kind (gen/elements [:turnover :inequality-lower :inequality-upper :equality])
            bound (cents -300 300)
            surplus (gen/choose 1 3)]
    {:kind kind :bound bound :surplus surplus}))

(defn- uncomputable-problem
  [n {:keys [kind bound surplus]}]
  (let [mis-sized (vec (repeat (+ n surplus) 1))]
    (merge {:instrument-ids (mapv str (range n))
            :lower-bounds (vec (repeat n -10))
            :upper-bounds (vec (repeat n 10))}
           (case kind
             :turnover {:l1-constraints [{:code :turnover
                                          :max (js/Math.abs bound)
                                          :current-weights mis-sized}]}
             :inequality-lower {:inequalities [{:code :net-exposure
                                                :coefficients mis-sized
                                                :lower bound}]}
             :inequality-upper {:inequalities [{:code :net-exposure
                                                :coefficients mis-sized
                                                :upper bound}]}
             :equality {:equalities [{:code :net-exposure
                                      :coefficients mis-sized
                                      :target bound}]}))))

(deftest rows-whose-value-cannot-be-computed-are-reported-without-a-placeholder-number-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [weights (gen/vector (cents -100 100) 1 4)
                               row uncomputable-row-gen]
                  (let [violations (#'target-selection/solver-result-violations
                                    {:status :solved
                                     :weights weights
                                     :problem (uncomputable-problem (count weights) row)})
                        message (:message (first violations))
                        shown-bound (.toFixed (if (= :turnover (:kind row))
                                                (js/Math.abs (:bound row))
                                                (:bound row))
                                              4)]
                    (and (= 1 (count violations))
                         (nil? (:value (first violations)))
                         (string? message)
                         (str/includes? message shown-bound)
                         (not-any? #(str/includes? message %) ["N/A" "NaN" "null" "undefined"])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private net-unreachable-violation-gen
  (gen/let [long-only? (gen/elements [true false nil])
            direction (gen/elements [:net-above-band :net-below-band])]
    (cond-> {:code :net-unreachable-given-sides :direction direction}
      (some? long-only?) (assoc :long-only? long-only?))))

(def ^:private cash-collapse-violation-gen
  (gen/let [ceiling (gen/one-of [(gen/return :absent) (cents 1 400) (gen/return 0) (cents -100 -1)])]
    (cond-> {:code :minimum-risk-without-exposure-floor}
      (not= :absent ceiling) (assoc :max-feasible-gross-floor ceiling))))

(deftest highlighted-controls-are-the-ones-that-can-move-the-violation-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [violation (gen/one-of [net-unreachable-violation-gen
                                                      cash-collapse-violation-gen])]
                  (let [highlighted (infeasible-panel/highlighted-control-keys
                                     {:status :infeasible
                                      :details {:violations [violation]}})]
                    (if (= :net-unreachable-given-sides (:code violation))
                      (= (if (true? (:long-only? violation))
                           #{:gross-min :gross-max :max-asset-weight :long-only?}
                           #{:gross-min :gross-max :max-asset-weight :net-min :net-max})
                         highlighted)
                      (let [ceiling (:max-feasible-gross-floor violation)]
                        (= (if (or (nil? ceiling) (pos? ceiling))
                             #{:net-min :net-max :gross-min}
                             #{:net-min :net-max})
                           highlighted))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private net-band-slider-role
  "portfolio-optimizer-exposure-net-band")

(defn- nodes-with-role
  [hiccup role]
  (filter #(and (vector? %) (map? (second %)) (= role (:data-role (second %))))
          (tree-seq coll? seq hiccup)))

(deftest net-band-slider-stops-at-the-ceiling-the-model-publishes-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [ceiling (gen/elements [nil 0.1 0.25 0.5 0.75 1])
                               half-percents (gen/choose 0 200)]
                  (let [band (/ half-percents 200)
                        ceiling-pct (* 100 (or ceiling 0.5))
                        band-pct (* 100 band)
                        past-ceiling? (> band-pct (+ ceiling-pct 1e-9))
                        hiccup (setup-exposure-map/bands-block
                                {:gross-band 0.1
                                 :net-band-pct band
                                 :net-band-abs-preview band
                                 :max-band 1
                                 :zoom {:level 0}
                                 :echo {:gross-max 1}
                                 :net-editable? true
                                 :net-band-pct-slider-max ceiling})
                        slider (second (first (nodes-with-role hiccup net-band-slider-role)))
                        pinned-notes (nodes-with-role hiccup (str net-band-slider-role "-pinned"))]
                    (and (some? slider)
                         (< (js/Math.abs (- ceiling-pct (:max slider))) 1e-9)
                         (< (js/Math.abs (- (min band-pct ceiling-pct)
                                            (js/parseFloat (:value slider))))
                            1e-9)
                         (= (str past-ceiling?) (:data-pinned slider))
                         (= past-ceiling? (boolean (seq pinned-notes)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
