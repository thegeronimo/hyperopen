(ns hyperopen.portfolio.optimizer.domain.diagnostics-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.view-model.rebalance :as rebalance]
            [hyperopen.portfolio.optimizer.domain.diagnostics :as diagnostics]
            [hyperopen.views.portfolio.optimize.results-diagnostics-rail :as rail]
            [hyperopen.views.portfolio.optimize.target-exposure-table :as table]))

(def ^:private day-ms
  (* 24 60 60 1000))

(def ^:private solver-noise-gen
  (gen/fmap #(* % 1e-9) (gen/choose -900 900)))

(def ^:private bounded-instrument-gen
  (gen/let [lower-cents (gen/choose -100 0)
            width-cents (gen/choose 1 100)
            role (gen/elements [:at-lower :at-upper :interior])
            noise solver-noise-gen
            fraction (gen/choose 10 90)]
    (let [lower (/ lower-cents 100)
          upper (+ lower (/ width-cents 100))
          weight (case role
                   :at-lower (+ lower noise)
                   :at-upper (+ upper noise)
                   :interior (+ lower (* (/ fraction 100) (- upper lower))))]
      {:lower lower :upper upper :role role :weight weight})))

(def ^:private bounded-book-gen
  (gen/vector bounded-instrument-gen 1 6))

(defn- expected-bindings
  [ids instruments]
  (vec (keep (fn [[id {:keys [role lower upper]}]]
               (case role
                 :at-lower {:instrument-id id :constraint :lower-bound :bound lower}
                 :at-upper {:instrument-id id :constraint :upper-bound :bound upper}
                 nil))
             (map vector ids instruments))))

(deftest binding-constraints-absorb-solver-noise-and-never-flag-interior-weights-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [instruments bounded-book-gen]
                  (let [n (count instruments)
                        ids (mapv #(str "asset-" %) (range n))
                        diagnostics (diagnostics/portfolio-diagnostics
                                     {:instrument-ids ids
                                      :current-weights (vec (repeat n 0))
                                      :target-weights (mapv :weight instruments)
                                      :lower-bounds (mapv :lower instruments)
                                      :upper-bounds (mapv :upper instruments)
                                      :covariance (mapv (fn [i]
                                                          (mapv #(if (= i %) 0.1 0) (range n)))
                                                        (range n))})]
                    (= (expected-bindings ids instruments)
                       (mapv #(dissoc % :weight) (:binding-constraints diagnostics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private binding-entry-gen
  (gen/one-of
   [(gen/return {:constraint :lower-bound :bound 0})
    (gen/return {:constraint :upper-bound :bound 0})
    (gen/fmap (fn [cents] {:constraint :upper-bound :bound (/ cents 100)})
              (gen/such-that #(not (zero? %)) (gen/choose -100 100)))
    (gen/return {:constraint :upper-bound})]))

(def ^:private exposure-leg-gen
  (gen/let [asset (gen/elements ["MU" "AAPL" "SAND" "BTC"])
            entries (gen/vector binding-entry-gen 0 2)
            target (gen/choose -50 50)]
    {:asset asset :entries entries :target (/ target 100)}))

(defn- leg-kind
  [entries]
  (when (seq entries)
    (if (some #(= 0 (:bound %)) entries) :floored :capped)))

(defn- group-kind
  [kinds]
  (cond
    (some #{:capped} kinds) :capped
    (some #{:floored} kinds) :floored
    :else nil))

(defn- legs->result
  [legs]
  (let [ids (mapv #(str "leg-" %) (range (count legs)))]
    {:ids ids
     :result {:instrument-ids ids
              :current-weights (vec (repeat (count legs) 0))
              :target-weights (mapv :target legs)
              :labels-by-instrument (zipmap ids (map :asset legs))
              :diagnostics {:binding-constraints
                            (vec (mapcat (fn [id {:keys [entries]}]
                                           (map #(assoc % :instrument-id id) entries))
                                         ids
                                         legs))}
              :rebalance-preview {:capital-usd 10000}}}))

(defn- binding-badges
  [hiccup]
  (->> (tree-seq coll? seq hiccup)
       (filter #(and (vector? %)
                     (map? (second %))
                     (contains? (second %) :data-binding-kind)
                     (= :span (first %))))
       (mapv (fn [node] [(get-in node [1 :data-binding-kind]) (last node)]))))

(deftest zero-bound-bindings-read-as-floored-and-any-cap-wins-the-group-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [legs (gen/vector exposure-leg-gen 1 6)]
                  (let [{:keys [ids result]} (legs->result legs)
                        model (rebalance/target-exposure-table-model result)
                        rows-by-id (into {} (map (juxt :instrument-id identity)) (:rows model))
                        expected-leg-kinds (zipmap ids (map (comp leg-kind :entries) legs))
                        expected-group-kinds (reduce (fn [acc [id {:keys [asset]}]]
                                                       (update acc asset (fnil conj [])
                                                               (get expected-leg-kinds id)))
                                                     {}
                                                     (map vector ids legs))]
                    (and (every? (fn [id]
                                   (let [row (get rows-by-id id)
                                         kind (get expected-leg-kinds id)
                                         rendered (#'table/exposure-row {:max-delta 1 :result result} row)]
                                     (and (= kind (:binding-kind row))
                                          (= (some-> kind name)
                                             (get-in rendered [1 :data-binding-kind])))))
                                 ids)
                         (every? (fn [group]
                                   (let [kind (group-kind (get expected-group-kinds (:asset group)))
                                         badges (binding-badges
                                                 (#'table/exposure-group-row
                                                  {:max-delta 1 :result result}
                                                  group))]
                                     (and (= kind (:binding-kind group))
                                          (= (if kind
                                               [[(name kind) (name kind)]]
                                               [])
                                             badges))))
                                 (:groups model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private history-summary-gen
  (gen/let [stale? gen/boolean
            observations (gen/choose 0 400)
            age-days (gen/choose 0 60)
            age-hours (gen/choose 0 23)
            limiter (gen/elements [nil "perp:IMX" "perp:BTC"])
            reason (gen/elements [:ends-earlier :starts-later :fewest-return-observations])]
    (cond-> {:stale? stale?
             :return-observations observations
             :age-ms (+ (* age-days day-ms) (* age-hours 3600000))}
      limiter (assoc :limiting-instrument-id limiter :limiting-reason reason))))

(def ^:private limiter-display-labels
  {"perp:IMX" "IMX" "perp:BTC" "BTC"})

(def ^:private limiter-reason-phrases
  {:ends-earlier "ends earlier than the rest"
   :starts-later "starts later than the rest"
   :fewest-return-observations "has the fewest usable return observations"})

(defn- expected-limiter-sentence
  [{:keys [limiting-instrument-id limiting-reason]}]
  (when limiting-instrument-id
    (str (get limiter-display-labels limiting-instrument-id)
         " "
         (get limiter-reason-phrases limiting-reason)
         ".")))

(deftest stale-shared-window-always-escalates-the-history-trust-card-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [summary history-summary-gen]
                  (let [stale? (:stale? summary)
                        thin? (< (:return-observations summary) 30)
                        context {:labels-by-instrument {"perp:IMX" "IMX"}}
                        subtext (rail/history-window-subtext context summary)
                        fresh-subtext (rail/history-window-subtext context
                                                                   (assoc summary :stale? false))
                        days (js/Math.round (/ (:age-ms summary) day-ms))]
                    (and (= (if (or stale? thin?) :caution :ok)
                            (rail/history-window-status summary))
                         (not (str/includes? subtext "perp:"))
                         (if-let [sentence (expected-limiter-sentence summary)]
                           (= sentence fresh-subtext)
                           true)
                         (if stale?
                           (and (str/ends-with? subtext fresh-subtext)
                                (str/includes? subtext
                                               (str days " " (if (= 1 days) "day" "days")
                                                    " before the run date")))
                           (= fresh-subtext subtext))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- daily-candles
  [count* base]
  (mapv (fn [idx]
          {:time (* idx day-ms)
           :close (str (+ base idx))})
        (range count*)))

(defn- freshness-state
  [as-of-ms stale-after-ms]
  {:portfolio
   {:optimizer
    {:draft
     {:universe [{:instrument-id "perp:BTC" :market-type :perp :coin "BTC"}
                 {:instrument-id "perp:ETH" :market-type :perp :coin "ETH"}]
      :objective {:kind :minimum-variance}
      :return-model {:kind :historical-mean}
      :risk-model {:kind :diagonal-shrink}
      :constraints {:long-only? true}}
     :runtime {:as-of-ms as-of-ms
               :stale-after-ms stale-after-ms
               :funding-periods-per-year 1095}
     :history-data
     {:candle-history-by-coin
      {"BTC" (daily-candles 60 100)
       "ETH" (daily-candles 60 2000)}
      :funding-history-by-coin {}}}}})

(def ^:private seven-days-ms
  (* 7 day-ms))

(deftest missing-runtime-threshold-defaults-to-a-week-of-staleness-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [age-hours (gen/choose 0 (* 30 24))
                               override-days (gen/one-of [(gen/return nil)
                                                          (gen/choose 1 40)])]
                  (let [as-of-ms (+ (* 59 day-ms) (* age-hours 3600000))
                        override-ms (when override-days (* override-days day-ms))
                        freshness (get-in (setup-readiness/build-readiness
                                           (freshness-state as-of-ms override-ms))
                                          [:request :history :freshness])
                        age-ms (- as-of-ms (:latest-common-ms freshness))]
                    (and (number? (:latest-common-ms freshness))
                         (= (> age-ms (or override-ms seven-days-ms))
                            (:stale? freshness))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
