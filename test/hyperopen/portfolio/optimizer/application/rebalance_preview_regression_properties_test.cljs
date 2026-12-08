(ns hyperopen.portfolio.optimizer.application.rebalance-preview-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.portfolio.optimizer.actions.execution :as execution-actions]
            [hyperopen.portfolio.optimizer.application.rebalance-preview :as rebalance-preview]
            [hyperopen.portfolio.optimizer.application.view-model.scenario :as scenario-vm]
            [hyperopen.portfolio.optimizer.application.view-model.workspace :as workspace-vm]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.scenario-detail-view]))

(def ^:private pool-ids
  ["perp:BTC" "perp:ETH" "perp:SOL" "perp:ARB"])

(defn- coin-of
  [instrument-id]
  (subs instrument-id 5))

(def ^:private weight-gen
  (gen/fmap #(/ % 100) (gen/choose -100 100)))

(def ^:private nonempty-subset-gen
  (gen/fmap (fn [[ids first-id]]
              (vec (distinct (cons first-id ids))))
            (gen/tuple (gen/vector (gen/elements pool-ids) 0 3)
                       (gen/elements pool-ids))))

(def ^:private subset-gen
  (gen/fmap #(vec (distinct %)) (gen/vector (gen/elements pool-ids) 0 4)))

(defn- request-for
  [nav current-ids current-weights prices-by-id]
  {:current-portfolio
   {:capital {:nav-usdc nav}
    :by-instrument (into {}
                         (map (fn [id weight]
                                [id {:instrument-id id
                                     :weight weight
                                     :mark-price (get prices-by-id id)
                                     :close (get prices-by-id id)}])
                              current-ids
                              current-weights))}
   :universe (mapv (fn [id]
                     {:instrument-id id
                      :instrument-type :perp
                      :coin (coin-of id)})
                   pool-ids)
   :history {:price-series-by-instrument
             (into {} (map (fn [id] [id [{:close (get prices-by-id id)}]])) pool-ids)}
   :execution-assumptions {:fee-mode :taker
                           :default-fee-bps 4.5
                           :fallback-slippage-bps 25}})

(defn- solved-result-for
  [target-ids target-weights]
  {:status :solved
   :instrument-ids target-ids
   :target-weights target-weights})

(defn- row-ids
  [result]
  (set (map :instrument-id (get-in result [:rebalance-preview :rows]))))

(def ^:private draft-case-gen
  (gen/let [target-ids nonempty-subset-gen
            target-weights (gen/vector weight-gen (count target-ids))
            result-current-weights (gen/vector weight-gen (count target-ids))
            current-ids subset-gen
            current-weights (gen/vector weight-gen (count current-ids))
            prices (gen/vector (gen/choose 1 5000) (count pool-ids))
            nav (gen/choose 100 1000000)]
    (let [prices-by-id (zipmap pool-ids prices)]
      {:target-ids target-ids
       :target-weights target-weights
       :result-current-weights result-current-weights
       :current-ids current-ids
       :current-weights current-weights
       :nav nav
       :prices-by-id prices-by-id
       :request (request-for nav current-ids current-weights prices-by-id)})))

(defn- close-to?
  [expected actual]
  (and (number? actual)
       (<= (js/Math.abs (- expected actual))
           (* 1e-9 (max 1 (js/Math.abs expected))))))

(defn- row-matches-generated-inputs?
  [{:keys [nav prices-by-id target-by-id current-by-id]} row]
  (let [id (:instrument-id row)
        current-weight (get current-by-id id 0)]
    (and (= current-weight (:current-weight row))
         (= (get prices-by-id id) (:price row))
         (if (contains? target-by-id id)
           (let [target-weight (get target-by-id id)]
             (and (= target-weight (:target-weight row))
                  (close-to? (- target-weight current-weight) (:delta-weight row))
                  (close-to? (* nav (- target-weight current-weight))
                             (:delta-notional-usd row))))
           (and (nil? (:target-weight row))
                (= :excluded (:status row))
                (= 0 (:delta-notional-usd row)))))))

(deftest derived-preview-rows-carry-generated-nav-weights-and-prices-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [target-ids target-weights result-current-weights
                                       current-ids current-weights nav prices-by-id request]}
                               draft-case-gen
                               result-carries-current-weights? gen/boolean]
                  (let [solved (cond-> (solved-result-for target-ids target-weights)
                                 result-carries-current-weights?
                                 (assoc :current-weights result-current-weights))
                        preview (:rebalance-preview
                                 (rebalance-preview/result-with-rebalance-preview request solved))
                        expected {:nav nav
                                  :prices-by-id prices-by-id
                                  :target-by-id (zipmap target-ids target-weights)
                                  :current-by-id (merge
                                                  (when result-carries-current-weights?
                                                    (zipmap target-ids result-current-weights))
                                                  (zipmap current-ids current-weights))}]
                    (and (= nav (:capital-usd preview))
                         (= (count (distinct (concat target-ids current-ids)))
                            (count (:rows preview)))
                         (every? #(row-matches-generated-inputs? expected %)
                                 (:rows preview))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest solved-draft-result-without-preview-gets-a-preview-over-target-and-current-ids-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [target-ids target-weights current-ids request]} draft-case-gen]
                  (let [solved (solved-result-for target-ids target-weights)
                        derived (rebalance-preview/result-with-rebalance-preview request solved)]
                    (and (map? (:rebalance-preview derived))
                         (= (set (concat target-ids current-ids))
                            (row-ids derived))
                         (= (dissoc derived :rebalance-preview) solved)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest rebalance-preview-derivation-is-idempotent-and-respects-existing-previews-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [target-ids target-weights request]} draft-case-gen]
                  (let [solved (solved-result-for target-ids target-weights)
                        once (rebalance-preview/result-with-rebalance-preview request solved)
                        twice (rebalance-preview/result-with-rebalance-preview request once)
                        existing (assoc solved :rebalance-preview {:status :ready :rows []})]
                    (and (= once twice)
                         (= existing
                            (rebalance-preview/result-with-rebalance-preview request existing))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest non-solved-results-and-non-map-requests-are-left-unchanged-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [target-ids target-weights request]} draft-case-gen
                               status (gen/elements [:failed :running nil])
                               bad-request (gen/elements [nil "request" 42 [:request]])]
                  (let [solved (solved-result-for target-ids target-weights)
                        failed (assoc solved :status status)]
                    (and (= failed (rebalance-preview/result-with-rebalance-preview request failed))
                         (= solved (rebalance-preview/result-with-rebalance-preview bad-request solved))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest last-successful-run-gets-a-preview-on-its-solved-result-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [target-ids target-weights current-ids request]} draft-case-gen]
                  (let [run {:computed-at-ms 5
                             :result (solved-result-for target-ids target-weights)}
                        derived (rebalance-preview/last-successful-run-with-rebalance-preview
                                 request run)]
                    (and (= (dissoc run :result) (dissoc derived :result))
                         (= (set (concat target-ids current-ids))
                            (row-ids (:result derived)))
                         (nil? (rebalance-preview/last-successful-run-with-rebalance-preview
                                request nil))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private draft-coins
  {"perp:BTC" {:coin "BTC" :mark 100}
   "perp:ETH" {:coin "ETH" :mark 50}})

(defn- position-row
  [[instrument-id size]]
  (let [{:keys [coin mark]} (get draft-coins instrument-id)]
    {:position {:coin coin
                :szi (str size)
                :positionValue (str (* size mark))
                :markPx (str mark)
                :leverage {:value 5 :type "cross"}}}))

(defn- draft-state
  [{:keys [result-ids targets positions nav-text]}]
  {:asset-selector
   {:market-by-key
    {"perp:BTC" {:key "perp:BTC" :market-type :perp :coin "BTC" :markPx "100"}
     "perp:ETH" {:key "perp:ETH" :market-type :perp :coin "ETH" :markPx "50"}}}
   :webdata2
   {:clearinghouseState
    {:marginSummary {:accountValue nav-text :totalMarginUsed "500"}
     :assetPositions (mapv position-row positions)}}
   :portfolio
   {:optimizer
    {:active-scenario {:loaded-id nil :status :computed}
     :draft {:id "draft-1"
             :universe [{:instrument-id "perp:BTC" :market-type :perp :coin "BTC"}
                        {:instrument-id "perp:ETH" :market-type :perp :coin "ETH"}]
             :objective {:kind :minimum-variance}
             :return-model {:kind :historical-mean}
             :risk-model {:kind :diagonal-shrink}
             :constraints {:long-only? true
                           :max-asset-weight 0.75
                           :rebalance-tolerance 0.001}
             :execution-assumptions {:default-order-type :market
                                     :fallback-slippage-bps 20
                                     :prices-by-id {"perp:BTC" 100 "perp:ETH" 50}
                                     :fee-bps-by-id {"perp:BTC" 4 "perp:ETH" 5}}}
     :history-data {:candle-history-by-coin
                    {"BTC" [{:time-ms 1000 :close "100"}
                            {:time-ms 2000 :close "101"}
                            {:time-ms 3000 :close "102"}]
                     "ETH" [{:time-ms 1000 :close "50"}
                            {:time-ms 2000 :close "51"}
                            {:time-ms 3000 :close "52"}]}
                    :funding-history-by-coin
                    {"BTC" [{:time-ms 1000 :funding-rate-raw 0}]
                     "ETH" [{:time-ms 1000 :funding-rate-raw 0}]}}
     :runtime {:as-of-ms 3000 :stale-after-ms 60000}
     :last-successful-run
     (fixtures/sample-minimal-last-successful-run
      {:result {:status :solved
                :scenario-id "draft-1"
                :instrument-ids result-ids
                :current-weights (mapv (constantly 0.0) result-ids)
                :target-weights (mapv targets result-ids)
                :target-weights-by-instrument (select-keys targets result-ids)
                :current-weights-by-instrument (zipmap result-ids (repeat 0.0))
                :diagnostics {:turnover 0.75}}})}}})

(def ^:private draft-id-subset-gen
  (gen/fmap (fn [[first-id more]] (vec (distinct (cons first-id more))))
            (gen/tuple (gen/elements (keys draft-coins))
                       (gen/vector (gen/elements (keys draft-coins)) 0 2))))

(def ^:private draft-case-state-gen
  (gen/let [result-ids draft-id-subset-gen
            btc-pct (gen/choose 1 75)
            eth-pct (gen/choose 1 75)
            position-ids (gen/fmap #(vec (distinct %))
                                   (gen/vector (gen/elements (keys draft-coins)) 0 2))
            sizes (gen/vector (gen/choose 1 60) 2)
            nav (gen/choose 5000 500000)]
    (let [positions (vec (map vector position-ids sizes))]
      {:expected-row-ids (set (concat result-ids position-ids))
       :state (draft-state {:result-ids result-ids
                            :targets {"perp:BTC" (/ btc-pct 100)
                                      "perp:ETH" (/ eth-pct 100)}
                            :positions positions
                            :nav-text (str nav)})})))

(defn- preview-row-ids
  [preview]
  (set (map :instrument-id (:rows preview))))

(deftest opening-execution-for-a-draft-without-preview-stages-a-plan-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [state expected-row-ids]} draft-case-state-gen]
                  (let [effects (execution-actions/open-portfolio-optimizer-execution state)
                        modal-save (first effects)
                        plan (get-in modal-save [2 :plan])]
                    (and (= :effects/save (first modal-save))
                         (true? (get-in modal-save [2 :open?]))
                         (map? plan)
                         (= expected-row-ids (preview-row-ids plan))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest draft-view-models-expose-a-derived-preview-on-the-solved-result-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [state expected-row-ids]} draft-case-state-gen]
                  (let [workspace (workspace-vm/workspace-model
                                   state {:scenario-id "draft"})
                        detail (scenario-vm/scenario-detail-model
                                state {:scenario-id "draft"})
                        workspace-preview (get-in workspace
                                                  [:last-successful-run :result :rebalance-preview])
                        detail-preview (get-in detail [:result :rebalance-preview])
                        detail-run-preview (get-in detail
                                                   [:last-successful-run :result :rebalance-preview])]
                    (and (= expected-row-ids (preview-row-ids workspace-preview))
                         (= expected-row-ids (preview-row-ids detail-preview))
                         (= detail-preview detail-run-preview)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private scenario-tabs
  @#'hyperopen.views.portfolio.optimize.scenario-detail-view/scenario-tabs)

(def ^:private tab-keys
  [:recommendation :execution :tracking :inputs])

(defn- tab-click-actions
  [tab]
  (get-in tab [1 :on :click]))

(defn- tab-dispatches-in-app?
  [tab-key tab]
  (let [actions (tab-click-actions tab)]
    (if (= :execution tab-key)
      (= [[:actions/open-portfolio-optimizer-execution]] actions)
      (= [[:actions/set-portfolio-optimizer-results-tab tab-key]] actions))))

(deftest scenario-tabs-are-in-app-buttons-never-document-links-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario-id (gen/one-of [(gen/return "draft")
                                                        (gen/fmap #(str "scn-" %)
                                                                  gen/string-alphanumeric)])
                               selected (gen/one-of [(gen/elements tab-keys)
                                                     (gen/return nil)
                                                     gen/keyword])]
                  (let [nav (scenario-tabs scenario-id selected)
                        tabs (vec (hiccup/node-children nav))]
                    (and (= (count tab-keys) (count tabs))
                         (every? (fn [[tab-key tab]]
                                   (let [attrs (hiccup/node-attrs tab)]
                                     (and (= :button (first tab))
                                          (= "button" (:type attrs))
                                          (not (contains? attrs :href))
                                          (tab-dispatches-in-app? tab-key tab)
                                          (= (when (= tab-key selected) "page")
                                             (:aria-current attrs)))))
                                 (map vector tab-keys tabs))
                         (empty? (hiccup/find-all-nodes nav #(= :a (first %))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

