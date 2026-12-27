(ns hyperopen.portfolio.optimizer.application.view-model.workspace-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.view-model :as view-model]
            [hyperopen.portfolio.optimizer.application.view-model.workspace :as workspace]
            [hyperopen.portfolio.optimizer.arrived-holdings :as arrived-holdings]
            [hyperopen.portfolio.optimizer.defaults :as optimizer-defaults]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.setup-actions :as setup-actions]
            [hyperopen.views.portfolio.optimize.setup-context :as setup-context]
            [hyperopen.views.portfolio.optimize.setup-universe :as setup-universe]))

(def ^:private wallet-address
  "0x162cc7c861ebd0c06b3d72319201150482518185")

(def ^:private spectated-address
  "0x2222222222222222222222222222222222222222")

(def ^:private scenario-gen
  (gen/hash-map :route-kind (gen/elements [:optimize-new :optimize-scenario :optimize-index])
                :draft (gen/elements [:absent :default :custom-source])
                :account (gen/elements [:none :wallet :spectate])
                :missing-parts (gen/vector (gen/elements arrived-holdings/awaited-parts) 0 3)))

(defn- route-for
  [route-kind]
  (case route-kind
    :optimize-new {:kind :optimize-new}
    :optimize-scenario {:kind :optimize-scenario :scenario-id "scn_x"}
    :optimize-index {:kind :optimize-index}))

(defn- scenario-state
  [{:keys [draft account missing-parts]}]
  (cond-> (reduce arrived-holdings/without-part
                  (arrived-holdings/with-arrived-holdings
                   {:router {:path "/portfolio/optimize/new"}})
                  missing-parts)
    (= :wallet account)
    (assoc :wallet {:address wallet-address})

    (= :spectate account)
    (assoc :account-context {:spectate-mode {:active? true
                                             :address spectated-address}})

    (= :default draft)
    (assoc-in [:portfolio :optimizer :draft] (optimizer-defaults/default-draft))

    (= :custom-source draft)
    (assoc-in [:portfolio :optimizer :draft]
              (assoc-in (optimizer-defaults/default-draft)
                        [:metadata :universe-source]
                        {:kind :custom :omitted []}))))

(defn- expected-waiting-on-holdings?
  [{:keys [route-kind draft account missing-parts]}]
  (and (= :optimize-new route-kind)
       (contains? #{:absent :default} draft)
       (not= :none account)
       (boolean (seq missing-parts))))

(defn- expected-held-up-load?
  "True when a load of the holdings into a draft with changes has to wait for
   the value of the account."
  [{:keys [draft account missing-parts]}]
  (and (= :custom-source draft)
       (not= :none account)
       (boolean (some #{:account-type :spot-balances :base-perps} missing-parts))))

(deftest empty-universe-reason-is-holdings-loading-exactly-while-the-seed-waits-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [scenario scenario-gen]
                  (let [state (scenario-state scenario)
                        route (route-for (:route-kind scenario))
                        waiting? (expected-waiting-on-holdings? scenario)
                        model (view-model/workspace-model state route)]
                    (and (= waiting?
                            (workspace/holdings-loading? state route (:draft model)))
                         (= (if waiting? :holdings-loading :missing-universe)
                            (get-in model [:readiness :reason]))
                         (false? (:run-triggerable? model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest blocked-empty-universe-never-reads-as-ready-or-generic-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [scenario scenario-gen]
                  (let [model (view-model/workspace-model (scenario-state scenario)
                                                          (route-for (:route-kind scenario)))
                        readiness (:readiness model)
                        panel (view-model/readiness-panel-model readiness {})]
                    (and (not (:runnable? readiness))
                         (not= "Optimizer inputs are ready to run." (:copy panel))
                         (not= "Optimizer inputs are not ready to run."
                               (setup-readiness/readiness-error-message readiness))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- strings-of
  [node]
  (set (hiccup/collect-strings node)))

(defn- setup-surfaces
  [model]
  (let [readiness (:readiness model)
        bottom-actions (setup-actions/setup-bottom-actions model)
        universe (setup-universe/universe-section (:state model)
                                                  (:draft model)
                                                  {:readiness readiness})
        rail (setup-context/context-rail model)
        use-current (hiccup/find-by-data-role universe
                                              "portfolio-optimizer-universe-use-current")]
    {:status (setup-actions/run-status {:run-triggerable? (:run-triggerable? model)
                                        :running? (:running? model)
                                        :readiness readiness
                                        :asset-count (count (:universe (:draft model)))})
     :run-button (strings-of (hiccup/find-by-data-role bottom-actions
                                                       "portfolio-optimizer-run-draft"))
     :universe-panel (hiccup/node-attrs (hiccup/find-by-data-role universe
                                                                  "portfolio-optimizer-universe-panel"))
     :universe-loading-block (hiccup/find-by-data-role universe
                                                       "portfolio-optimizer-universe-holdings-loading")
     :universe-strings (strings-of universe)
     :universe-count (count (:universe (:draft model)))
     :use-current-attrs (hiccup/node-attrs use-current)
     :use-current-strings (strings-of use-current)
     :summary-card (strings-of (hiccup/find-by-data-role rail
                                                         "portfolio-optimizer-setup-summary-card"))
     :rail (strings-of rail)}))

(def ^:private holdings-wait-copy
  "Waiting for your holdings snapshot — the universe fills itself when account data arrives.")

(def ^:private held-up-copy
  "Available once your account has loaded")

(deftest every-setup-surface-names-the-holdings-wait-exactly-while-it-lasts-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [scenario scenario-gen]
                  (let [waiting? (expected-waiting-on-holdings? scenario)
                        held-up? (expected-held-up-load? scenario)
                        model (view-model/workspace-model (scenario-state scenario)
                                                          (route-for (:route-kind scenario)))
                        {:keys [status run-button universe-panel universe-loading-block
                                universe-strings universe-count use-current-attrs
                                use-current-strings summary-card rail]} (setup-surfaces model)]
                    (and (= waiting? (= {:ready? false :tone :busy :label "Loading holdings"} status))
                         (= waiting? (contains? run-button "Loading holdings…"))
                         (= waiting? (= "true" (:data-holdings-loading universe-panel)))
                         (= waiting? (some? universe-loading-block))
                         (= waiting? (contains? universe-strings "loading…"))
                         (= (not waiting?)
                            (contains? universe-strings (str universe-count " included")))
                         (= waiting? (= "true" (:data-active use-current-attrs)))
                         (= waiting? (contains? use-current-strings "My holdings"))
                         (= (not waiting?) (contains? use-current-strings "Load my holdings"))
                         (= held-up? (:disabled use-current-attrs))
                         (= held-up? (contains? use-current-strings held-up-copy))
                         (= (when held-up? held-up-copy) (:title use-current-attrs))
                         (= waiting? (contains? use-current-strings
                                                "Refresh the universe from your current holdings"))
                         (= waiting? (contains? summary-card "Loading holdings…"))
                         (= waiting? (contains? rail holdings-wait-copy))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
