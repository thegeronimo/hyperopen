(ns hyperopen.portfolio.optimizer.application.view-model.scenario-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.portfolio.optimizer.actions.common :as action-common]
            [hyperopen.portfolio.optimizer.actions.draft :as draft-actions]
            [hyperopen.portfolio.optimizer.application.return-views :as return-views]
            [hyperopen.portfolio.optimizer.application.run-bridge-workflow :as run-bridge]
            [hyperopen.portfolio.optimizer.application.view-library :as view-library]
            [hyperopen.portfolio.optimizer.application.view-model.scenario :as scenario]
            [hyperopen.portfolio.optimizer.application.view-model.workspace :as workspace]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.view-model :as optimizer-view-model]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.scenario-detail-view :as scenario-detail-view]
            [hyperopen.views.portfolio.optimize.workspace-view :as workspace-view]))

(def ^:private id-gen
  (gen/elements ["draft-current" "scn_X" "scn_A" "scn_B" "draft-x" "scn-1"]))

(def ^:private run-gen
  (gen/elements [{:result {:status :solved}}
                 {:result {:status :solved} :scenario-id "scn_X"}
                 {:result {:status :infeasible}}]))

(def ^:private status-gen
  (gen/elements [nil :draft :saved :dirty :archived]))

(def ^:private name-gen
  (gen/elements [nil "My Draft" "Core Basket"]))

(def ^:private universe-gen
  (gen/vector (gen/elements [{:instrument-id "perp:BTC"}
                             {:instrument-id "perp:ETH"}
                             {:instrument-id "perp:SOL"}])
              0 3))

(def ^:private pending-gen
  (gen/elements [nil :loading :idle]))

(defn- build-state
  [{:keys [loaded-id draft-id status run draft-name universe pending-for pending]}]
  (cond-> {}
    true (assoc-in contracts/active-scenario-loaded-id-path loaded-id)
    true (assoc-in contracts/draft-id-path draft-id)
    true (assoc-in (conj contracts/draft-path :status) status)
    true (assoc-in contracts/draft-name-path draft-name)
    true (assoc-in contracts/last-successful-run-path run)
    true (assoc-in contracts/draft-universe-path
                   (or universe [{:instrument-id "perp:BTC"}]))
    pending (assoc-in contracts/scenario-load-state-path
                      {:scenario-id pending-for :status pending})))

(def ^:private draft-id-gen
  (gen/elements ["draft-current" "scn_X" "draft-x" "scn-1"]))

(def ^:private foreign-loaded-id-gen
  (gen/elements ["scn_A" "scn_B"]))

(def ^:private labelled-state-gen
  (gen/let [draft-id draft-id-gen
            loaded-pick (gen/elements [:nil :draft-id :other :draft-alias])
            other foreign-loaded-id-gen
            status status-gen
            run (gen/one-of [(gen/return nil) run-gen])
            draft-name name-gen
            universe universe-gen
            pending pending-gen
            pending-for (gen/elements ["draft" "scn_A" "scn_B"])]
    (let [loaded-id (case loaded-pick
                      :nil nil
                      :draft-id draft-id
                      :other other
                      :draft-alias "draft")]
      {:state (build-state
               {:loaded-id loaded-id
                :draft-id draft-id
                :status status
                :run run
                :draft-name draft-name
                :universe universe
                :pending pending
                :pending-for pending-for})
       :loaded-pick loaded-pick
       :loaded-id loaded-id
       :run? (some? run)
       :pending pending
       :pending-for pending-for})))

(def ^:private state-gen
  (gen/let [draft-id id-gen
            loaded-pick (gen/elements [:nil :draft-id :other :draft-alias])
            other id-gen
            status status-gen
            run (gen/one-of [(gen/return nil) run-gen])
            draft-name name-gen
            universe universe-gen
            pending pending-gen
            pending-for (gen/elements ["draft" "scn_A" "scn_B"])]
    (build-state
     {:loaded-id (case loaded-pick
                   :nil nil
                   :draft-id draft-id
                   :other other
                   :draft-alias "draft")
      :draft-id draft-id
      :status status
      :run run
      :draft-name draft-name
      :universe universe
      :pending pending
      :pending-for pending-for})))

(def ^:private route-id-gen
  (gen/elements ["draft" "draft" "scn_A" "scn_B" "scn_X" "draft-current"]))

(def ^:private retained-draft-state-gen
  (gen/let [draft-id id-gen
            same-id? gen/boolean
            status status-gen
            run (gen/elements [{:result {:status :solved}}
                               {:result {:status :solved} :scenario-id "scn_X"}])
            draft-name name-gen
            pending pending-gen]
    {:state (build-state {:loaded-id (when same-id? draft-id)
                          :draft-id draft-id
                          :status status
                          :run run
                          :draft-name draft-name
                          :pending pending
                          :pending-for "draft"})
     :draft-name draft-name}))

(deftest retained-run-on-draft-alias-is-never-masked-for-any-draft-status-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state]} retained-draft-state-gen]
                  (and (false? (scenario/route-mismatched? state "draft"))
                       (false? (scenario/route-loading? state "draft"))
                       (= state (scenario/scenario-scoped-state state "draft")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest retained-run-survives-into-detail-model-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [state]} retained-draft-state-gen]
                  (let [model (scenario/scenario-detail-model state {:scenario-id "draft"})]
                    (and (false? (:loading? model))
                         (some? (:last-successful-run model))
                         (= (get-in state contracts/draft-universe-path)
                            (get-in model (into [:state] contracts/draft-universe-path)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unsaved-draft-name-falls-back-when-run-retained-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state draft-name]} retained-draft-state-gen]
                  (= (or draft-name "Unsaved Optimization")
                     (scenario/scenario-name state "draft"))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest retained-run-masks-every-non-draft-route-when-nothing-loaded-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state]} retained-draft-state-gen
                               route-id (gen/elements ["scn_A" "scn_B" "scn_other"])]
                  (let [unloaded (assoc-in state contracts/active-scenario-loaded-id-path nil)]
                    (and (true? (scenario/route-mismatched? unloaded route-id))
                         (true? (scenario/route-loading? unloaded route-id))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- expected-route-mismatch
  [{:keys [loaded-pick loaded-id run? pending pending-for]} route-id]
  (cond
    (and (= "draft" route-id) run? (contains? #{:nil :draft-id} loaded-pick)) false
    (= :nil loaded-pick) (or run? (and (= :loading pending) (= pending-for route-id)))
    :else (not= loaded-id route-id)))

(deftest route-mismatch-agrees-with-loaded-id-outside-retained-draft-alias-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [labelled labelled-state-gen
                               route-id route-id-gen]
                  (= (boolean (expected-route-mismatch labelled route-id))
                     (scenario/route-mismatched? (:state labelled) route-id))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest draft-alias-never-reports-loading-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state state-gen]
                  (false? (scenario/route-loading? state "draft"))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest loading-implies-route-is-not-the-draft-alias-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state state-gen
                               route-id route-id-gen]
                  (let [model (scenario/scenario-detail-model state {:scenario-id route-id})]
                    (or (not (:loading? model))
                        (not= "draft" route-id)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest masked-draft-alias-scopes-to-idle-writable-shell-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state state-gen]
                  (let [scoped (scenario/scenario-scoped-state state "draft")
                        active (get-in scoped contracts/active-scenario-path)]
                    (or (not (scenario/route-mismatched? state "draft"))
                        (and (not= :loading (:status active))
                             (false? (:read-only? active))
                             (nil? (:loaded-id active)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest masked-real-scenario-scopes-to-loading-read-only-shell-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state state-gen
                               route-id (gen/elements ["scn_A" "scn_B" "scn_X"])]
                  (let [scoped (scenario/scenario-scoped-state state route-id)
                        active (get-in scoped contracts/active-scenario-path)]
                    (if (scenario/route-mismatched? state route-id)
                      (and (= :loading (:status active))
                           (true? (:read-only? active))
                           (nil? (get-in scoped contracts/last-successful-run-path)))
                      (= state scoped)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest rerun-blocked-reason-tracks-real-draft-universe-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state state-gen
                               route-id route-id-gen]
                  (let [model (scenario/scenario-detail-model state {:scenario-id route-id})
                        empty-universe? (empty? (get-in state contracts/draft-universe-path))]
                    (= empty-universe? (some? (:rerun-blocked-reason model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest workspace-result-path-always-targets-draft-alias-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state state-gen]
                  (= "/portfolio/optimize/draft"
                     (:result-path (workspace/workspace-model state {:kind :optimize-new})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- solved-commands
  [{:keys [path run-scenario-id loaded-id]}]
  (let [state (-> {:router {:path path}}
                  (assoc-in contracts/active-scenario-loaded-id-path loaded-id)
                  (assoc-in (conj contracts/draft-path :metadata) {:dirty? true})
                  (assoc-in contracts/run-state-path
                            {:status :running
                             :run-id "run-1"
                             :scenario-id run-scenario-id
                             :request-signature {:seed 1}}))]
    (:commands (run-bridge/handle-worker-message
                {:state state
                 :message {:id "run-1"
                           :type "optimizer-result"
                           :payload (cond-> {:status :solved}
                                      run-scenario-id (assoc :scenario-id run-scenario-id))}
                 :computed-at-ms 400}))))

(deftest solved-run-reveal-always-targets-draft-alias-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [run-scenario-id (gen/one-of [(gen/return nil) id-gen])
                               bound? gen/boolean]
                  (let [commands (solved-commands {:path "/portfolio/optimize/new"
                                                   :run-scenario-id run-scenario-id
                                                   :loaded-id (when bound? run-scenario-id)})
                        reveals (filter #(= :optimizer.workflow/reveal-results
                                            (:command/type %))
                                        commands)]
                    (and (= 1 (count reveals))
                         (= "/portfolio/optimize/draft" (:path (first reveals)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest solved-run-on-draft-alias-route-stays-in-place-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [run-scenario-id (gen/one-of [(gen/return nil) id-gen])
                               bound? gen/boolean]
                  (let [commands (solved-commands {:path "/portfolio/optimize/draft"
                                                   :run-scenario-id run-scenario-id
                                                   :loaded-id (when bound? run-scenario-id)})]
                    (and (= 1 (count commands))
                         (not-any? #(contains? #{:optimizer.workflow/reveal-results
                                                 :optimizer.workflow/announce-run-complete}
                                               (:command/type %))
                                   commands)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private view-kind-gen
  (gen/elements [:absolute "absolute" "Absolute" :relative "relative"]))

(deftest absolute-views-are-found-whatever-their-kind-spelling-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [kind view-kind-gen
                               ret (gen/elements [0.1 0.18 -0.05])]
                  (let [view {:id "v1" :kind kind :instrument-id "perp:BTC" :return ret}
                        found (#'draft-actions/existing-absolute-view-by-instrument
                               [view] "perp:BTC")
                        upsert (view-library/view->upsert view)
                        absolute? (contains? #{:absolute "absolute" "Absolute"} kind)]
                    (and (= absolute? (some? found))
                         (= absolute? (some? upsert))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest popover-rows-show-absolute-view-returns-whatever-their-kind-spelling-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [kind view-kind-gen
                               ret (gen/elements [0.1 0.18 -0.05])
                               instrument-id (gen/elements ["perp:BTC" "perp:ETH"])]
                  (let [view {:id "v1" :kind kind :instrument-id instrument-id :return ret}
                        absolute? (contains? #{:absolute "absolute" "Absolute"} kind)
                        by-instrument (return-views/absolute-views-by-instrument [view])
                        rows (return-views/rows
                              {:universe [{:instrument-id "perp:BTC"} {:instrument-id "perp:ETH"}]
                               :views [view]
                               :implied-returns-by-instrument {"perp:BTC" 0.5 "perp:ETH" 0.5}
                               :now-ms 1000})
                        row (first (filter #(= instrument-id (:instrument-id %)) rows))]
                    (and (= absolute? (= view (get by-instrument instrument-id)))
                         (= (if absolute? :user :implied) (:source row))
                         (= (if absolute? ret 0.5) (:return row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- rerun-button
  [state route-id]
  (hiccup/find-by-data-role
   (#'scenario-detail-view/scenario-header
    (optimizer-view-model/scenario-detail-model state {:scenario-id route-id}))
   "portfolio-optimizer-scenario-rerun"))

(deftest rerun-button-is-disabled-without-click-when-real-draft-universe-is-empty-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [state state-gen
                               route-id route-id-gen]
                  (let [button (rerun-button state route-id)
                        attrs (hiccup/node-attrs button)
                        empty-universe? (empty? (get-in state contracts/draft-universe-path))]
                    (and (some? button)
                         (= empty-universe? (true? (:disabled attrs)))
                         (= empty-universe? (nil? (get-in attrs [:on :click])))
                         (= empty-universe? (string? (:title attrs)))
                         (or empty-universe?
                             (= [[:actions/run-portfolio-optimizer-from-draft]]
                                (get-in attrs [:on :click])))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private ready-universe
  [{:instrument-id "perp:BTC" :market-type :perp :coin "BTC"}])

(defn- ready-workspace-state
  [{:keys [draft-id loaded-id status]}]
  {:router {:path "/portfolio/optimize/new"}
   :portfolio {:optimizer
               {:active-scenario {:loaded-id loaded-id
                                  :status :computed
                                  :read-only? false}
                :draft (cond-> {:name "BTC View"
                                :status status
                                :universe ready-universe
                                :objective {:kind :max-sharpe}
                                :return-model {:kind :historical-mean}
                                :risk-model {:kind :sample-covariance}
                                :constraints {:long-only? true
                                              :max-asset-weight 1.0}
                                :metadata {:dirty? false}}
                         draft-id (assoc :id draft-id))
                :history-data {:candle-history-by-coin
                               {"BTC" [{:time 1000 :close "100"}
                                       {:time 2000 :close "110"}]}
                               :funding-history-by-coin {}}
                :market-cap-by-coin {}
                :runtime {:as-of-ms 2500
                          :stale-after-ms 60000}}}
   :webdata2 {:clearinghouseState
              {:marginSummary {:accountValue "1000"}
               :assetPositions []}}})

(defn- with-run
  [state run-status]
  (let [request (:request (setup-readiness/build-readiness state))]
    (assoc-in state
              contracts/last-successful-run-path
              (fixtures/sample-minimal-last-successful-run
               {:computed-at-ms 2600
                :request-signature (action-common/build-request-signature request)
                :result {:status run-status}}))))

(def ^:private workspace-case-gen
  (gen/let [draft-id (gen/elements [nil "draft" "scn_X" "draft-current"])
            loaded-pick (gen/elements [:nil :draft-id :foreign])
            status status-gen
            run-kind (gen/elements [:solved :solved :none :infeasible])]
    {:draft-id draft-id
     :loaded-id (case loaded-pick
                  :nil nil
                  :draft-id draft-id
                  :foreign "scn_A")
     :status status
     :run-kind run-kind}))

(deftest setup-view-results-button-targets-draft-alias-only-for-solved-run-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [run-kind] :as case*} workspace-case-gen]
                  (let [base (ready-workspace-state case*)
                        state (case run-kind
                                :solved (with-run base :solved)
                                :infeasible (with-run base :infeasible)
                                :none base)
                        view (workspace-view/workspace-view state {:kind :optimize-new})
                        results-button (hiccup/find-by-data-role
                                        view "portfolio-optimizer-view-results")
                        rebalance-button (hiccup/find-by-data-role
                                          view "portfolio-optimizer-view-rebalance")
                        sidebar-click (fn [role]
                                        (get-in (hiccup/node-attrs
                                                 (hiccup/find-by-data-role view role))
                                                [:on :click]))
                        sidebar-results-click (sidebar-click
                                               "portfolio-optimizer-results-link")
                        sidebar-rebalance-click (sidebar-click
                                                 "portfolio-optimizer-rebalance-link")
                        draft-navigate [:actions/navigate "/portfolio/optimize/draft"]]
                    (case run-kind
                      :solved (and (= draft-navigate
                                      (first (get-in results-button [1 :on :click])))
                                   (= draft-navigate
                                      (first (get-in rebalance-button [1 :on :click])))
                                   (= [draft-navigate] sidebar-results-click)
                                   (= [draft-navigate
                                       [:actions/open-portfolio-optimizer-execution]]
                                      sidebar-rebalance-click))
                      :infeasible (and (nil? results-button)
                                       (nil? rebalance-button))
                      :none (and (nil? results-button)
                                 (nil? rebalance-button)
                                 (nil? sidebar-results-click)
                                 (nil? sidebar-rebalance-click))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
