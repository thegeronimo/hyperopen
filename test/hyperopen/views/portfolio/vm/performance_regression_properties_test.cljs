(ns hyperopen.views.portfolio.vm.performance-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.application.metrics-bridge :as vm-metrics-bridge]
            [hyperopen.portfolio.metrics :as portfolio-metrics]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.performance-metrics-view :as performance-metrics-view]
            [hyperopen.views.portfolio.vm.performance :as vm-performance]))

(def ^:private range-gen
  (gen/elements [:day :week :month :three-month :six-month :one-year :two-year :all-time]))

(def ^:private coins-gen
  (gen/vector (gen/elements ["BTC" "ETH" "SOL"]) 0 3))

(def ^:private scope-gen
  (gen/elements [:all :perps :vaults]))

(def ^:private version-gen
  (gen/choose 0 1000))

(def ^:private question-gen
  (gen/hash-map :range range-gen
                :coins coins-gen
                :scope scope-gen))

(def ^:private versions-gen
  (gen/hash-map :strategy version-gen
                :benchmark version-gen))

(defn- signature
  [{:keys [range coins scope]} {:keys [strategy benchmark]}]
  (assoc (vm-metrics-bridge/metrics-request-signature
          range coins strategy (zipmap coins (repeat benchmark)))
         :summary-scope scope))

(defn- stale-flag
  [current-question current-versions applied-question applied-versions]
  (let [coins (:coins current-question)
        applied (signature applied-question applied-versions)
        state {:portfolio-ui {:summary-scope (:scope current-question)
                              :metrics-loading? false
                              :metrics-result {:portfolio-values {}}
                              :metrics-result-signature applied}}
        context {:strategy-cumulative-rows [[1 0] [2 1]]
                 :benchmark-cumulative-rows-by-coin (zipmap coins (repeat [[1 0] [2 1]]))
                 :strategy-source-version (:strategy current-versions)
                 :benchmark-source-version-map (zipmap coins (repeat (:benchmark current-versions)))}
        selector {:selected-coins coins
                  :label-by-coin {}}]
    (binding [vm-performance/*metrics-worker* (delay #js {:postMessage (fn [_] nil)})
              vm-performance/*last-metrics-request* (atom nil)
              vm-performance/*build-metrics-request-data* (fn [& _] {})
              vm-performance/*request-metrics-computation!* (fn [& _] nil)]
      (with-redefs [portfolio-metrics/metric-rows (fn [_] [])]
        (:stale? (vm-performance/performance-metrics-model
                  state (:range current-question) selector context))))))

(deftest stale-flag-is-true-iff-the-question-differs-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [current question-gen
                               applied question-gen
                               current-versions versions-gen
                               applied-versions versions-gen]
                  (= (not= current applied)
                     (stale-flag current current-versions applied applied-versions))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest stale-flag-ignores-data-version-counters-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [question question-gen
                               current-versions versions-gen
                               applied-versions versions-gen]
                  (false? (stale-flag question current-versions question applied-versions))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private card-input-gen
  (gen/let [stale? gen/boolean
            loading? gen/boolean
            scope-selector? gen/boolean
            range-value (gen/elements [:month :one-year :two-year :all-time])
            open? gen/boolean]
    {:stale? stale?
     :input (cond-> {:loading? loading?
                     :stale? stale?
                     :benchmark-selected? false
                     :groups []
                     :time-range-selector {:value range-value
                                           :label (name range-value)
                                           :open? open?
                                           :options [{:value range-value :label (name range-value)}]}}
              scope-selector? (assoc :scope-selector {:value :all
                                                      :options [{:value :all :label "All"}
                                                                {:value :perps :label "Perps"}]}))}))

(defn- toolbar-spinner-nodes
  [view]
  (hiccup/find-all-nodes view #(contains? (hiccup/node-class-set %) "ho-spinner-sm")))

(defn- stale-badge-nodes
  [view]
  (hiccup/find-all-nodes view #(= "portfolio-performance-metrics-stale-badge"
                                  (get-in % [1 :data-role]))))

(defn- reserves-space-while-hidden?
  [stale? node]
  (let [classes (hiccup/node-class-set node)]
    (and (not (contains? classes "hidden"))
         (= (not stale?) (contains? classes "invisible")))))

(deftest stale-badge-and-spinner-keep-their-space-when-not-stale-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [stale? input]} card-input-gen]
                  (let [view (performance-metrics-view/performance-metrics-card input)
                        spinners (toolbar-spinner-nodes view)
                        badges (stale-badge-nodes view)]
                    (and (= 1 (count spinners))
                         (= 1 (count badges))
                         (every? #(reserves-space-while-hidden? stale? %) (concat spinners badges))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
