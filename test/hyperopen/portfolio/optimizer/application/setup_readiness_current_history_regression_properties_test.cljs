(ns hyperopen.portfolio.optimizer.application.setup-readiness-current-history-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [clojure.test.check.random :as random]
            [clojure.test.check.rose-tree :as rose]
            [hyperopen.portfolio.optimizer.application.engine :as engine]
            [hyperopen.portfolio.optimizer.application.engine.context :as context]
            [hyperopen.portfolio.optimizer.application.engine.payload :as payload]
            [hyperopen.portfolio.optimizer.application.engine.solve :as solve]
            [hyperopen.portfolio.optimizer.application.progress :as progress]
            [hyperopen.portfolio.optimizer.application.request-builder :as request-builder]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer.history :as history-adapter]))

(def ^:private coin-pool
  ["BTC" "ETH" "SOL" "DOGE" "AVAX" "LINK" "ARB" "OP"])

(def ^:private id-pool
  (mapv #(str "perp:" %) coin-pool))

(def ^:private id-subset-gen
  (gen/fmap #(vec (distinct %)) (gen/vector (gen/elements id-pool) 0 8)))

(def ^:private non-empty-id-subset-gen
  (gen/fmap #(vec (distinct %)) (gen/vector (gen/elements id-pool) 1 8)))

(defn- as-instruments
  [ids]
  (mapv (fn [id] {:instrument-id id}) ids))

(def ^:private load-needed-case-gen
  (gen/hash-map :runnable? gen/boolean
                :current id-subset-gen
                :selected id-subset-gen
                :eligible id-subset-gen
                :requested (gen/one-of [(gen/return nil) id-subset-gen])
                :history? (gen/frequency [[9 (gen/return true)] [1 (gen/return false)]])))

(defn- readiness-from-case
  [{:keys [runnable? current selected eligible requested history?]}]
  {:runnable? runnable?
   :request {:requested-universe (as-instruments selected)
             :current-portfolio-universe (as-instruments current)
             :current-portfolio-history
             (when history?
               (cond-> {:eligible-instruments (as-instruments eligible)}
                 (some? requested) (assoc :requested-instrument-ids requested)))}})

(defn- load-needed?
  [c]
  (boolean (setup-readiness/current-portfolio-history-load-needed? (readiness-from-case c))))

(deftest load-never-needed-when-not-runnable-or-without-holdings-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [c load-needed-case-gen]
                  (and (false? (load-needed? (assoc c :runnable? false)))
                       (false? (load-needed? (assoc c :current []))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest growing-selection-eligible-or-requested-never-demands-a-reload-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [c load-needed-case-gen
                               extra non-empty-id-subset-gen
                               field (gen/elements [:selected :eligible :requested])]
                  (let [grown (update c field #(vec (distinct (concat % extra))))]
                    (or (load-needed? c)
                        (not (load-needed? grown))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest requesting-or-selecting-every-holding-never-demands-a-reload-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [c load-needed-case-gen]
                  (let [all-requested (assoc c
                                             :history? true
                                             :requested (vec (distinct (concat (:requested c)
                                                                               (:current c)))))
                        all-selected (assoc c :selected (vec (distinct (concat (:selected c)
                                                                               (:current c)))))]
                    (and (false? (load-needed? all-requested))
                         (false? (load-needed? all-selected))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest holding-outside-selection-and-fetched-history-demands-a-reload-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [c load-needed-case-gen
                               fresh (gen/elements id-pool)]
                  (let [without-fresh (fn [ids] (some->> ids (remove #{fresh}) vec))
                        c* (-> c
                               (assoc :runnable? true)
                               (update :current #(vec (distinct (conj % fresh))))
                               (update :selected without-fresh)
                               (update :eligible without-fresh)
                               (update :requested without-fresh))]
                    (true? (load-needed? c*)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest holdings-split-between-selection-and-current-bundle-still-demand-a-reload-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [ids (gen/vector-distinct (gen/elements id-pool) {:min-elements 2 :max-elements 8})
                               split (gen/choose 1 7)
                               requested? gen/boolean]
                  (let [cut (min split (dec (count ids)))
                        selected-part (subvec ids 0 cut)
                        covered-part (subvec ids cut)]
                    (true? (load-needed? {:runnable? true
                                          :current ids
                                          :selected selected-part
                                          :eligible (if requested? [] covered-part)
                                          :requested (when requested? covered-part)
                                          :history? true})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- shrink-async-failure!
  [check! tree budget]
  (let [children (vec (take 40 (rose/children tree)))]
    (letfn [(try-child [i]
              (if (or (>= i (count children)) (neg? budget))
                (js/Promise.resolve (rose/root tree))
                (let [child (nth children i)]
                  (-> (check! (rose/root child))
                      (.then (fn [ok?]
                               (if ok?
                                 (try-child (inc i))
                                 (shrink-async-failure! check! child (dec budget)))))))))]
      (try-child 0))))

(defn- async-quick-check!
  [num-tests generator check!]
  (let [seed (.now js/Date)
        rngs (vec (random/split-n (random/make-random seed) num-tests))
        check* (fn [value]
                 (-> (js/Promise.resolve nil)
                     (.then (fn [_] (check! value)))
                     (.then boolean)
                     (.catch (constantly false))))]
    (letfn [(trial [i]
              (if (>= i num-tests)
                (js/Promise.resolve {:pass? true :num-tests num-tests :seed seed})
                (let [tree (gen/call-gen generator (nth rngs i) (mod i 200))]
                  (-> (check* (rose/root tree))
                      (.then (fn [ok?]
                               (if ok?
                                 (trial (inc i))
                                 (-> (shrink-async-failure! check* tree 200)
                                     (.then (fn [smallest]
                                              {:pass? false
                                               :seed seed
                                               :fail [(rose/root tree)]
                                               :shrunk {:smallest [smallest]}}))))))))))]
      (trial 0))))

(defn- perp-instrument
  [id]
  {:instrument-id id :market-type :perp :coin (subs id 5)})

(def ^:private two-point-candles
  [{:time 1000 :close "100"} {:time 2000 :close "110"}])

(defn- bundle-for
  [usable-ids universe]
  {:candle-history-by-coin (into {}
                                 (comp (filter #(contains? usable-ids (:instrument-id %)))
                                       (map (fn [{:keys [coin]}] [coin two-point-candles])))
                                 universe)
   :funding-history-by-coin {}})

(defn- stub-history-env
  [usable-ids current-fails?]
  (let [calls (atom 0)]
    {:request-history-bundle!
     (fn [_deps request]
       (let [n (swap! calls inc)]
         (if (and current-fails? (= 2 n))
           (js/Promise.reject (js/Error. "current fetch failed"))
           (js/Promise.resolve (bundle-for usable-ids (:universe request))))))}))

(defn- engine-request-for
  [selected-ids current-ids history-data]
  (request-builder/build-engine-request
   {:draft {:universe (mapv perp-instrument selected-ids)
            :objective {:kind :minimum-variance}
            :return-model {:kind :historical-mean}
            :risk-model {:kind :diagonal-shrink}
            :constraints {:long-only? true}}
    :current-portfolio {:exposures (mapv (fn [id] (assoc (perp-instrument id) :weight 0.1))
                                         current-ids)}
    :history-data history-data
    :as-of-ms 2500
    :stale-after-ms 5000
    :funding-periods-per-year 1095}))

(def ^:private fetched-holdings-case-gen
  (gen/hash-map :selected non-empty-id-subset-gen
                :current non-empty-id-subset-gen
                :usable id-subset-gen
                :current-fails? (gen/frequency [[3 (gen/return false)] [1 (gen/return true)]])))

(defn- fetched-holdings-skip-reload!
  [{:keys [selected current usable current-fails?]}]
  (-> (#'history-adapter/request-history-bundle!
       (stub-history-env (set usable) current-fails?)
       nil
       {:universe (mapv perp-instrument selected)
        :current-portfolio-universe (mapv perp-instrument current)})
      (.then (fn [history-data]
               (let [needed? (fn [current-ids]
                               (boolean
                                (setup-readiness/current-portfolio-history-load-needed?
                                 {:runnable? true
                                  :request (engine-request-for selected current-ids history-data)})))
                     outside-selection? (not (every? (set selected) current))]
                 (and (= (and current-fails? outside-selection?) (needed? current))
                      (true? (needed? (conj current "perp:FRESH")))))))))

(deftest fetched-holdings-skip-reload-unless-the-fetch-failed-or-a-holding-is-new-property-test
  (async done
    (-> (async-quick-check! 150 fetched-holdings-case-gen fetched-holdings-skip-reload!)
        (.then (fn [result]
                 (is (true? (:pass? result)) (pr-str (:shrunk result)))
                 (done))))))

(def ^:private progress-request-gen
  (gen/hash-map :requested-universe (gen/fmap as-instruments id-subset-gen)
                :objective (gen/hash-map :kind (gen/elements [:minimum-variance :max-sharpe :target-return
                                                              :target-volatility :equal-risk
                                                              :inverse-volatility nil])
                                         :frontier-points (gen/one-of [(gen/return nil)
                                                                       (gen/choose 2 80)]))
                :return-model (gen/hash-map :kind (gen/elements [:historical-mean :ew-mean
                                                                 :black-litterman nil]))
                :risk-model (gen/hash-map :kind (gen/elements [:ledoit-wolf :diagonal-shrink
                                                               :sample-covariance nil]))))

(deftest progress-panel-lists-frontier-before-final-diagnostics-step-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [request progress-request-gen]
                  (let [ids (mapv :id (progress/default-steps request))
                        position (zipmap ids (range))]
                    (and (= :diagnostics (peek ids))
                         (< (position :frontier) (position :diagnostics))
                         (= (count ids) (count (distinct ids)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- settled
  [value]
  (js-obj "then" (fn [f]
                   (let [r (f value)]
                     (if (and (some? r) (fn? (unchecked-get r "then")))
                       r
                       (settled r))))
          "catch" (fn [_] (settled value))))

(defn- engine-progress-events
  [{:keys [frontier-count display-plans? solve-events]}]
  (let [events (atom [])
        on-progress #(swap! events conj %)
        emit-solve-events! (fn [] (dotimes [i solve-events]
                                    (on-progress {:step :solve :status :running :percent i})))]
    (with-redefs [context/optimization-context
                  (let [ctx {:solver-plan {:status :ok :problems []}
                             :display-frontier-plans (when display-plans? [{:id :plan}])}]
                    (fn ([_] ctx) ([_ _] ctx)))
                  solve/solve-plan-async
                  (fn ([_ _] (settled [])) ([_ _ _] (emit-solve-events!) (settled [])))
                  solve/solve-display-frontier-plans-async
                  (fn ([_ _] (settled {})) ([_ _ _] (emit-solve-events!) (settled {})))
                  payload/result-from-solver-results
                  (fn [_ _ _ _] {:status :solved :frontier (vec (repeat frontier-count {}))})]
      (engine/run-optimization-async {:objective {:kind :minimum-variance}}
                                     {:on-progress on-progress}))
    @events))

(deftest engine-reports-diagnostics-success-last-after-frontier-success-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [c (gen/hash-map :frontier-count (gen/choose 0 60)
                                               :display-plans? gen/boolean
                                               :solve-events (gen/choose 0 4))]
                  (let [events (engine-progress-events c)
                        succeeded (filterv #(= :succeeded (:status %)) events)
                        step-index (fn [step] (first (keep-indexed (fn [i e] (when (= step (:step e)) i))
                                                                   succeeded)))]
                    (and (= {:step :diagnostics :status :succeeded}
                            (select-keys (peek events) [:step :status]))
                         (some? (step-index :frontier))
                         (< (step-index :frontier) (step-index :diagnostics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
