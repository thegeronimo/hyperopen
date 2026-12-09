(ns hyperopen.portfolio.optimizer.application.return-inputs-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.return-inputs :as return-inputs]
            [hyperopen.portfolio.optimizer.black-litterman-actions.editor-model :as bl-editor-model]
            [hyperopen.portfolio.optimizer.coercion :as coercion]))

(def ^:private year-days
  365.2425)

(def ^:private id-pool
  ["perp:BTC" "perp:ETH" "perp:SOL"])

(defn- near?
  [expected actual]
  (and (number? actual)
       (or (= expected actual)
           (< (js/Math.abs (- expected actual))
              (* 1e-9 (max 1 (js/Math.abs expected)))))))

(defn- mean
  [values]
  (/ (reduce + 0 values) (count values)))

(def ^:private simple-return-gen
  (gen/fmap #(/ % 1000) (gen/choose -450 450)))

(def ^:private black-litterman-request-gen
  (gen/let [ids (gen/fmap (comp vec distinct) (gen/vector (gen/elements id-pool) 1 3))
            series-length (gen/choose 2 8)
            series (gen/vector (gen/vector simple-return-gen series-length) (count ids))
            periods-per-year (gen/choose 1 365)
            view-specs (gen/vector (gen/tuple (gen/elements ids)
                                              (gen/fmap #(/ % 100) (gen/choose -90 90))
                                              (gen/elements [0.25 0.5 0.75 0.9]))
                                   0 2)
            prior-raw (gen/vector (gen/choose 1 100) (count ids))]
    (let [series-by-id (zipmap ids series)
          prior-total (reduce + prior-raw)
          views (vec (map-indexed (fn [idx [id view-return confidence]]
                                    {:id (str "view-" idx)
                                     :kind :absolute
                                     :instrument-id id
                                     :return view-return
                                     :confidence confidence
                                     :confidence-variance (max 0.000001 (- 1 confidence))
                                     :weights {id 1}})
                                  view-specs))]
      {:ids ids
       :series-by-id series-by-id
       :periods-per-year periods-per-year
       :request {:universe (mapv (fn [id] {:instrument-id id}) ids)
                 :return-model {:kind :black-litterman
                                :views views}
                 :risk-model {:kind :sample-covariance}
                 :periods-per-year periods-per-year
                 :history {:return-series-by-instrument series-by-id}
                 :black-litterman-prior {:source :market-cap
                                         :weights-by-instrument
                                         (zipmap ids (map #(/ % prior-total) prior-raw))}}})))

(defn- inputs-for
  [request]
  (return-inputs/readiness-inputs-by-instrument {:status :ready :request request}))

(deftest black-litterman-prefill-equals-annualized-historical-mean-baseline-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [ids series-by-id periods-per-year request]} black-litterman-request-gen]
                  (let [inputs (inputs-for request)
                        historical-inputs (inputs-for (assoc request :return-model {:kind :historical-mean}))
                        viewless-inputs (inputs-for (assoc-in request [:return-model :views] []))]
                    (and (= (set ids) (set (keys inputs)))
                         (every? (fn [id]
                                   (near? (* periods-per-year (mean (get series-by-id id)))
                                          (get inputs id)))
                                 ids)
                         (every? (fn [id]
                                   (and (near? (get historical-inputs id) (get inputs id))
                                        (near? (get viewless-inputs id) (get inputs id))))
                                 ids)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private interval-gen
  (gen/fmap (fn [hundredths-of-day]
              (let [dt-days (/ hundredths-of-day 100)]
                {:dt-days dt-days
                 :dt-years (/ dt-days year-days)}))
            (gen/choose 1 300)))

(def ^:private interval-history-gen
  (gen/let [observations (gen/vector (gen/tuple simple-return-gen interval-gen) 1 6)
            periods-per-year (gen/choose 1 365)
            return-model-kind (gen/elements [:black-litterman :historical-mean])]
    {:series (mapv first observations)
     :intervals (mapv second observations)
     :periods-per-year periods-per-year
     :return-model-kind return-model-kind}))

(defn- geometric-annualized
  [series intervals]
  (let [log-growth (reduce + 0 (map #(js/Math.log (+ 1 %)) series))
        years (reduce + 0 (map :dt-years intervals))]
    (- (js/Math.exp (/ log-growth years)) 1)))

(deftest interval-prefill-compounds-sub-daily-observations-over-elapsed-time-property-test
  (let [id "vault:0xdfc24b077bc1425ad1dea75bcb6f8158e10df303"
        result (tc/quick-check
                150
                (prop/for-all [{:keys [series intervals periods-per-year return-model-kind]} interval-history-gen]
                  (let [inputs (inputs-for
                                {:universe [{:instrument-id id}]
                                 :return-model {:kind return-model-kind :views []}
                                 :risk-model {:kind :sample-covariance}
                                 :periods-per-year periods-per-year
                                 :history {:return-series-by-instrument {id (into [0] series)}
                                           :expected-return-series-by-instrument {id series}
                                           :expected-return-intervals-by-instrument {id intervals}}
                                 :black-litterman-prior {:source :market-cap
                                                         :weights-by-instrument {id 1}}})]
                    (near? (geometric-annualized series intervals) (get inputs id)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private readiness-status-gen
  (gen/elements [:ready :blocked :incomplete-history :history-loading :holdings-loading nil]))

(def ^:private readiness-reason-gen
  (gen/elements [nil :history-loading :incomplete-history :no-eligible-history
                 :missing-universe :holdings-loading]))

(deftest prefill-ignores-readiness-status-whenever-a-request-exists-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [ids request]} black-litterman-request-gen
                               status readiness-status-gen
                               reason readiness-reason-gen]
                  (let [readiness (cond-> {:status status :request request}
                                    reason (assoc :reason reason))
                        inputs (return-inputs/readiness-inputs-by-instrument readiness)]
                    (and (= (set ids) (set (keys inputs)))
                         (= (inputs-for request) inputs)
                         (= {} (return-inputs/readiness-inputs-by-instrument
                                (dissoc readiness :request)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- daily-candles
  [closes]
  (mapv (fn [idx close]
          {:time (* 1000 (inc idx)) :close (str close)})
        (range)
        closes))

(def ^:private editor-state-gen
  (gen/let [ids (gen/fmap (comp vec distinct) (gen/vector (gen/elements id-pool) 1 3))
            closes (gen/vector (gen/vector (gen/choose 50 150) 6) (count ids))
            view-specs (gen/vector (gen/tuple (gen/elements ids)
                                              (gen/fmap #(/ % 100) (gen/choose -90 90)))
                                   1 2)]
    (let [views (vec (map-indexed (fn [idx [id view-return]]
                                    {:id (str "view-" idx)
                                     :kind :absolute
                                     :instrument-id id
                                     :return view-return
                                     :confidence-level :high
                                     :confidence 0.75
                                     :confidence-variance 0.25
                                     :weights {id 1}})
                                  view-specs))]
      {:portfolio
       {:optimizer
        {:draft {:id "draft-editor-prefill"
                 :universe (mapv (fn [id] {:instrument-id id :market-type :perp :coin (subs id 5)}) ids)
                 :objective {:kind :max-sharpe}
                 :return-model {:kind :black-litterman :views views}
                 :risk-model {:kind :sample-covariance}
                 :constraints {:long-only? true}}
         :history-data {:candle-history-by-coin (zipmap (map #(subs % 5) ids)
                                                        (map daily-candles closes))
                        :funding-history-by-coin {}}
         :runtime {:as-of-ms 7000}}}
       :portfolio-ui
       {:optimizer
        {:black-litterman-editor
         {:selected-kind :absolute
          :drafts {:absolute {:instrument-id (first ids)
                              :return-text ""
                              :return-text-touched? false
                              :confidence :medium
                              :horizon :3m
                              :notes ""}}
          :errors {}}}}})))

(defn- editor-prefill-text
  [state]
  (get-in (bl-editor-model/editor-view-result state) [:draft :return-text]))

(deftest editor-return-prefill-uses-baseline-not-black-litterman-posterior-property-test
  (let [result (tc/quick-check
                80
                (prop/for-all [state editor-state-gen]
                  (let [bl-text (editor-prefill-text state)
                        baseline-text (editor-prefill-text
                                       (assoc-in state
                                                 [:portfolio :optimizer :draft :return-model]
                                                 {:kind :historical-mean}))]
                    (and (string? bl-text)
                         (some? (coercion/parse-percent-text bl-text))
                         (= baseline-text bl-text)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
