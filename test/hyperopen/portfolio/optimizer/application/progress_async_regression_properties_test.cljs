(ns hyperopen.portfolio.optimizer.application.progress-async-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check.generators :as gen]
            [hyperopen.portfolio.optimizer.application.engine :as engine]
            [hyperopen.portfolio.optimizer.application.engine.solve :as solve]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.portfolio.optimizer.infrastructure.history-api-v2-client :as history-api-v2-client]
            [hyperopen.portfolio.optimizer.infrastructure.history-client :as history-client]
            [hyperopen.test-support.async :as async-support]))

(defn- check-async-property!
  [done case-count generator run-case]
  (let [cases (gen/sample generator case-count)]
    (-> (reduce (fn [chain value]
                  (.then chain
                         (fn [failures]
                           (-> (run-case value)
                               (.then (fn [ok?]
                                        (if (true? ok?)
                                          failures
                                          (conj failures value))))))))
                (js/Promise.resolve [])
                cases)
        (.then (fn [failures]
                 (is (= case-count (count cases)))
                 (is (empty? failures) (pr-str (first failures)))
                 (done)))
        (.catch (async-support/unexpected-error done)))))

(defn- non-decreasing?
  [values]
  (every? (fn [[a b]] (<= a b)) (partition 2 1 values)))

(defn- stub-problems
  [n]
  (mapv (fn [idx] {:kind :stub-qp :index idx}) (range n)))

(defn- stub-solve-problem
  [problem]
  {:status :solved :index (:index problem)})

(deftest solve-plan-progress-starts-at-the-solve-floor-and-ends-succeeded-property-test
  (async done
    (check-async-property!
     done
     100
     (gen/choose 1 60)
     (fn [problem-count]
       (let [events (atom [])]
         (-> (solve/solve-plan-async {:problems (stub-problems problem-count)}
                                     stub-solve-problem
                                     #(swap! events conj %))
             (.then (fn [results]
                      (let [events* @events]
                        (and (= problem-count (count results))
                             (= (mapv (fn [done]
                                        {:step :solve
                                         :status (if (= done problem-count) :succeeded :running)
                                         :percent (max solve/solve-start-percent
                                                       (* 100 (/ done problem-count)))
                                         :detail (str done "/" problem-count " problems")})
                                      (range 1 (inc problem-count)))
                                events*)
                             (every? #(<= solve/solve-start-percent (:percent %)) events*)
                             (non-decreasing? (map :percent events*))))))))))))

(def ^:private frontier-plans-gen
  (gen/fmap (fn [[constrained unconstrained]]
              (cond-> {}
                constrained (assoc :constrained {:problems (stub-problems constrained)})
                unconstrained (assoc :unconstrained {:problems (stub-problems unconstrained)})))
            (gen/tuple (gen/one-of [(gen/return nil) (gen/choose 0 30)])
                       (gen/one-of [(gen/return nil) (gen/choose 0 30)]))))

(deftest frontier-sweep-reports-each-solved-point-up-to-the-sweep-span-property-test
  (async done
    (check-async-property!
     done
     100
     frontier-plans-gen
     (fn [plans]
       (let [events (atom [])
             total (reduce + 0 (map (comp count :problems) (vals plans)))]
         (-> (solve/solve-display-frontier-plans-async plans
                                                       stub-solve-problem
                                                       #(swap! events conj %))
             (.then (fn [results-by-mode]
                      (and (= (set (keys plans)) (set (keys results-by-mode)))
                           (= (if (pos? total)
                                (mapv (fn [done]
                                        {:step :frontier
                                         :status :running
                                         :percent (* solve/frontier-sweep-percent-span
                                                     (/ done total))
                                         :detail (str done "/" total " points")})
                                      (range 0 (inc total)))
                                [])
                              @events))))))))))

(defn- api-universe
  [n]
  (mapv (fn [idx]
          {:instrument-id (str "perp:A" idx)
           :market-type :perp
           :coin (str "A" idx)
           :optimizer-history/instrument-id (str "hl:perp:A" idx)})
        (range n)))

(defn- json-response
  [payload]
  #js {:ok true
       :status 200
       :json (fn [] (js/Promise.resolve (clj->js payload)))})

(defn- echo-history-fetch
  [_url init]
  (let [body (js->clj (js/JSON.parse (aget init "body")))
        instrument-ids (map #(get % "instrument_id") (get body "instruments"))]
    (js/Promise.resolve
     (json-response
      {:contract_version "optimizer-history-api-v2"
       :request_id "rid-progress"
       :dataset_version "dv-progress"
       :status "ok"
       :common_calendar [1000 2000]
       :return_calendar [2000]
       :series_by_instrument
       (into {}
             (map (fn [instrument-id]
                    [instrument-id {:instrument_id instrument-id
                                    :lineage_kind "native"
                                    :series_kind "market_price"
                                    :points [{:time_ms 1000 :close 100 :return nil}
                                             {:time_ms 2000 :close 110 :return 0.1}]
                                    :funding {:status "available" :annualized_carry 0.01}
                                    :warnings []}]))
             instrument-ids)
       :warnings []}))))

(defn- chunk-count
  [n]
  (max 1 (js/Math.ceil (/ n history-api-v2-client/max-instruments-per-history-request))))

(deftest history-bundle-reports-progress-after-every-chunk-property-test
  (async done
    (check-async-property!
     done
     50
     (gen/choose 1 260)
     (fn [n]
       (let [events (atom [])]
         (-> (history-api-v2-client/request-history-bundle!
              {:fetch-fn echo-history-fetch
               :base-url "https://history.test"
               :request-id (fn [] "rid-progress")
               :request-timeout-ms 0
               :on-chunk-progress #(swap! events conj %)}
              {:bars 30 :interval :1d :universe (api-universe n)})
             (.then (fn [_body]
                      (let [chunks (chunk-count n)
                            events* @events]
                        (and (= (vec (range 1 (inc chunks))) (mapv :completed events*))
                             (every? #(= chunks (:total %)) events*)
                             (every? #(= n (:requested-count %)) events*)
                             (non-decreasing? (map :loaded-count events*))
                             (= n (:loaded-count (last events*)))))))))))))

(deftest history-client-forwards-chunk-progress-as-backend-loading-events-property-test
  (async done
    (check-async-property!
     done
     50
     (gen/choose 1 230)
     (fn [n]
       (let [events (atom [])
             finish (fn [_]
                      (let [backend (filterv #(= :backend-api (:source %)) @events)
                            loading (filterv #(= :loading (:status %)) backend)
                            chunks (chunk-count n)]
                        (and (= :started (:status (first backend)))
                             (= (vec (range 1 (inc chunks))) (mapv :completed loading))
                             (every? #(= chunks (:total %)) loading)
                             (every? #(= n (:requested-count %)) loading)
                             (= (mapv #(* 100 (/ (:completed %) chunks)) loading)
                                (mapv :percent loading))
                             (= n (:loaded-count (last loading))))))]
         (-> (history-client/request-history-bundle!
              {:optimizer-history-api {:enabled? true
                                       :base-url "https://history.test"
                                       :fallback-to-legacy? false
                                       :request-timeout-ms 0}
               :fetch-fn echo-history-fetch
               :request-id (fn [] "rid-progress")
               :on-progress #(swap! events conj %)}
              {:universe (api-universe n) :bars 30 :interval :1d :now-ms 2000})
             (.then finish finish)))))))

(def ^:private close-series-gen
  (gen/vector (gen/choose 50 150) 4 8))

(defn- closes->candles
  [closes]
  (vec (map-indexed (fn [idx close] {:time-ms (* 100 idx) :close (str close)}) closes)))

(defn- engine-request
  [[btc eth objective-kind]]
  (fixtures/sample-engine-request
   {:draft (fixtures/sample-draft
            {:id "async-progress-property"
             :universe [{:instrument-id "perp:BTC" :market-type :perp :coin "BTC"}
                        {:instrument-id "perp:ETH" :market-type :perp :coin "ETH"}]
             :return-model {:kind :historical-mean}
             :risk-model {:kind :sample-covariance}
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

(defn- equal-weight-solve
  [problem]
  (let [n (max 1 (count (:instrument-ids problem)))]
    (js/Promise.resolve {:status :solved
                         :solver :progress-property-solver
                         :weights (vec (repeat n (/ 1 n)))})))

(defn- events-for
  [events step]
  (filterv #(= step (:step %)) events))

(defn- engine-progress-ok?
  [events]
  (let [solve-events (events-for events :solve)
        handed-off (drop-while #(not (re-matches #"\d+ problems" (str (:detail %))))
                               solve-events)
        frontier-events (events-for events :frontier)]
    (and (seq handed-off)
         (pos? (:percent (first handed-off)))
         (every? #(<= solve/solve-start-percent (:percent %)) handed-off)
         (non-decreasing? (map :percent solve-events))
         (= :succeeded (:status (last solve-events)))
         (some #(re-matches #"([1-9]\d*)/\1 points" (str (:detail %))) frontier-events)
         (non-decreasing? (map :percent frontier-events))
         (= :succeeded (:status (last frontier-events)))
         (= [:running :succeeded] (mapv :status (events-for events :diagnostics))))))

(deftest run-optimization-async-streams-solve-frontier-and-diagnostics-progress-property-test
  (async done
    (check-async-property!
     done
     60
     (gen/tuple close-series-gen
                close-series-gen
                (gen/elements [:minimum-variance :max-sharpe]))
     (fn [request-spec]
       (let [events (atom [])]
         (-> (engine/run-optimization-async
              (engine-request request-spec)
              {:solve-problem equal-weight-solve
               :on-progress #(swap! events conj %)})
             (.then (fn [result]
                      (and (= :solved (:status result))
                           (engine-progress-ok? @events))))))))))
