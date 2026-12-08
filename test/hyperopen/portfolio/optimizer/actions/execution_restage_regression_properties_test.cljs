(ns hyperopen.portfolio.optimizer.actions.execution-restage-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.execution :as exec-actions]
            [hyperopen.portfolio.optimizer.application.view-model.execution :as execution-vm]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.portfolio.optimizer.runtime-catalog :as optimizer-runtime-catalog]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer :as portfolio-optimizer-adapters]
            [hyperopen.schema.contracts :as contracts]
            [hyperopen.schema.runtime-registration-catalog :as runtime-registration-catalog]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.views.portfolio.optimize.execution-tab :as execution-tab-view]
            [hyperopen.views.portfolio.optimize.format :as opt-format]))

(def ^:private modal-path
  [:portfolio :optimizer :execution-modal])

(def ^:private modal-plan-path
  [:portfolio :optimizer :execution-modal :plan])

(def ^:private refresh-snapshots-effect
  [:effects/refresh-portfolio-optimizer-rebalance-slippage-snapshots])

(def ^:private current-run-signature
  {:scenario-id "draft-1" :input-signature "sig-current"})

(def ^:private stored-request
  {:current-portfolio
   {:capital {:nav-usdc 1000}
    :by-instrument {"perp:BTC" {:instrument-id "perp:BTC"
                                :market-type :perp
                                :coin "BTC"
                                :weight 0.5
                                :close 100}
                    "perp:ENS" {:instrument-id "perp:ENS"
                                :market-type :perp
                                :coin "ENS"
                                :weight 0.2
                                :close 20}}}
   :universe [{:instrument-id "perp:BTC" :instrument-type :perp :coin "BTC"}
              {:instrument-id "perp:ENS" :instrument-type :perp :coin "ENS"}]
   :execution-assumptions {:default-fee-bps 4.5
                           :fallback-slippage-bps 25}})

(defn- solved-state
  [{:keys [modal frozen-preview auto-exit? execution-status]}]
  (cond-> {:portfolio
           {:optimizer
            {:draft {:id "draft-1"
                     :execution-assumptions {:default-order-type :market}}
             :run-state {:status :succeeded :request-signature current-run-signature}
             :last-successful-run
             (fixtures/sample-minimal-last-successful-run
              {:request-signature (assoc current-run-signature :request stored-request)
               :result (cond-> {:scenario-id "draft-1"
                                :instrument-ids ["perp:BTC"]
                                :target-weights [0.5]
                                :current-weights [0.5]}
                         frozen-preview (assoc :rebalance-preview frozen-preview))})}}}
    modal (assoc-in modal-path modal)
    (some? auto-exit?) (assoc :trading-settings {:optimizer-auto-exit-excluded? auto-exit?})
    execution-status (assoc-in [:portfolio :optimizer :execution :status] execution-status)))

(def ^:private exit-set-gen
  (gen/elements [#{} #{"perp:ENS"}]))

(def ^:private modal-gen
  (gen/hash-map :open? (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])
                :phase (gen/frequency [[4 (gen/return :staged)]
                                       [1 (gen/elements [:armed :running :done :halted])]])
                :submitting? (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])
                :plan (gen/frequency [[4 (gen/return {:status :ready :rows []})]
                                      [1 (gen/return nil)]])
                :exit-instrument-ids exit-set-gen
                :default-order-type (gen/elements [:recommended :market :passive :twap])
                :overrides (gen/elements [{} {"perp:BTC" :passive}])
                :params (gen/elements [{} {"perp:BTC" {:limit-bps 5}}])
                :open-row (gen/elements [nil "perp:BTC"])
                :order-filter (gen/elements [:all :working :filled])))

(def ^:private execution-status-gen
  (gen/frequency [[4 (gen/elements [nil :idle])]
                  [1 (gen/elements [:running :executed :resting :failed])]]))

(defn- restage-eligible?
  [modal execution-status]
  (and (:open? modal)
       (map? (:plan modal))
       (not (:submitting? modal))
       (contains? #{nil :idle} execution-status)
       (= :staged (:phase modal))))

(defn- plan-row
  [plan instrument-id]
  (first (filter #(= instrument-id (:instrument-id %)) (:rows plan))))

(deftest restage-only-rewrites-an-idle-staged-plan-and-honours-its-exit-set-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [modal modal-gen
                               execution-status execution-status-gen]
                  (let [state (solved-state {:modal modal :execution-status execution-status})
                        effects (exec-actions/restage-portfolio-optimizer-execution-plan state)]
                    (if (restage-eligible? modal execution-status)
                      (let [[[effect-id path plan]] effects
                            ens-row (plan-row plan "perp:ENS")]
                        (and (= 1 (count effects))
                             (= :effects/save effect-id)
                             (= modal-plan-path path)
                             (= (contains? (:exit-instrument-ids modal) "perp:ENS")
                                (= :ready (:status ens-row)))))
                      (= [] effects)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private frozen-row-gen
  (gen/let [instrument-id (gen/elements ["perp:BTC" "perp:ENS"])
            side (gen/elements [:buy :sell])
            notional (gen/choose 1 5000)]
    {:instrument-id instrument-id
     :instrument-type :perp
     :status :ready
     :side side
     :quantity (/ notional 100)
     :delta-notional-usd (if (= :buy side) notional (- notional))
     :cost {:source :fallback-bps :estimated-slippage-usd 0 :estimated-fees-usd 0}}))

(def ^:private frozen-preview-gen
  (gen/let [rows (gen/vector frozen-row-gen 0 3)]
    {:summary {:estimated-fees-usd 0 :estimated-slippage-usd 0}
     :rows rows}))

(deftest tab-entry-reprices-from-the-stored-request-not-the-frozen-preview-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [frozen-preview frozen-preview-gen
                               auto-exit? (gen/elements [nil true false])]
                  (let [entered-plan (fn [preview]
                                       (get-in (exec-actions/open-portfolio-optimizer-execution
                                                (solved-state {:frozen-preview preview
                                                               :auto-exit? auto-exit?}))
                                               [0 2 :plan]))
                        with-frozen (entered-plan frozen-preview)
                        without-frozen (entered-plan nil)]
                    (and (map? without-frozen)
                         (= without-frozen with-frozen)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest tab-entry-always-requests-a-live-book-reprice-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [modal (gen/one-of [(gen/return nil) modal-gen])
                               frozen-preview (gen/one-of [(gen/return nil) frozen-preview-gen])
                               auto-exit? (gen/elements [nil true false])
                               execution-status execution-status-gen]
                  (let [effects (exec-actions/open-portfolio-optimizer-execution
                                 (solved-state {:modal modal
                                                :frozen-preview frozen-preview
                                                :auto-exit? auto-exit?
                                                :execution-status execution-status}))]
                    (= 1 (count (filter #{refresh-snapshots-effect} effects))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private live-book-sources
  #{:snapshot :depth-extrapolated :live-orderbook :stale-orderbook})

(def ^:private priced-statuses
  #{:ready :working :submitted :resting})

(def ^:private health-row-gen
  (gen/let [index gen/nat
            status (gen/elements [:ready :ready :working :submitted :resting :failed :skipped :blocked])
            source (gen/elements [:snapshot :depth-extrapolated :live-orderbook :stale-orderbook
                                  :fallback-bps :fallback-bps :untrusted-snapshot-fill nil])
            age-ms (gen/one-of [(gen/choose 0 120000) (gen/return nil)])]
    (cond-> {:row-id (str "perp:H" index)
             :instrument-id (str "perp:H" index)
             :instrument-type :perp
             :coin (str "H" index)
             :status status
             :side :buy
             :quantity 1
             :price 100
             :delta-notional-usd 100}
      source (assoc :cost (cond-> {:source source
                                   :estimated-slippage-usd 0
                                   :estimated-fees-usd 0}
                            age-ms (assoc :age-ms age-ms))))))

(defn- staged-health-state
  [rows]
  {:portfolio
   {:optimizer
    {:execution-modal {:open? true
                       :phase :staged
                       :submitting? false
                       :plan {:scenario-id "draft-1"
                              :status :ready
                              :summary {:ready-count (count (filter #(= :ready (:status %)) rows))}
                              :rows rows}}}}})

(defn- diag-nodes
  [node]
  (cond
    (and (vector? node) (map? (second node))
         (some #{"optimizer-diag"} (:class (second node))))
    [node]

    (sequential? node)
    (mapcat diag-nodes node)

    :else
    []))

(defn- diag-reading
  [[_ _ [_ _ [_ label] status] [_ _ value] sub]]
  {:label label
   :status (when (vector? status) (last status))
   :value value
   :sub (when (vector? sub) (last sub))})

(defn- book-data-readings
  [view]
  (filter #(= "Book data" (:label %)) (map diag-reading (diag-nodes view))))

(defn- live-book-summary
  [oldest-live-age flat-count]
  (not-empty
   (str/join " · "
             (cond-> []
               oldest-live-age (conj (str "book " (opt-format/format-duration oldest-live-age) " old"))
               (pos? flat-count) (conj (str flat-count " priced from a flat assumption"))))))

(defn- expected-book-data-reading
  [rows]
  (let [costs (keep #(when (contains? priced-statuses (:status %)) (:cost %)) rows)
        live-costs (filter #(live-book-sources (:source %)) costs)
        live-count (count live-costs)
        live-ages (keep :age-ms live-costs)]
    (cond
      (empty? costs)
      {:label "Book data" :status nil :value "—" :sub "no ready rows sampled"}

      (zero? live-count)
      {:label "Book data" :status "assumed" :value "flat estimate"
       :sub "no live book — costs are assumptions and TWAP cannot be sliced"}

      :else
      {:label "Book data" :status nil
       :value (str live-count " of " (count costs) " live")
       :sub (live-book-summary (when (seq live-ages) (apply max live-ages))
                               (- (count costs) live-count))})))

(deftest health-rail-states-whether-costs-stand-on-a-live-book-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [rows (gen/fmap #(vec (vals (into {} (map (juxt :row-id identity)) %)))
                                              (gen/vector health-row-gen 1 5))]
                  (let [model (execution-vm/execution-tab-model (staged-health-state rows))
                        view (#'execution-tab-view/health-rail model (:rows model))]
                    (= [(expected-book-data-reading rows)]
                       (vec (book-data-readings view))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- snapshot-last-run
  [coins]
  (let [instruments (mapv (fn [coin]
                            {:instrument-id (str "perp:" coin)
                             :instrument-type :perp
                             :coin coin})
                          coins)]
    {:request-signature
     {:request {:current-portfolio {:capital {:nav-usdc 300}}
                :constraints {:rebalance-tolerance 0}
                :execution-assumptions {:fallback-slippage-bps 25
                                        :prices-by-id (into {}
                                                            (map (fn [coin] [(str "perp:" coin) 100]))
                                                            coins)}
                :requested-universe instruments
                :universe instruments}}
     :result {:status :solved
              :instrument-ids (mapv :instrument-id instruments)
              :current-weights (mapv (constantly 0) coins)
              :target-weights (mapv (constantly (/ 1 (count coins))) coins)
              :rebalance-preview
              {:rows (mapv (fn [{:keys [instrument-id coin]}]
                             {:instrument-id instrument-id
                              :instrument-type :perp
                              :coin coin
                              :status :ready
                              :side :buy
                              :cost {:source :fallback-bps}})
                           instruments)}}}))

(def ^:private snapshot-case-gen
  (gen/let [coins (gen/fmap vec (gen/set (gen/elements ["BTC" "ETH" "SOL"]) {:min-elements 1 :max-elements 3}))
            outcomes (gen/vector gen/boolean (count coins))]
    {:coins coins
     :book-available-by-coin (zipmap coins outcomes)}))

(defn- run-snapshot-case
  [{:keys [coins book-available-by-coin]}]
  (let [dispatched (atom [])
        store (atom {:portfolio {:optimizer {:last-successful-run (snapshot-last-run coins)}}})]
    (-> (portfolio-optimizer-adapters/refresh-portfolio-optimizer-rebalance-slippage-snapshots-effect
         nil
         store
         {:now-ms-fn (fn [] 10000)
          :dispatch! (fn [_store _ actions] (swap! dispatched conj actions))
          :request-l2-book-snapshot!
          (fn [coin _opts]
            (if (get book-available-by-coin coin)
              (js/Promise.resolve {:time 9000
                                   :levels [[{:px "99" :sz "10"}] [{:px "101" :sz "10"}]]})
              (js/Promise.reject (js/Error. "rate limited"))))})
        (.then (fn [_]
                 {:case {:coins coins :book-available-by-coin book-available-by-coin}
                  :dispatched @dispatched})))))

(defn- restage-dispatched-iff-a-book-landed?
  [{:keys [case dispatched]}]
  (= (if (some true? (vals (:book-available-by-coin case)))
       [[[:actions/restage-portfolio-optimizer-execution-plan]]]
       [])
     dispatched))

(defn- contracted-action-call?
  [action-id args]
  (try
    (contracts/assert-action-args! action-id args {:phase :test})
    true
    (catch :default _
      false)))

(defn- runtime-handler-for-dispatched-action
  [[action-id & args]]
  (let [handler-key-by-action-id (into {} (runtime-registration-catalog/action-binding-rows))]
    (when (and (contains? handler-key-by-action-id action-id)
               (contracted-action-call? action-id (vec args)))
      (get-in (optimizer-runtime-catalog/action-deps)
              [:portfolio-optimizer (get handler-key-by-action-id action-id)]))))

(defn- every-dispatched-action-runs-the-restage-handler?
  [{:keys [dispatched]}]
  (every? #(identical? exec-actions/restage-portfolio-optimizer-execution-plan
                       (runtime-handler-for-dispatched-action %))
          (mapcat identity dispatched)))

(deftest landed-order-books-restage-the-staged-plan-property-test
  (async done
    (let [cases (gen/sample snapshot-case-gen 40)]
      (-> (reduce (fn [acc snapshot-case]
                    (.then acc (fn [outcomes]
                                 (.then (run-snapshot-case snapshot-case)
                                        #(conj outcomes %)))))
                  (js/Promise.resolve [])
                  cases)
          (.then (fn [outcomes]
                   (let [failures (remove (every-pred restage-dispatched-iff-a-book-landed?
                                                      every-dispatched-action-runs-the-restage-handler?)
                                          outcomes)]
                     (is (empty? failures) (pr-str (first failures))))
                   (done)))
          (.catch (async-support/unexpected-error done))))))
