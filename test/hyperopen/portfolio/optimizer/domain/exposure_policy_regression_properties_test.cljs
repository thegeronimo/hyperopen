(ns hyperopen.portfolio.optimizer.domain.exposure-policy-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.exposure :as exposure-actions]
            [hyperopen.portfolio.optimizer.application.view-model.exposure :as exposure-vm]
            [hyperopen.portfolio.optimizer.domain.exposure-policy :as policy]))

(def ^:private constraints-path [:portfolio :optimizer :draft :constraints])
(def ^:private objective-kind-path [:portfolio :optimizer :draft :objective :kind])
(def ^:private zoom-level-path [:portfolio-ui :optimizer :exposure-zoom-level])

(def ^:private gross-floor-gen
  (gen/one-of [(gen/return :none)
               (gen/return :pinned)
               (gen/return 0)
               (gen/fmap #(/ % 100) (gen/choose 0 100))]))

(def ^:private absolute-net-band-gen
  (gen/elements [nil 0.0]))

(def ^:private net-band-pct-gen
  (gen/one-of [absolute-net-band-gen
               (gen/fmap #(/ % 100) (gen/choose 0 50))
               (gen/fmap #(/ % 100) (gen/choose 50 100))]))

(defn- constraints-gen
  [band-gen]
  (gen/let [gross-max-twentieths (gen/choose 0 240)
            floor gross-floor-gen
            net-fraction (gen/choose -100 100)
            spread-hundredths (gen/one-of [(gen/return 0) (gen/choose 0 50)])
            net-band-pct band-gen]
    (let [gross-max (/ gross-max-twentieths 20)
          gross-min (case floor
                      :none nil
                      :pinned gross-max
                      (* floor gross-max))
          gross-target (if gross-min (/ (+ gross-min gross-max) 2) gross-max)
          net-target (* (/ net-fraction 100) gross-target)
          half-spread (/ spread-hundredths 200)]
      (cond-> {:gross-max gross-max
               :net-min (- net-target half-spread)
               :net-max (+ net-target half-spread)
               :max-asset-weight 0.5}
        gross-min (assoc :gross-min gross-min)
        (some? net-band-pct) (assoc :net-band-pct net-band-pct)))))

(def ^:private current-exposure-gen
  (gen/one-of [(gen/return nil)
               (gen/let [gross-tenths (gen/choose 0 120)
                         net-fraction (gen/choose -100 100)]
                 (let [gross (/ gross-tenths 10)]
                   {:gross gross :net (* gross (/ net-fraction 100))}))]))

(def ^:private stored-zoom-gen
  (gen/one-of [(gen/return nil) (gen/choose 0 policy/max-zoom-level)]))

(def ^:private objective-kind-gen
  (gen/elements [nil :minimum-variance :max-sharpe :equal-risk :inverse-volatility]))

(def ^:private bounds-gen
  (gen/let [left (gen/choose -50 200)
            top (gen/choose -50 200)
            width (gen/choose 20 400)
            height (gen/choose 20 400)]
    {:left left :top top :width width :height height}))

(defn- pointer-gen
  [{:keys [left top width height]}]
  (gen/let [fx (gen/one-of [(gen/return 0) (gen/return 100) (gen/choose -50 150)])
            fy (gen/one-of [(gen/return 0) (gen/return 100) (gen/choose -50 150)])]
    {:client-x (+ left (* width (/ fx 100)))
     :client-y (+ top (* height (/ fy 100)))}))

(defn- scenario-gen
  [band-gen]
  (gen/let [constraints (constraints-gen band-gen)
            current-exposure current-exposure-gen
            stored-zoom stored-zoom-gen
            objective-kind objective-kind-gen
            bounds bounds-gen
            pointers (gen/vector (pointer-gen bounds) 1 5)]
    {:state (-> {}
                (assoc-in constraints-path constraints)
                (assoc-in objective-kind-path objective-kind)
                (assoc-in zoom-level-path stored-zoom))
     :current-exposure current-exposure
     :bounds bounds
     :pointers pointers}))

(defn- apply-effects
  [state effects]
  (reduce (fn [state* [effect & args]]
            (case effect
              :effects/save-many (reduce (fn [s [path value]] (assoc-in s path value))
                                         state*
                                         (first args))
              :effects/save (assoc-in state* (first args) (second args))
              state*))
          state
          effects))

(defn- pad-model
  [state current-exposure]
  (exposure-vm/exposure-map-model
   {:objective-kind (get-in state objective-kind-path)
    :constraints (get-in state constraints-path)
    :current-exposure current-exposure
    :zoom-level (get-in state zoom-level-path)}))

(defn- drag
  [state {:keys [axis zoom]} bounds {:keys [client-x client-y]}]
  (apply-effects state
                 (exposure-actions/set-portfolio-optimizer-exposure-point
                  state client-x client-y bounds 1
                  (:gross-max axis) (:net-extent axis) (:level zoom))))

(defn- axis-held?
  [before after]
  (let [axis (:axis before)
        axis' (:axis after)]
    (if (some? (get-in before [:zoom :level]))
      (= axis axis')
      (and (<= (:gross-max axis') (:gross-max axis))
           (<= (:net-extent axis') (:net-extent axis))))))

(deftest repeated-drag-on-the-overflow-scale-holds-the-axis-and-the-target-test
  (let [bounds {:left 0 :top 0 :width 20 :height 20}
        pointer {:client-x 0 :client-y 0}]
    (doseq [[label constraints]
            [["short bias" {:gross-max 11.25 :net-min -9.675 :net-max -9.675
                            :max-asset-weight 0.5 :net-band-pct 0.92}]
             ["long bias" {:gross-max 11.9 :net-min 9.163 :net-max 9.163
                           :max-asset-weight 0.5 :net-band-pct 0.92}]]]
      (testing label
        (let [state (assoc-in {} constraints-path constraints)
              states (take 4 (iterate #(drag % (pad-model % nil) bounds pointer) state))
              models (map #(pad-model % nil) states)]
          (is (nil? (get-in (first models) [:zoom :level])) "starts on the overflow scale")
          (is (every? #(= {:gross-max 40 :net-extent 40} (:axis %)) models))
          (is (every? #(= [40 -3.2] ((juxt :gross-target :net-target) (:policy %)))
                      (rest models))
              "a pointer held still keeps the same target"))))))

(deftest dragging-under-any-net-band-never-rescales-the-pad-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state current-exposure bounds pointers]} (scenario-gen net-band-pct-gen)]
                  (loop [state state
                         pointers pointers]
                    (if-let [pointer (first pointers)]
                      (let [before (pad-model state current-exposure)
                            state' (drag state before bounds pointer)
                            after (pad-model state' current-exposure)]
                        (if (axis-held? before after)
                          (recur state' (rest pointers))
                          false))
                      true))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest drag-targets-under-any-net-band-stay-inside-the-axis-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state current-exposure bounds pointers]} (scenario-gen net-band-pct-gen)]
                  (let [model (pad-model state current-exposure)
                        {:keys [gross-max net-extent]} (:axis model)
                        {:keys [gross-band net-band-pct]} (policy/constraints->policy
                                                           (get-in state constraints-path))]
                    (every? (fn [{:keys [client-x client-y]}]
                              (let [{:keys [gross-target net-target]}
                                    (policy/point->targets {:client-x client-x
                                                            :client-y client-y
                                                            :bounds bounds
                                                            :buttons 1
                                                            :gross-axis-max gross-max
                                                            :net-axis-extent net-extent
                                                            :gross-band gross-band
                                                            :net-band-pct net-band-pct})]
                                (and (>= gross-target (js/Math.abs net-target))
                                     (<= (+ gross-target gross-band) (+ gross-max 1e-9))
                                     (<= (+ (js/Math.abs net-target)
                                            (* (policy/clamp-net-band-pct net-band-pct)
                                               (+ gross-target gross-band)))
                                         (+ net-extent 1e-9)))))
                            pointers))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private band-edit-gen
  (gen/one-of [(gen/fmap (fn [v] [:gross (/ v 100)]) (gen/choose 0 60))
               (gen/fmap (fn [v] [:net-pct v]) (gen/choose 0 120))]))

(deftest band-edits-never-shrink-the-pad-under-the-slider-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state current-exposure]} (scenario-gen net-band-pct-gen)
                               edits (gen/vector band-edit-gen 1 4)]
                  (loop [state state
                         edits edits]
                    (if-let [[axis value] (first edits)]
                      (let [before (pad-model state current-exposure)
                            state' (apply-effects state
                                                  (exposure-actions/set-portfolio-optimizer-exposure-band
                                                   state axis value
                                                   (get-in before [:zoom :level])))
                            after (pad-model state' current-exposure)
                            level (get-in before [:zoom :level])
                            level' (get-in after [:zoom :level])]
                        (if (or (nil? level)
                                (nil? level')
                                (>= level' level))
                          (recur state' (rest edits))
                          false))
                      true))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest discontinuous-policy-changes-refit-the-pad-to-the-new-policy-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [state current-exposure]} (scenario-gen net-band-pct-gen)
                               change (gen/elements (conj (vec policy/preset-keys) :reset))]
                  (let [effects (if (= :reset change)
                                  (exposure-actions/reset-portfolio-optimizer-constraints-to-system state)
                                  (exposure-actions/apply-portfolio-optimizer-exposure-preset state change))
                        state' (apply-effects state effects)
                        {:keys [level fit-level]} (:zoom (pad-model state' current-exposure))]
                    (and (nil? (get-in state' zoom-level-path))
                         (= level fit-level)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private zoom-request-gen
  (gen/one-of [(gen/choose -3 8)
               (gen/fmap #(/ % 4) (gen/choose -8 24))
               (gen/fmap str (gen/choose -2 6))
               (gen/elements [nil "" "abc" js/NaN js/Infinity])]))

(deftest zoom-control-stores-only-real-zoom-levels-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [requested zoom-request-gen]
                  (let [effects (exposure-actions/set-portfolio-optimizer-exposure-zoom-level
                                 {} requested)
                        numeric (cond
                                  (number? requested) requested
                                  (and (string? requested) (re-matches #"-?\d+" requested))
                                  (js/parseInt requested 10))
                        valid? (and (number? numeric)
                                    (js/isFinite numeric)
                                    (integer? numeric)
                                    (<= 0 numeric policy/max-zoom-level))]
                    (if valid?
                      (= [[:effects/save zoom-level-path numeric]] effects)
                      (= [] effects)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
