(ns hyperopen.views.portfolio.optimize.scenario-detail-view-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.view-model :as optimizer-view-model]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.portfolio.routes :as portfolio-routes]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.scenario-detail-view :as scenario-detail-view]))

(def ^:private scenario-state
  {:router {:path "/portfolio/optimize/draft"}
   :portfolio {:optimizer
               {:active-scenario {:loaded-id "draft"
                                  :name "BTC View"
                                  :status :computed
                                  :read-only? false}
                :draft {:id "draft"
                        :name "BTC View"
                        :universe [{:instrument-id "perp:BTC"
                                    :market-type :perp
                                    :coin "BTC"}]
                        :objective {:kind :max-sharpe}
                        :return-model {:kind :historical-mean}
                        :risk-model {:kind :sample-covariance}
                        :constraints {:long-only? true
                                      :max-asset-weight 1.0}
                        :metadata {:dirty? true}}
                :runtime {:as-of-ms 2500
                          :stale-after-ms 60000}
                :last-successful-run
                (fixtures/sample-last-successful-run
                 {:computed-at-ms 2600
                  :request-signature {:seed 1}
                  :result {:status :solved
                           :as-of-ms 2600
                           :instrument-ids ["perp:BTC"]
                           :target-weights [1.0]
                           :current-weights [0.0]
                           :target-weights-by-instrument {"perp:BTC" 1.0}
                           :current-weights-by-instrument {"perp:BTC" 0.0}
                           :expected-returns-by-instrument {"perp:BTC" 0.2}
                           :expected-return 0.2
                           :volatility 1.0
                           :performance {:shrunk-sharpe 0.2}
                           :history-summary {:return-observations 2 :stale? false}
                           :return-model :historical-mean
                           :risk-model :sample-covariance
                           :diagnostics {:turnover 1.0}
                           :rebalance-preview {:status :ready
                                               :capital-usd 1000
                                               :summary {:ready-count 1 :blocked-count 0}
                                               :rows []}}})
                :run-state {:status :succeeded :run-id "run-1" :completed-at-ms 2600}}}})

(def ^:private base-model
  (optimizer-view-model/scenario-detail-model
   scenario-state
   (portfolio-routes/parse-portfolio-route "/portfolio/optimize/draft")))

(defn- roles-in
  [node]
  (set (keep #(get-in % [1 :data-role])
             (hiccup/find-all-nodes node #(some? (get-in % [1 :data-role]))))))

(deftest solved-result-output-is-retained-whatever-the-freshness-flags-property-test
  (let [result (tc/quick-check
                30
                (prop/for-all [stale? gen/boolean
                               running? gen/boolean
                               current-result? gen/boolean]
                  (let [model (assoc base-model
                                     :stale? stale?
                                     :running? running?
                                     :current-result? current-result?)
                        node (#'scenario-detail-view/recommendation-tab model)
                        roles (roles-in node)]
                    (and (= :solved (:status (:result model)))
                         (contains? roles "portfolio-optimizer-recommendation-verdict")
                         (contains? roles "portfolio-optimizer-results-surface")
                         (not (contains? roles "portfolio-optimizer-recommendation-empty"))
                         (not (contains? roles "portfolio-optimizer-recommendation-stale-blocked"))
                         (= running? (contains? roles "portfolio-optimizer-recompute-banner"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unsolved-result-never-renders-results-surface-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [status (gen/elements [nil :failed :infeasible :error])
                               stale? gen/boolean
                               running? gen/boolean
                               current-result? gen/boolean]
                  (let [model (-> base-model
                                  (assoc :stale? stale?
                                         :running? running?
                                         :current-result? current-result?)
                                  (assoc-in [:result :status] status))
                        roles (roles-in (#'scenario-detail-view/recommendation-tab model))]
                    (and (contains? roles "portfolio-optimizer-recommendation-empty")
                         (not (contains? roles "portfolio-optimizer-results-surface"))
                         (not (contains? roles "portfolio-optimizer-recommendation-stale-blocked"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
