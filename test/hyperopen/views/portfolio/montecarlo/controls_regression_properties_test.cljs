(ns hyperopen.views.portfolio.montecarlo.controls-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.montecarlo.actions :as mc-actions]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.montecarlo.controls :as controls]))

(def ^:private horizon-labels
  {3 "3M" 6 "6M" 12 "1Y" 24 "2Y"})

(defn- controls-view
  [total-years]
  (controls/controls-bar
   {:controls (assoc mc-actions/default-controls :method :bootstrap :horizon 6)
    :sims-options mc-actions/sims-options
    :horizon-options mc-actions/horizon-options
    :method-options mc-actions/method-options
    :sample-size 53
    :total-years total-years
    :chrome {:set-control-action :actions/set-portfolio-monte-carlo-control
             :rerun-action :actions/rerun-portfolio-monte-carlo
             :data-role-prefix "portfolio-monte-carlo"}}))

(defn- horizon-button
  [view months]
  (hiccup/find-first-node
   view
   #(and (= :button (first %))
         (= #{(get horizon-labels months)} (hiccup/direct-texts %)))))

(defn- enabled?
  [button]
  (not (true? (get-in button [1 :disabled]))))

(defn- enabled-horizons
  [total-years]
  (let [view (controls-view total-years)]
    (set (filter #(enabled? (horizon-button view %)) mc-actions/horizon-options))))

(def ^:private boundary-years-gen
  (gen/let [months (gen/elements mc-actions/horizon-options)
            side (gen/elements [-1 1])
            nudge (gen/elements [1e-9 1e-6 1e-4 1e-3 0.01 0.0166])]
    (max 0 (+ (- (/ months 12) (/ 1 24)) (* side nudge)))))

(def ^:private years-gen
  (gen/one-of [(gen/double* {:infinite? false :NaN? false :min 0 :max 3})
               boundary-years-gen
               (gen/elements [0 1 2 (/ 364 365.2425) (/ 365 365.2425)])]))

(defn- reference-enabled
  [years]
  (set (filter #(>= years (- (/ % 12) (/ 1 24)))
               mc-actions/horizon-options)))

(deftest horizon-option-enabled-iff-within-observed-months-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [years years-gen]
                  (let [boundary-distance (apply min
                                                 (map #(Math/abs (- years (- (/ % 12) (/ 1 24))))
                                                      mc-actions/horizon-options))]
                    (or (< boundary-distance 1e-9)
                        (= (reference-enabled years) (enabled-horizons years))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest one-year-horizon-stays-selectable-for-near-year-histories-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [years (gen/double* {:infinite? false :NaN? false :min (- 1 (/ 1 24) -1e-6) :max 1.9})]
                  (let [view (controls-view years)
                        one-year (horizon-button view 12)]
                    (and (enabled? one-year)
                         (= [[:actions/set-portfolio-monte-carlo-control :horizon 12]]
                            (get-in one-year [1 :on :click]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest enabled-horizons-grow-monotonically-with-history-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [a years-gen
                               b years-gen]
                  (let [[shorter longer] (sort [a b])]
                    (every? (enabled-horizons longer) (enabled-horizons shorter)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest disabled-horizon-buttons-carry-no-click-action-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [years years-gen]
                  (let [view (controls-view years)]
                    (every? (fn [months]
                              (let [button (horizon-button view months)]
                                (if (enabled? button)
                                  (= [[:actions/set-portfolio-monte-carlo-control :horizon months]]
                                     (get-in button [1 :on :click]))
                                  (nil? (get-in button [1 :on :click])))))
                            mc-actions/horizon-options))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
