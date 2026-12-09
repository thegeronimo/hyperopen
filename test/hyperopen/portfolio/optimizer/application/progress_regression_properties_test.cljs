(ns hyperopen.portfolio.optimizer.application.progress-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.portfolio.optimizer.application.engine.context :as context]
            [hyperopen.portfolio.optimizer.application.progress :as progress]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer-pipeline]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.optimization-progress-panel]))

(def ^:private step-ids
  [:fetch-returns :risk-model :return-model :solve :frontier :diagnostics])

(def ^:private objective-kind-gen
  (gen/elements [:minimum-variance :max-sharpe :equal-risk :inverse-volatility nil]))

(def ^:private return-kind-gen
  (gen/elements [:black-litterman :ew-mean :historical-mean nil]))

(def ^:private risk-kind-gen
  (gen/elements [:ledoit-wolf :ledoit-wolf-dense :diagonal-shrink :mixed-frequency
                 :sample-covariance nil]))

(def ^:private progress-gen
  (gen/fmap (fn [[objective-kind return-kind risk-kind frontier-points asset-count]]
              (progress/begin-progress
               {:run-id "run-1"
                :scenario-id "scenario-1"
                :started-at-ms 100
                :request {:universe (vec (repeat asset-count {:instrument-id "perp:BTC"}))
                          :objective (cond-> {:kind objective-kind}
                                       frontier-points (assoc :frontier-points frontier-points))
                          :return-model {:kind return-kind}
                          :risk-model {:kind risk-kind}}}))
            (gen/tuple objective-kind-gen
                       return-kind-gen
                       risk-kind-gen
                       (gen/one-of [(gen/return nil) (gen/choose 2 80)])
                       (gen/choose 0 6))))

(def ^:private step-id-gen
  (gen/elements step-ids))

(def ^:private percent-gen
  (gen/one-of [(gen/choose -50 200)
               gen/double
               (gen/double* {:min -50 :max 200 :NaN? false :infinite? false})]))

(def ^:private status-gen
  (gen/elements [:pending :running :succeeded]))

(def ^:private detail-gen
  (gen/one-of [(gen/return nil) gen/string-alphanumeric]))

(defn- clamped-reference
  [percent]
  (if (and (number? percent)
           (not (js/isNaN percent))
           (js/isFinite percent))
    (max 0 (min 100 percent))
    0))

(defn- step-of
  [progress-state step-id]
  (first (filter #(= step-id (:id %)) (:steps progress-state))))

(deftest worker-string-step-ids-behave-exactly-like-keyword-step-ids-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state progress-gen
                               step-id step-id-gen
                               status status-gen
                               percent percent-gen
                               detail detail-gen]
                  (let [attrs (cond-> {:status status :percent percent}
                                detail (assoc :detail detail))
                        by-string (progress/worker-progress
                                   state (assoc attrs :step (name step-id)))
                        by-keyword (progress/worker-progress
                                    state (assoc attrs :step step-id))]
                    (= by-keyword by-string))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest worker-string-step-payload-lands-on-the-targeted-step-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state progress-gen
                               step-id step-id-gen
                               status status-gen
                               percent percent-gen
                               detail detail-gen]
                  (let [attrs (cond-> {:status status :percent percent}
                                detail (assoc :detail detail))
                        updated (progress/worker-progress
                                 state (assoc attrs :step (name step-id)))
                        step (step-of updated step-id)
                        untouched (remove #(= step-id (:id %)) (:steps updated))
                        original-untouched (remove #(= step-id (:id %)) (:steps state))]
                    (and (= status (:status step))
                         (= (clamped-reference percent) (:percent step))
                         (= (if detail detail (:detail (step-of state step-id)))
                            (:detail step))
                         (= original-untouched untouched)
                         (= (if (= :succeeded status) (:active-step state) step-id)
                            (:active-step updated))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest worker-progress-ignores-missing-and-unknown-steps-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state progress-gen
                               unknown gen/string-alphanumeric
                               status status-gen
                               percent percent-gen
                               shape (gen/elements [:missing :nil :unknown-string :unknown-keyword])]
                  (let [step (case shape
                               :missing ::absent
                               :nil nil
                               :unknown-string (str "unknown-" unknown)
                               :unknown-keyword (keyword (str "unknown-" unknown)))
                        payload (cond-> {:status status :percent percent}
                                  (not= ::absent step) (assoc :step step))]
                    (= state (progress/worker-progress state payload)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest overall-percent-is-the-mean-of-the-applied-worker-percents-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state progress-gen
                               updates (gen/vector (gen/tuple step-id-gen percent-gen) 0 12)]
                  (let [updated (reduce (fn [acc [step-id percent]]
                                          (progress/worker-progress
                                           acc {:step (name step-id)
                                                :status :running
                                                :percent percent}))
                                        state
                                        updates)
                        reference (reduce (fn [acc [step-id percent]]
                                            (assoc acc step-id (clamped-reference percent)))
                                          (zipmap step-ids (repeat 0))
                                          updates)
                        expected-mean (/ (reduce + (vals reference)) (count step-ids))
                        overall (:overall-percent updated)]
                    (and (<= 0 overall 100)
                         (< (js/Math.abs (- expected-mean overall)) 1e-9)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest raising-worker-percents-strictly-raises-overall-percent-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [state progress-gen
                               step-id step-id-gen
                               low (gen/choose 1 99)
                               bump (gen/choose 1 50)]
                  (let [apply-percent (fn [acc percent]
                                        (progress/worker-progress
                                         acc {:step (name step-id)
                                              :status :running
                                              :percent percent}))
                        first-pass (apply-percent state low)
                        second-pass (apply-percent first-pass (+ low bump))]
                    (and (< (:overall-percent state) (:overall-percent first-pass))
                         (< (:overall-percent first-pass)
                            (:overall-percent second-pass))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private close-series-gen
  (gen/vector (gen/choose 50 150) 4 8))

(defn- closes->candles
  [closes]
  (vec (map-indexed (fn [idx close] {:time-ms (* 100 idx) :close (str close)}) closes)))

(def ^:private engine-request-gen
  (gen/fmap (fn [[btc eth objective-kind risk-kind]]
              (fixtures/sample-engine-request
               {:draft (fixtures/sample-draft
                        {:id "progress-property"
                         :universe [{:instrument-id "perp:BTC" :market-type :perp :coin "BTC"}
                                    {:instrument-id "perp:ETH" :market-type :perp :coin "ETH"}]
                         :return-model {:kind :historical-mean}
                         :risk-model {:kind risk-kind}
                         :objective {:kind objective-kind}
                         :constraints {:long-only? true
                                       :max-asset-weight 0.8
                                       :rebalance-tolerance 0.001}})
                :current-portfolio (fixtures/sample-current-portfolio
                                    {:capital {:nav-usdc 10000}
                                     :by-instrument {"perp:BTC" {:weight 0.6}
                                                     "perp:ETH" {:weight 0.4}}})
                :history-data {:candle-history-by-coin {"BTC" (closes->candles btc)
                                                        "ETH" (closes->candles eth)}
                               :funding-history-by-coin {}}
                :market-cap-by-coin {}
                :as-of-ms 1000}))
            (gen/tuple close-series-gen
                       close-series-gen
                       (gen/elements [:minimum-variance :max-sharpe])
                       (gen/elements [:sample-covariance :diagonal-shrink]))))

(defn- step-events
  [events step]
  (filterv #(= step (:step %)) events))

(deftest optimization-context-marks-model-steps-running-before-succeeded-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [request engine-request-gen]
                  (let [events (atom [])
                        _ (context/optimization-context request #(swap! events conj %))
                        events* @events
                        position (fn [pred] (first (keep-indexed #(when (pred %2) %1) events*)))
                        return-succeeded-at (position #(and (= :return-model (:step %))
                                                            (= :succeeded (:status %))))
                        encoding-at (position #(and (= :solve (:step %))
                                                    (= :running (:status %))
                                                    (= 0 (:percent %))))]
                    (and (= {:step :risk-model :status :running}
                            (select-keys (first events*) [:step :status]))
                         (= [:running :succeeded] (mapv :status (step-events events* :risk-model)))
                         (= [:running :succeeded] (mapv :status (step-events events* :return-model)))
                         (apply < (map :percent (step-events events* :risk-model)))
                         (apply < (map :percent (step-events events* :return-model)))
                         (some? encoding-at)
                         (< return-succeeded-at encoding-at)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private fetch-progress-callback
  @#'hyperopen.runtime.effect-adapters.portfolio-optimizer-pipeline/fetch-progress-callback)

(defn- fetch-store
  []
  (atom {:portfolio
         {:optimizer
          {:optimization-progress
           (progress/begin-progress
            {:run-id "run-fetch"
             :request {:universe [{:instrument-id "perp:BTC"}]}})}}}))

(defn- fetch-step
  [store]
  (get-in @store [:portfolio :optimizer :optimization-progress :steps 0]))

(def ^:private count-gen (gen/choose 0 300))

(def ^:private loading-payload-gen
  (gen/fmap (fn [[requested loaded total completed]]
              {:source :backend-api
               :status :loading
               :requested-count requested
               :loaded-count loaded
               :completed (min completed total)
               :total total
               :percent 0})
            (gen/tuple count-gen count-gen (gen/choose 1 5) (gen/choose 0 5))))

(def ^:private fetch-payload-gen
  (gen/one-of
   [(gen/fmap (fn [requested]
                {:source :backend-api :status :started :requested-count requested
                 :completed 0 :total 1 :percent 0})
              count-gen)
    loading-payload-gen
    (gen/fmap (fn [[requested usable fallback]]
                {:source :backend-api :status :succeeded :requested-count requested
                 :usable-count usable :fallback-asset-count fallback
                 :completed 1 :total 1 :percent 100})
              (gen/tuple count-gen count-gen (gen/choose 0 3)))
    (gen/fmap (fn [requested]
                {:source :backend-api :status :failed :requested-count requested
                 :completed 1 :total 1 :percent 100})
              count-gen)
    (gen/fmap (fn [[total completed]]
                {:source :info-endpoint :status :running
                 :completed (min completed total) :total total
                 :percent (if (pos? total) (* 100 (/ (min completed total) total)) 0)})
              (gen/tuple (gen/choose 0 6) (gen/choose 0 6)))
    (gen/fmap (fn [[total completed]]
                {:completed completed :total total
                 :percent (if (pos? total) (* 100 (/ (min completed total) total)) 0)})
              (gen/tuple (gen/choose 1 6) (gen/choose 0 6)))]))

(deftest fetch-progress-percent-never-moves-backwards-across-phases-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [payloads (gen/vector fetch-payload-gen 1 12)]
                  (let [store (fetch-store)
                        callback (fetch-progress-callback store "run-fetch")
                        percents (mapv (fn [payload]
                                         (callback payload)
                                         (:percent (fetch-step store)))
                                       payloads)]
                    (apply <= percents))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- plural-assets
  [n]
  (if (= 1 n) "asset" "assets"))

(deftest backend-chunk-loading-fills-the-fetch-bar-and-reports-loaded-assets-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [payload loading-payload-gen]
                  (let [store (fetch-store)
                        _ ((fetch-progress-callback store "run-fetch") payload)
                        {:keys [completed total loaded-count requested-count]} payload
                        step (fetch-step store)]
                    (and (= (+ 5 (* 90 (/ completed total))) (:percent step))
                         (str/starts-with? (:detail step)
                                           (str "backend API: " loaded-count "/" requested-count
                                                " " (plural-assets requested-count) ","))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest backend-success-holds-at-95-unless-a-fallback-takes-over-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [requested count-gen
                               fallback (gen/choose 0 4)
                               started-first? gen/boolean]
                  (let [store (fetch-store)
                        callback (fetch-progress-callback store "run-fetch")]
                    (when started-first?
                      (callback {:source :backend-api :status :started
                                 :requested-count requested :completed 0 :total 1 :percent 0}))
                    (callback {:source :backend-api :status :succeeded
                               :requested-count requested :usable-count requested
                               :fallback-asset-count fallback
                               :completed 1 :total 1 :percent 100})
                    (= (if (pos? fallback) 50 95) (:percent (fetch-step store))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private step-row
  @#'hyperopen.views.portfolio.optimize.optimization-progress-panel/step-row)

(defn- bar-node
  [row]
  (hiccup/find-first-node row #(some? (get-in % [1 :style :width]))))

(deftest progress-step-bars-keep-a-visible-animated-sliver-while-running-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [idx (gen/choose 0 5)
                               step-id step-id-gen
                               status (gen/elements [:pending :running :succeeded :failed])
                               percent percent-gen]
                  (let [row (step-row idx {:id step-id :label "step" :status status
                                           :percent percent})
                        bar (bar-node row)
                        clamped (clamped-reference percent)
                        classes (hiccup/node-class-set bar)]
                    (and (= (str (if (= :running status) (max clamped 3) clamped) "%")
                            (get-in bar [1 :style :width]))
                         (contains? classes "transition-[width]")
                         (= (= :running status) (contains? classes "animate-pulse"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
