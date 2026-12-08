(ns hyperopen.views.portfolio.optimize.setup-constraint-controls-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.progress :as progress]
            [hyperopen.portfolio.optimizer.application.run-bridge-workflow :as run-bridge]
            [hyperopen.portfolio.optimizer.domain.exposure-policy :as exposure-policy]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.setup-constraint-controls :as constraint-controls]))

(def ^:private note-role "portfolio-optimizer-preset-holdings-constraints-note")
(def ^:private holdings-label "Custom · from holdings")

(def ^:private custom-envelope-gen
  (gen/fmap (fn [[gross-max net-min net-spread cap long-only?]]
              {:gross-max gross-max
               :net-min net-min
               :net-max (+ net-min net-spread)
               :max-asset-weight cap
               :long-only? long-only?})
            (gen/tuple (gen/elements [1.01 1.77 1.5 2.4 2.99 3.5 4.0])
                       (gen/elements [-1.52 -0.3 0.0 0.4 1.0])
                       (gen/elements [0.0 0.11 0.5])
                       (gen/elements [0.1 0.3 0.77 1.52])
                       gen/boolean)))

(def ^:private preset-envelope-gen
  (gen/fmap (fn [[preset cap]]
              {:preset preset
               :constraints (exposure-policy/apply-preset {:max-asset-weight cap} preset)})
            (gen/tuple (gen/elements exposure-policy/preset-keys)
                       (gen/elements [0.1 0.9]))))

(def ^:private constraints-gen
  (gen/one-of [(gen/fmap (fn [c] {:custom? true :constraints c}) custom-envelope-gen)
               (gen/fmap (fn [m] (assoc m :custom? false)) preset-envelope-gen)]))

(def ^:private source-kind-gen
  (gen/elements [:holdings :custom :vault nil]))

(defn- section-for
  [constraints source-kind]
  (constraint-controls/constraints-section
   {:objective {:kind :max-sharpe}
    :constraints constraints
    :metadata (when source-kind {:universe-source {:kind source-kind}})}
   #{}))

(deftest holdings-seeded-custom-constraints-are-disclosed-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [custom? constraints]} constraints-gen
                               source-kind source-kind-gen]
                  (let [section (section-for constraints source-kind)
                        strings (set (hiccup/collect-strings section))
                        disclosed? (and custom? (= :holdings source-kind))]
                    (and (= disclosed? (some? (hiccup/find-by-data-role section note-role)))
                         (= disclosed? (contains? strings holdings-label))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest named-preset-label-is-never-overwritten-by-holdings-source-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [preset constraints]} preset-envelope-gen
                               source-kind source-kind-gen]
                  (let [section (section-for constraints source-kind)
                        strings (set (hiccup/collect-strings section))]
                    (and (contains? strings (get exposure-policy/preset-labels preset))
                         (not (contains? strings holdings-label))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private refresh-command
  {:command/type
   :optimizer.workflow/refresh-portfolio-optimizer-rebalance-slippage-snapshots})

(def ^:private reveal-on-draft-alias-command
  {:command/type :optimizer.workflow/reveal-results
   :path "/portfolio/optimize/draft"})

(def ^:private scenario-id-gen
  (gen/elements [nil "draft" "draft-current" "draft-7" "scn-1" "scenario-42"]))

(def ^:private run-and-loaded-ids-gen
  (gen/bind scenario-id-gen
            (fn [run-scenario-id]
              (gen/tuple (gen/return run-scenario-id)
                         (gen/frequency [[3 (gen/return nil)]
                                         [2 (gen/return run-scenario-id)]
                                         [1 scenario-id-gen]])))))

(defn- superseded-run?
  [run-scenario-id loaded-id]
  (and (some? run-scenario-id)
       (some? loaded-id)
       (not= run-scenario-id loaded-id)))

(defn- solved-run-commands
  [path run-scenario-id loaded-id]
  (let [state {:router {:path path}
               :portfolio {:optimizer {:active-scenario {:loaded-id loaded-id}
                                       :draft {:metadata {:dirty? true}}
                                       :optimization-progress
                                       (progress/begin-progress
                                        {:run-id "run-1"
                                         :scenario-id run-scenario-id
                                         :request {:scenario-id run-scenario-id}
                                         :started-at-ms 100})
                                       :run-state {:status :running
                                                   :run-id "run-1"
                                                   :scenario-id run-scenario-id
                                                   :request-signature {:seed 1}}}}}]
    (:commands (run-bridge/handle-worker-message
                {:state state
                 :message {:id "run-1"
                           :type "optimizer-result"
                           :payload (cond-> {:status :solved}
                                      run-scenario-id (assoc :scenario-id run-scenario-id))}
                 :computed-at-ms 400}))))

(deftest solved-run-from-workspace-reveals-on-draft-alias-whatever-its-scenario-id-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [path (gen/elements ["/portfolio/optimize" "/portfolio/optimize/new"])
                               [run-scenario-id loaded-id] run-and-loaded-ids-gen]
                  (= (if (superseded-run? run-scenario-id loaded-id)
                       []
                       [refresh-command reveal-on-draft-alias-command])
                     (solved-run-commands path run-scenario-id loaded-id))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unbound-run-watched-on-draft-alias-stays-in-place-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [[run-scenario-id loaded-id] run-and-loaded-ids-gen]
                  (or (and (some? run-scenario-id) (= run-scenario-id loaded-id))
                      (= (if (superseded-run? run-scenario-id loaded-id)
                           []
                           [refresh-command])
                         (solved-run-commands "/portfolio/optimize/draft"
                                              run-scenario-id
                                              loaded-id)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
