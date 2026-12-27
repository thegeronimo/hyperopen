(ns hyperopen.portfolio.optimizer.actions.run-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.surface-service :as surface-service]
            [hyperopen.portfolio.optimizer.actions.common :as action-common]
            [hyperopen.portfolio.optimizer.actions.run :as run-actions]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.system :as app-system]
            [hyperopen.views.portfolio.optimize.scenario-detail-view :as scenario-detail-view]
            [nexus.registry :as nxr]))

(def ^:private full-market-fetch-effect
  [:effects/fetch-asset-selector-markets {:phase :full}])

(def ^:private scenario-id-gen
  (gen/such-that #(not= "new" %)
                 (gen/fmap str/join (gen/vector (gen/elements (vec "abcdef0123-_")) 1 10))
                 100))

(def ^:private path-suffix-gen
  (gen/elements ["" "/" "?tab=results" "/?x=1" "#top"]))

(def ^:private optimizer-path-gen
  (gen/fmap (fn [[base suffix]] {:path (str base suffix) :optimizer? true})
            (gen/tuple (gen/one-of [(gen/elements ["/portfolio/optimize" "/portfolio/optimize/new"])
                                    (gen/fmap #(str "/portfolio/optimize/" %) scenario-id-gen)
                                    (gen/fmap #(str "/portfolio/optimize/" % "/tear-sheet")
                                              scenario-id-gen)])
                       path-suffix-gen)))

(def ^:private other-portfolio-path-gen
  (gen/fmap (fn [[base suffix]] {:path (str base suffix) :optimizer? false :portfolio? true})
            (gen/tuple (gen/elements ["/portfolio"
                                      "/portfolio/trader/0x1111111111111111111111111111111111111111"
                                      "/portfolio/history"])
                       path-suffix-gen)))

(def ^:private non-portfolio-path-gen
  (gen/fmap (fn [path] {:path path :optimizer? false :portfolio? false})
            (gen/elements ["/trade" "/trade/BTC" "/vaults" "/staking" "/optimize"])))

(def ^:private route-gen
  (gen/one-of [optimizer-path-gen other-portfolio-path-gen non-portfolio-path-gen]))

(def ^:private selector-phase-gen
  (gen/one-of [(gen/elements [nil :bootstrap :full :idle])
               gen/keyword]))

(defn- route-state
  [phase]
  (cond-> {:vaults {:merged-index-rows [{:vault-address "0xabc"}]}}
    (some? phase) (assoc :asset-selector {:phase phase})))

(deftest optimizer-routes-hydrate-full-markets-exactly-when-not-yet-full-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [path optimizer?]} route-gen
                               phase selector-phase-gen]
                  (let [effects (run-actions/load-portfolio-optimizer-route (route-state phase) path)
                        fetches (filter #(= :effects/fetch-asset-selector-markets (first %)) effects)
                        expected (if (and optimizer? (not= :full phase))
                                   [full-market-fetch-effect]
                                   [])]
                    (= expected (vec fetches)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private account-info-tab-cases
  [[nil true]
   [:performance-metrics true]
   [:performance true]
   ["performanceMetrics" true]
   [:not-a-real-tab true]
   [:balances false]
   [:positions false]
   [:openorders false]
   [:monte-carlo false]
   [:vaults false]])

(deftest performance-metrics-surface-is-never-active-on-optimizer-routes-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [path optimizer? portfolio?]} route-gen
                               [tab performance-tab?] (gen/elements account-info-tab-cases)]
                  (let [state {:router {:path path}
                               :portfolio-ui {:account-info-tab tab}}]
                    (= (boolean (and portfolio? (not optimizer?) performance-tab?))
                       (surface-service/portfolio-performance-metrics-route? state)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- candles
  [closes]
  (mapv (fn [idx close] {:time (* 1000 (inc idx)) :close (str close)})
        (range)
        closes))

(def ^:private history-by-coin
  {"BTC" (candles [100 110 104 115 112])
   "ETH" (candles [50 49 53 52 56])})

(defn- base-state
  [{:keys [coins return-model max-asset-weight as-of-ms]}]
  {:portfolio
   {:optimizer
    {:draft {:id "draft-current"
             :universe (mapv (fn [coin] {:instrument-id (str "perp:" coin)
                                         :market-type :perp
                                         :coin coin})
                             coins)
             :objective {:kind :max-sharpe}
             :return-model return-model
             :risk-model {:kind :sample-covariance}
             :constraints {:long-only? true
                           :max-asset-weight max-asset-weight}
             :metadata {:dirty? false}}
     :history-data {:candle-history-by-coin (select-keys history-by-coin coins)
                    :funding-history-by-coin {}}
     :market-cap-by-coin {}
     :runtime {:as-of-ms as-of-ms
               :stale-after-ms 60000}}}
   :webdata2 {:clearinghouseState
              {:marginSummary {:accountValue "1000"}
               :assetPositions []}}})

(defn- solved-run-for
  [state status]
  (let [request (:request (setup-readiness/build-readiness state))]
    {:request-signature (action-common/build-request-signature request)
     :computed-at-ms 2500
     :result {:status status}}))

(def ^:private scenario-gen
  (gen/hash-map :coins (gen/elements [[] ["BTC"] ["ETH"] ["BTC" "ETH"]])
                :return-model (gen/elements [{:kind :historical-mean}
                                             {:kind :black-litterman :views []}])
                :max-asset-weight (gen/elements [0.6 1.0])
                :as-of-ms (gen/choose 6000 600000)
                :later-as-of-ms (gen/choose 6000 600000)
                :last-run (gen/elements [:none :solved-current :solved-other :failed-current])
                :dirty? gen/boolean
                :running (gen/elements [:none :none :run-state :progress])
                :prior-guard (gen/elements [:none :none :unrelated])))

(defn- scenario-state
  [{:keys [max-asset-weight last-run dirty? running prior-guard] :as scenario}]
  (let [state (base-state scenario)
        other-state (base-state (assoc scenario :max-asset-weight (- 1.6 max-asset-weight)))]
    (cond-> state
      (= :solved-current last-run)
      (assoc-in contracts/last-successful-run-path (solved-run-for state :solved))

      (= :solved-other last-run)
      (assoc-in contracts/last-successful-run-path (solved-run-for other-state :solved))

      (= :failed-current last-run)
      (assoc-in contracts/last-successful-run-path (solved-run-for state :infeasible))

      dirty?
      (assoc-in [:portfolio :optimizer :draft :metadata :dirty?] true)

      (= :run-state running)
      (assoc-in contracts/run-state-status-path :running)

      (= :progress running)
      (assoc-in contracts/optimization-progress-status-path :running)

      (= :unrelated prior-guard)
      (assoc-in contracts/ui-stale-auto-recompute-path
                {:request-signature {:scenario-id "elsewhere"}
                 :input-signature {:universe ["perp:SOL"]}
                 :scenario-id "elsewhere"}))))

(defn- expect-auto-recompute?
  [{:keys [coins last-run dirty? running]}]
  (and (seq coins)
       (= :none running)
       (contains? #{:solved-current :solved-other} last-run)
       (or dirty? (= :solved-other last-run))))

(defn- apply-save-effects
  [state effects]
  (reduce (fn [acc [effect-id path value]]
            (if (= :effects/save effect-id)
              (assoc-in acc path value)
              acc))
          state
          effects))

(deftest stale-solved-scenarios-auto-recompute-once-and-never-while-running-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario scenario-gen]
                  (let [state (scenario-state scenario)
                        effects (run-actions/auto-recompute-stale-portfolio-optimizer-scenario state)
                        fired? (boolean (seq effects))
                        rerender-state (-> (apply-save-effects state effects)
                                           (assoc-in contracts/runtime-as-of-ms-path
                                                     (:later-as-of-ms scenario)))]
                    (and (= (boolean (expect-auto-recompute? scenario)) fired?)
                         (if fired?
                           (and (= 2 (count effects))
                                (= [:effects/save contracts/ui-stale-auto-recompute-path]
                                   (subvec (first effects) 0 2))
                                (= [:effects/run-portfolio-optimizer-pipeline] (second effects))
                                (= []
                                   (run-actions/auto-recompute-stale-portfolio-optimizer-scenario
                                    rerender-state)))
                           (= [] effects))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private auto-recompute-action
  [:actions/auto-recompute-stale-portfolio-optimizer-scenario])

(defn- render-loop-outcome
  [scenario show-banner? render-count]
  (let [state-atom (atom (scenario-state scenario))
        dispatched (atom [])
        pipeline-runs (atom 0)
        banner (#'scenario-detail-view/stale-banner show-banner? false)
        on-render (get-in banner [1 :replicant/on-render])]
    (with-redefs [app-system/store state-atom
                  nxr/dispatch (fn [_store _event actions]
                                 (doseq [action actions]
                                   (swap! dispatched conj action)
                                   (when (= auto-recompute-action action)
                                     (let [effects (run-actions/auto-recompute-stale-portfolio-optimizer-scenario
                                                    @state-atom)]
                                       (swap! state-atom apply-save-effects effects)
                                       (swap! pipeline-runs + (count (filter #{[:effects/run-portfolio-optimizer-pipeline]}
                                                                             effects)))))))]
      (when on-render
        (dotimes [_ render-count]
          (on-render {:replicant/node nil}))))
    {:banner banner
     :dispatched @dispatched
     :pipeline-runs @pipeline-runs}))

(deftest stale-banner-renders-trigger-at-most-one-background-recompute-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [scenario scenario-gen
                               show-banner? gen/boolean
                               render-count (gen/choose 1 5)]
                  (let [{:keys [banner dispatched pipeline-runs]}
                        (render-loop-outcome scenario show-banner? render-count)]
                    (if show-banner?
                      (and (some? banner)
                           (= (repeat render-count auto-recompute-action) dispatched)
                           (= (if (expect-auto-recompute? scenario) 1 0) pipeline-runs))
                      (and (nil? banner)
                           (empty? dispatched)
                           (zero? pipeline-runs))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
