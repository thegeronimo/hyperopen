(ns hyperopen.views.portfolio.optimize.setup-header-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.run-bridge-workflow :as run-bridge-workflow]
            [hyperopen.portfolio.optimizer.domain.exposure-policy :as exposure-policy]
            [hyperopen.portfolio.routes :as portfolio-routes]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.setup-constraint-controls :as constraint-controls]))

(def ^:private holdings-label
  "Custom · from holdings")

(def ^:private holdings-note-role
  "portfolio-optimizer-preset-holdings-constraints-note")

(def ^:private source-kind-gen
  (gen/elements [:holdings :custom nil]))

(def ^:private exact-preset-gen
  (gen/fmap (fn [preset-key]
              {:preset-key preset-key
               :constraints (exposure-policy/apply-preset {} preset-key)})
            (gen/elements exposure-policy/preset-keys)))

(def ^:private perturbed-constraints-gen
  (gen/fmap (fn [[gross-min gross-max net-min net-max cap]]
              {:preset-key nil
               :constraints (cond-> {:gross-max gross-max
                                     :net-min net-min
                                     :net-max net-max
                                     :max-asset-weight cap}
                              gross-min (assoc :gross-min gross-min))})
            (gen/tuple (gen/one-of [(gen/return nil) (gen/elements [0.5 1.0 1.76])])
                       (gen/elements [1.0 1.77 2.0 3.0 4.5])
                       (gen/elements [-1.52 -0.5 0.0 1.0 1.5])
                       (gen/elements [-1.41 0.0 1.0 1.5 2.5])
                       (gen/elements [0.6 0.75 1.0 1.52 2.0]))))

(def ^:private envelope-gen
  (gen/one-of [exact-preset-gen perturbed-constraints-gen]))

(defn- draft-for
  [source-kind constraints]
  {:constraints constraints
   :objective {:kind :minimum-variance}
   :metadata (cond-> {}
               source-kind (assoc :universe-source {:kind source-kind}))})

(defn- rendered
  [source-kind constraints]
  (constraint-controls/constraints-section (draft-for source-kind constraints) nil))

(defn- note-present?
  [node]
  (some? (hiccup/find-first-node node #(= holdings-note-role (get-in % [1 :data-role])))))

(deftest holdings-constraint-note-iff-holdings-source-and-custom-envelope-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [source-kind source-kind-gen
                               {:keys [preset-key constraints]} envelope-gen]
                  (let [node (rendered source-kind constraints)
                        expected? (and (= :holdings source-kind)
                                       (nil? preset-key))]
                    (= expected? (note-present? node)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest constraints-header-label-discloses-holdings-seeded-envelope-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [source-kind source-kind-gen
                               {:keys [preset-key constraints]} envelope-gen]
                  (let [strings (set (hiccup/collect-strings (rendered source-kind constraints)))
                        expected-label (cond
                                         preset-key (get exposure-policy/preset-labels preset-key)
                                         (= :holdings source-kind) holdings-label
                                         :else "Custom")]
                    (and (contains? strings expected-label)
                         (= (= expected-label holdings-label)
                            (contains? strings holdings-label))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private run-scenario-id-gen
  (gen/one-of [(gen/return nil)
               (gen/return "draft")
               (gen/fmap #(str "scn_" %) (gen/choose 1 99999))]))

(def ^:private setup-workspace-path-gen
  (gen/elements ["/portfolio/optimize" "/portfolio/optimize/new"]))

(defn- running-state
  [router-path run-id run-scenario-id]
  {:router {:path router-path}
   :portfolio {:optimizer {:draft {}
                           :run-state {:status :running
                                       :run-id run-id
                                       :scenario-id run-scenario-id
                                       :request-signature {:scenario-id run-scenario-id}
                                       :started-at-ms 100
                                       :error nil}
                           :optimization-progress {:run-id run-id
                                                   :status :running
                                                   :steps []}}}})

(deftest solved-run-from-setup-workspace-reveals-results-on-draft-alias-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [router-path setup-workspace-path-gen
                               run-scenario-id run-scenario-id-gen
                               message-type (gen/elements ["optimizer-result" :optimizer-result])]
                  (let [{:keys [commands]} (run-bridge-workflow/handle-worker-message
                                            {:state (running-state router-path "run-1" run-scenario-id)
                                             :message {:id "run-1"
                                                       :type message-type
                                                       :payload {:status :solved
                                                                 :target-weights [1]}}
                                             :computed-at-ms 200})
                        reveals (filter #(= :optimizer.workflow/reveal-results (:command/type %))
                                        commands)
                        revealed-route (portfolio-routes/parse-portfolio-route
                                        (:path (first reveals)))]
                    (and (= 1 (count reveals))
                         (= :optimize-scenario (:kind revealed-route))
                         (= "draft" (:scenario-id revealed-route))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
