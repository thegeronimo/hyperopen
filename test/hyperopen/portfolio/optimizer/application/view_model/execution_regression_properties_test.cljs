(ns hyperopen.portfolio.optimizer.application.view-model.execution-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.view-model.execution :as execution-vm]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.execution :as execution-effects]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.execution-tab :as execution-tab]))

(def ^:private instrument-ids
  ["perp:BTC" "perp:ETH" "perp:SOL" "perp:DOGE" "perp:AVAX" "perp:LINK"])

(def ^:private plan
  {:status :ready
   :execution-disabled? false
   :summary {:ready-count 1
             :blocked-count 0
             :gross-ready-notional-usd 1000
             :margin {:after-utilization 0.42
                      :after-gross-leverage 1.85
                      :before-gross-leverage 1.79
                      :free-margin-usd 8600
                      :capital-usd 10000
                      :warning :none}}
   :rows [{:row-id "perp:BTC"
           :instrument-id "perp:BTC"
           :instrument-type :perp
           :status :ready
           :side :buy
           :quantity 0.25
           :order-type :market
           :delta-notional-usd 1000}]})

(def ^:private row-status-gen
  (gen/elements [:submitted :resting :failed :blocked :skipped]))

(def ^:private rows-gen
  (gen/bind
   (gen/vector row-status-gen 1 6)
   (fn [statuses]
     (gen/fmap (fn [filled-flags]
                 (vec
                  (map-indexed
                   (fn [idx [status filled-live?]]
                     (cond-> {:instrument-id (nth instrument-ids idx)
                              :status status
                              :side :buy
                              :delta-notional-usd 100}
                       (and (= :resting status) filled-live?)
                       (assoc :response {:response {:data {:statuses [{:resting {:oid (+ 9000 idx)}}]}}})))
                   (map vector statuses filled-flags))))
               (gen/vector gen/boolean (count statuses))))))

(defn- live-fills
  [rows]
  (vec (keep-indexed
        (fn [idx row]
          (when (get-in row [:response :response :data :statuses 0 :resting :oid])
            {:oid (+ 9000 idx) :px "10" :sz "1"}))
        rows)))

(defn- model-state
  [run-status rows submitting?]
  {:portfolio {:optimizer {:execution {:status run-status
                                       :history [{:attempt-id "exec_1"
                                                  :status run-status
                                                  :rows rows}]}
                           :execution-modal {:open? true
                                             :phase :staged
                                             :submitting? submitting?
                                             :plan plan}}}
   :orders {:fills (live-fills rows)}})

(defn- effective-status
  [row]
  (if (and (= :resting (:status row))
           (get-in row [:response :response :data :statuses 0 :resting :oid]))
    :submitted
    (:status row)))

(defn- resting-remains?
  [rows]
  (boolean (some #(= :resting (effective-status %)) rows)))

(defn- phase-of
  [run-status rows submitting?]
  (:phase (execution-vm/execution-tab-model (model-state run-status rows submitting?))))

(defn- property-result
  [runs property]
  (let [result (tc/quick-check runs property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest rejected-run-reads-partial-exactly-when-resting-orders-remain-live-property-test
  (property-result
   150
   (prop/for-all [rows rows-gen
                  run-status (gen/elements [:partially-executed :failed :blocked])]
     (= (if (resting-remains? rows) :partial :halted)
        (phase-of run-status rows false)))))

(deftest submitting-run-always-reads-running-property-test
  (property-result
   100
   (prop/for-all [rows rows-gen
                  run-status (gen/elements [:partially-executed :failed :blocked :executed :resting])]
     (= :running (phase-of run-status rows true)))))

(deftest executed-run-reads-done-whatever-the-rows-property-test
  (property-result
   100
   (prop/for-all [rows rows-gen]
     (= :done (phase-of :executed rows false)))))

(def ^:private non-failing-rows-gen
  (gen/bind
   (gen/vector (gen/elements [:submitted :resting]) 1 6)
   (fn [statuses]
     (gen/fmap (fn [filled-flags]
                 (vec
                  (map-indexed
                   (fn [idx [status filled-live?]]
                     (cond-> {:instrument-id (nth instrument-ids idx)
                              :status status
                              :side :buy
                              :delta-notional-usd 100}
                       (and (= :resting status) filled-live?)
                       (assoc :response {:response {:data {:statuses [{:resting {:oid (+ 9000 idx)}}]}}})))
                   (map vector statuses filled-flags))))
               (gen/vector gen/boolean (count statuses))))))

(deftest resting-run-without-failures-keeps-resting-or-done-phase-property-test
  (property-result
   100
   (prop/for-all [rows non-failing-rows-gen]
     (= (if (resting-remains? rows) :resting :done)
        (phase-of :resting rows false)))))

(defn- ledger-outcome
  [rows]
  (#'execution-effects/execution-outcome-toast {:rows rows}))

(def ^:private ledger-rows-gen
  (gen/fmap (fn [statuses] (mapv (fn [status] {:status status}) statuses))
            (gen/vector (gen/elements [:submitted :resting :failed :blocked]) 0 8)))

(deftest outcome-toast-says-partial-only-while-resting-orders-accompany-a-failure-property-test
  (property-result
   150
   (prop/for-all [rows ledger-rows-gen]
     (let [by (frequencies (map :status rows))
           failed (get by :failed 0)
           resting (get by :resting 0)
           [_ {:keys [headline detail]}] (ledger-outcome rows)]
       (cond
         (and (pos? failed) (pos? resting))
         (= "Execution partial" headline)

         (pos? failed)
         (and (= "Execution halted" headline)
              (not (str/includes? detail "resting")))

         :else
         (not (contains? #{"Execution partial" "Execution halted"} headline)))))))

(def ^:private solved-result
  (fixtures/sample-solved-result
   {:instrument-ids ["perp:BTC"]
    :current-weights [0.1]
    :target-weights [0.2]
    :target-weights-by-instrument {"perp:BTC" 0.2}
    :current-weights-by-instrument {"perp:BTC" 0.1}
    :expected-return 0.12
    :volatility 0.24
    :diagnostics {:gross-exposure 0.2
                  :net-exposure 0.2
                  :effective-n 1
                  :turnover 0.1}
    :rebalance-preview {:status :ready
                        :capital-usd 10000
                        :summary {:ready-count 1
                                  :blocked-count 0
                                  :gross-trade-notional-usd 1000}
                        :rows (:rows plan)}}))

(defn- with-realized-costs
  [rows]
  (mapv (fn [row]
          (cond-> row
            (= :submitted (:status row))
            (assoc :realized {:slippage-bps 4 :slippage-usd 0.04})))
        rows))

(def ^:private rendered-rows-gen
  (gen/fmap with-realized-costs rows-gen))

(defn- rendered-tab
  [rows]
  (execution-tab/execution-tab
   {:portfolio-ui {:optimizer {:results-tab :execution}}
    :orders {:fills (live-fills rows)}
    :portfolio {:optimizer
                {:last-successful-run {:result solved-result}
                 :execution {:status :partially-executed
                             :history [{:attempt-id "exec_1"
                                        :status :partially-executed
                                        :rows rows}]}
                 :execution-modal {:open? true :phase :staged :plan plan}}}}))

(defn- chip-text
  [node]
  (some-> (hiccup/find-first-node node #(= "true" (get-in % [1 :data-optimizer-chip])))
          hiccup/node-text))

(defn- value-classes
  [kpi-node]
  (hiccup/node-class-set (second (filter vector? (hiccup/node-children kpi-node)))))

(defn- rendered-facts
  [rows]
  (let [tab (rendered-tab rows)
        band (hiccup/find-by-data-role tab "portfolio-optimizer-execution-control-band")
        header (hiccup/find-by-data-role tab "portfolio-optimizer-execution-header")
        health (hiccup/find-by-data-role tab "portfolio-optimizer-execution-health")
        progress (hiccup/find-first-node health #(= "progressbar" (get-in % [1 :role])))
        progress-status (hiccup/find-first-node
                         health
                         #(contains? (hiccup/node-class-set %) "optimizer-diag-status"))]
    {:band-phase (get-in band [1 :data-phase])
     :band-classes (hiccup/node-class-set band)
     :band-chip (chip-text band)
     :band-text (hiccup/node-text band)
     :header-chip (chip-text header)
     :header-text (hiccup/node-text header)
     :orders-value-classes (value-classes
                            (hiccup/find-by-data-role tab "portfolio-optimizer-execution-kpi-orders"))
     :price-cost-text (hiccup/node-text
                       (hiccup/find-by-data-role tab "portfolio-optimizer-execution-kpi-price-cost"))
     :health-text (hiccup/node-text health)
     :progress-phase (get-in progress [1 :data-phase])
     :progress-status-text (hiccup/node-text progress-status)
     :progress-status-classes (hiccup/node-class-set progress-status)
     :latest-attempt? (some? (hiccup/find-by-data-role
                              tab
                              "portfolio-optimizer-execution-latest-attempt"))}))

(def ^:private expected-rendering
  {:partial {:band-class "is-partial"
             :chip "partial"
             :headline "Execution partial — "
             :band-copy "Resting orders stay live on the book and keep filling."
             :subtitle "· partial — resting orders still working"
             :orders-tone "text-warning"
             :health-title "Partial — resting orders still working"}
   :halted {:band-class "is-halted"
            :chip "halted"
            :headline "Execution halted — "
            :band-copy "Subsequent orders are never auto-retried."
            :orders-tone "text-trading-red"
            :health-title "Halted — your move"}})

(defn- includes-text?
  [text fragment]
  (str/includes? (or text "") fragment))

(deftest rendered-execution-tab-reads-partial-everywhere-exactly-when-resting-orders-remain-live-property-test
  (property-result
   100
   (prop/for-all [rows rendered-rows-gen]
     (let [phase (if (resting-remains? rows) :partial :halted)
           expected (get expected-rendering phase)
           facts (rendered-facts rows)]
       (and (= (name phase) (:band-phase facts))
            (contains? (:band-classes facts) (:band-class expected))
            (= (:chip expected) (:band-chip facts))
            (includes-text? (:band-text facts) (:headline expected))
            (includes-text? (:band-text facts) (:band-copy expected))
            (= (:chip expected) (:header-chip facts))
            (includes-text? (:header-text facts)
                            (or (:subtitle expected)
                                (if (some #(contains? #{:submitted :resting} (:status %)) rows)
                                  "· halted — partial fills sent"
                                  "· halted — no orders filled")))
            (contains? (:orders-value-classes facts) (:orders-tone expected))
            (includes-text? (:health-text facts) (:health-title expected))
            (= (name phase) (:progress-phase facts))
            (= (name phase) (:progress-status-text facts))
            (contains? (:progress-status-classes facts) (:orders-tone expected))
            (:latest-attempt? facts)
            (= (boolean (some #(= :submitted (:status %)) rows))
               (includes-text? (:price-cost-text facts) "Realized price cost")))))))
