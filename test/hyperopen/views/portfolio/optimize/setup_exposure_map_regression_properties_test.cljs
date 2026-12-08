(ns hyperopen.views.portfolio.optimize.setup-exposure-map-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.view-model.exposure :as vm]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.setup-exposure-map :as exposure-map]))

(def ^:private net-band-gen
  (gen/frequency [[1 (gen/return nil)]
                  [1 (gen/return 0)]
                  [6 (gen/fmap #(/ % 100.0) (gen/choose 1 100))]]))

(def ^:private net-bounds-gen
  (gen/fmap (fn [[low spread]] [low (+ low spread)])
            (gen/tuple (gen/elements [-1.5 -0.5 0.0 0.5 1.0])
                       (gen/elements [0.0 0.2 1.0]))))

(def ^:private objective-gen
  (gen/elements [:minimum-variance :max-sharpe :equal-risk]))

(defn- bands-node
  [net-band-pct [net-min net-max] objective-kind]
  (exposure-map/bands-block
   (vm/exposure-map-model
    {:objective-kind objective-kind
     :constraints {:gross-max 2.0
                   :net-min net-min
                   :net-max net-max
                   :net-band-pct net-band-pct
                   :max-asset-weight 0.5}})))

(defn- input-attrs
  [node]
  (map hiccup/node-attrs
       (hiccup/find-all-nodes node #(= :input (first %)))))

(deftest net-band-entry-field-is-a-decimal-text-input-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [net-band-pct net-band-gen
                               bounds net-bounds-gen
                               objective-kind objective-gen]
                  (let [node (bands-node net-band-pct bounds objective-kind)
                        inputs (input-attrs node)
                        entry (hiccup/find-by-data-role
                               node "portfolio-optimizer-exposure-net-band-input")
                        entry-attrs (hiccup/node-attrs entry)
                        non-range (remove #(= "range" (:type %)) inputs)]
                    (and (some? entry)
                         (= "text" (:type entry-attrs))
                         (= "decimal" (:inputmode entry-attrs))
                         (every? #(not (contains? entry-attrs %)) [:min :max :step])
                         (not-any? #(= "number" (:type %)) inputs)
                         (every? #(and (= "text" (:type %))
                                       (= "decimal" (:inputmode %))
                                       (not-any? (partial contains? %) [:min :max :step]))
                                 non-range)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
