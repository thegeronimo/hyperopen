(ns hyperopen.views.portfolio.vm.history-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.actions :as portfolio-actions]
            [hyperopen.views.account-equity-view :as account-equity-view]
            [hyperopen.views.portfolio.vm :as portfolio-vm]
            [hyperopen.views.portfolio.vm.benchmarks :as vm-benchmarks]
            [hyperopen.views.portfolio.vm.history :as vm-history]
            [hyperopen.views.portfolio.vm.summary :as vm-summary]))

(defn- approx=
  [a b]
  (< (js/Math.abs (- a b)) 1e-9))

(def ^:private close-gen
  (gen/choose 1 1000))

(def ^:private candle-series-gen
  (gen/let [n (gen/choose 1 20)
            gaps (gen/vector (gen/choose 1 5) n)
            closes (gen/vector close-gen n)]
    (mapv (fn [t close] {:time-ms t :value close})
          (rest (reductions + 0 gaps))
          closes)))

(defn- close-at-or-before
  [candles t]
  (->> candles
       (filter #(<= (:time-ms %) t))
       last
       :value))

(defn- reference-rows
  [candles strategy-times anchor]
  (let [anchor-close (close-at-or-before candles anchor)]
    (vec (keep (fn [t]
                 (when-let [close (close-at-or-before candles t)]
                   (when anchor-close
                     {:time-ms t
                      :value (* 100 (- (/ close anchor-close) 1))})))
               strategy-times))))

(defn- rows-match?
  [expected actual]
  (and (= (count expected) (count actual))
       (every? true?
               (map (fn [e a]
                      (and (= (:time-ms e) (:time-ms a))
                           (approx= (:value e) (:value a))))
                    expected
                    actual))))

(defn- as-points
  [times]
  (mapv (fn [t] {:time-ms t}) times))

(def ^:private anchored-scenario-gen
  (gen/let [candles candle-series-gen
            anchor-idx (gen/choose 0 (dec (count candles)))
            offsets (gen/vector (gen/choose 0 100) 1 12)]
    (let [anchor (:time-ms (nth candles anchor-idx))
          span (+ 3 (- (:time-ms (last candles)) anchor))
          times (->> offsets
                     (map #(+ anchor (mod % (inc span))))
                     distinct
                     sort
                     vec)]
      {:candles candles
       :anchor anchor
       :strategy-times times})))

(deftest benchmark-return-rows-are-anchored-at-the-anchor-close-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [candles anchor strategy-times]} anchored-scenario-gen]
                  (let [actual (vm-history/aligned-benchmark-return-rows
                                candles (as-points strategy-times) anchor)]
                    (rows-match? (reference-rows candles strategy-times anchor) actual))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest benchmark-return-rows-do-not-depend-on-earlier-strategy-times-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [candles anchor strategy-times]} anchored-scenario-gen
                               drop-count (gen/choose 0 5)]
                  (let [full (vm-history/aligned-benchmark-return-rows
                              candles (as-points strategy-times) anchor)
                        suffix (vm-history/aligned-benchmark-return-rows
                                candles (as-points (drop drop-count strategy-times)) anchor)
                        by-time (into {} (map (juxt :time-ms :value)) full)]
                    (every? (fn [{:keys [time-ms value]}]
                              (approx= value (get by-time time-ms js/NaN)))
                            suffix))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private raw-candle-rows-gen
  (gen/vector (gen/tuple (gen/choose 0 15) close-gen) 0 25))

(defn- last-write-wins-reference
  [raw]
  (->> raw
       (reduce (fn [acc [t close]] (assoc acc t close)) {})
       (sort-by key)
       (mapv (fn [[t close]] {:time-ms t :value close}))))

(deftest benchmark-candle-points-are-strictly-increasing-last-write-wins-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [raw raw-candle-rows-gen]
                  (let [rows (mapv (fn [[t close]] {:t t :c close}) raw)
                        actual (vm-history/benchmark-candle-points rows)]
                    (and (= (last-write-wins-reference raw) actual)
                         (apply < (concat [-1] (map :time-ms actual)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest benchmark-candle-points-unwrap-containers-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [raw raw-candle-rows-gen
                               wrapper (gen/elements [:rows :data :candles])
                               nested? gen/boolean]
                  (let [rows (mapv (fn [[t close]] {:t t :c close}) raw)
                        wrapped (cond-> {wrapper rows}
                                  nested? (->> (hash-map :data)))]
                    (= (vm-history/benchmark-candle-points rows)
                       (vm-history/benchmark-candle-points wrapped)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private hour-ms
  3600000)

(def ^:private day-ms
  (* 24 hour-ms))

(def ^:private origin-ms
  (.getTime (js/Date. "2024-06-01T00:00:00.000Z")))

(def ^:private preset-order
  [:day :week :month :three-month :six-month :one-year :two-year :all-time])

(def ^:private supported-ranges
  (set preset-order))

(defn- shift-utc
  [time-ms unit amount]
  (let [date (js/Date. time-ms)]
    (case unit
      :months (.setUTCMonth date (+ (.getUTCMonth date) amount))
      :years (.setUTCFullYear date (+ (.getUTCFullYear date) amount)))
    (.getTime date)))

(defn- reference-cutoff
  [range end-ms]
  (case range
    :day (- end-ms day-ms)
    :week (- end-ms (* 7 day-ms))
    :month (- end-ms (* 30 day-ms))
    :three-month (shift-utc end-ms :months -3)
    :six-month (shift-utc end-ms :months -6)
    :one-year (shift-utc end-ms :years -1)
    :two-year (shift-utc end-ms :years -2)))

(defn- reference-benchmark-time-range
  [requested effective-key]
  (let [unscoped (when (keyword? effective-key)
                   (let [[_ remainder] (re-matches #"(?:perp|vault)-(.+)" (name effective-key))]
                     (some-> remainder keyword)))]
    (cond
      (contains? supported-ranges effective-key) effective-key
      (contains? supported-ranges unscoped) unscoped
      :else requested)))

(def ^:private effective-key-gen
  (gen/one-of
   [(gen/elements preset-order)
    (gen/fmap #(keyword (str "perp-" (name %))) (gen/elements preset-order))
    (gen/fmap #(keyword (str "vault-" (name %))) (gen/elements preset-order))
    (gen/elements [nil :custom :perp-bogus :vault- :perp :all :spot-month :xperp-week])]))

(deftest benchmark-time-range-prefers-the-effective-bucket-over-the-requested-range-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [requested (gen/elements preset-order)
                               effective-key effective-key-gen]
                  (= (reference-benchmark-time-range requested effective-key)
                     (vm-history/benchmark-time-range requested effective-key))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private candle-intervals
  (set (map #(:interval (portfolio-actions/returns-benchmark-candle-request %)) preset-order)))

(defn- points->summary
  [points]
  {:accountValueHistory (mapv (fn [[t account _]] [t account]) points)
   :pnlHistory (mapv (fn [[t _ pnl]] [t pnl]) points)})

(defn- times-within
  [start span fractions]
  (map #(+ start (js/Math.ceil (/ (* % span) 1000))) fractions))

(def ^:private market-benchmark-scenario-gen
  (gen/let [requested (gen/elements (pop preset-order))
            present-key (gen/elements preset-order)
            end-hours (gen/choose 0 2000)
            late-start? gen/boolean
            strategy-fractions (gen/vector (gen/choose 1 999) 1 8)
            early-hours (gen/vector (gen/choose 1 2000) 1 3)
            accounts (gen/vector (gen/choose 1000 100000) 16)
            pnls (gen/vector (gen/choose -500 500) 16)
            pre-candle-hours (gen/vector (gen/choose 1 500) 1 4)
            in-candle-fractions (gen/vector (gen/choose 0 1000) 0 10)
            post-candle-hours (gen/vector (gen/choose 1 48) 0 2)
            closes (gen/vector close-gen 20)]
    (let [effective-range (if (= present-key :all-time) requested present-key)
          end-ms (+ origin-ms (* end-hours hour-ms))
          cutoff (reference-cutoff effective-range end-ms)
          span (- end-ms cutoff)
          strategy-times (->> (concat (when-not late-start?
                                        (map #(- cutoff (* % hour-ms)) early-hours))
                                      (times-within cutoff span strategy-fractions)
                                      [end-ms])
                              distinct
                              sort)
          points (mapv vector strategy-times accounts pnls)
          candle-times (->> (concat (map #(- cutoff (* % hour-ms)) pre-candle-hours)
                                    (times-within cutoff span in-candle-fractions)
                                    (map #(+ end-ms (* % hour-ms)) post-candle-hours))
                            distinct
                            sort)
          candles (mapv (fn [t close] {:t t :c close}) candle-times (cycle closes))]
      {:requested requested
       :effective-range effective-range
       :end-ms end-ms
       :cutoff cutoff
       :summary-by-key {present-key (points->summary points)}
       :candles candles})))

(defn- reference-market-benchmark-rows
  [candles cutoff end-ms]
  (let [points (mapv (fn [{:keys [t c]}] {:time-ms t :value c}) candles)
        anchor-close (close-at-or-before points cutoff)]
    (into [[cutoff 0]]
          (keep (fn [{:keys [time-ms value]}]
                  (when (and (> time-ms cutoff) (<= time-ms end-ms))
                    [time-ms (* 100 (- (/ value anchor-close) 1))])))
          points)))

(defn- pair-rows-match?
  [expected actual]
  (and (= (count expected) (count actual))
       (every? true?
               (map (fn [[et ev] [at av]]
                      (and (= et at) (approx= ev av)))
                    expected
                    actual))))

(defn- market-benchmark-state
  [summary-by-key effective-range candles]
  (let [effective-interval (:interval (portfolio-actions/returns-benchmark-candle-request effective-range))]
    {:portfolio {:summary-by-key summary-by-key}
     :candles {"BTC" (assoc (zipmap candle-intervals (repeat []))
                            effective-interval candles)}}))

(deftest market-benchmark-rows-are-anchored-at-the-range-cutoff-close-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [requested effective-range summary-by-key candles cutoff end-ms]}
                               market-benchmark-scenario-gen]
                  (let [context (vm-benchmarks/benchmark-computation-context
                                 (market-benchmark-state summary-by-key effective-range candles)
                                 (vm-summary/selected-summary-context summary-by-key :all requested)
                                 :all
                                 requested
                                 {:selected-coins ["BTC"]})]
                    (and (= end-ms (first (last (:strategy-cumulative-rows context))))
                         (pair-rows-match?
                          (reference-market-benchmark-rows candles cutoff end-ms)
                          (get-in context [:benchmark-cumulative-rows-by-coin "BTC"]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- reference-fallback-order
  [requested]
  (let [[lower [_ & higher]] (split-with #(not= % requested) preset-order)]
    (concat higher (reverse lower))))

(def ^:private derivable-ranges
  #{:three-month :six-month :one-year :two-year})

(defn- reference-summary-classification
  [present-keys requested]
  (let [base {:requested-key requested}]
    (cond
      (contains? present-keys requested)
      (assoc base :effective-key requested :source-key requested :source :direct)

      (and (contains? derivable-ranges requested)
           (contains? present-keys :all-time))
      (assoc base :effective-key requested :source-key :all-time :source :derived)

      :else
      (if-let [fallback-key (some present-keys (reference-fallback-order requested))]
        (assoc base :effective-key fallback-key :source-key fallback-key :source :fallback)
        (if-let [foreign-key (first (remove supported-ranges present-keys))]
          (assoc base :effective-key foreign-key :source-key foreign-key :source :first)
          (assoc base :effective-key nil :source-key nil :source nil))))))

(def ^:private summary-by-key-gen
  (gen/let [preset-keys (gen/set (gen/elements preset-order))
            foreign-key (gen/elements [nil :perp-month :vault-week :perp-all-time])
            gaps (gen/vector (gen/choose 1 200) 3)
            accounts (gen/vector (gen/choose 1000 100000) 3)
            pnls (gen/vector (gen/choose -500 500) 3)]
    (let [times (rest (reductions + origin-ms (map #(* % day-ms) gaps)))
          entry (points->summary (mapv vector times accounts pnls))
          present-keys (cond-> preset-keys foreign-key (conj foreign-key))]
      (zipmap present-keys (map (fn [k] (assoc entry :vlm (count (name k)))) present-keys)))))

(deftest selected-summary-context-classifies-the-entry-source-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [summary-by-key summary-by-key-gen
                               requested (gen/elements preset-order)]
                  (let [context (vm-summary/selected-summary-context summary-by-key :all requested)
                        expected (reference-summary-classification (set (keys summary-by-key)) requested)]
                    (and (= expected (dissoc context :entry))
                         (if (contains? #{:direct :fallback :first} (:source expected))
                           (= (get summary-by-key (:effective-key expected)) (:entry context))
                           (= (some? (:source expected)) (some? (:entry context))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private classic-account-state
  {:account {:mode :classic}
   :webdata2 {:clearinghouseState {:marginSummary {:accountValue 0}}
              :totalVaultEquity 0}
   :borrow-lend {:total-supplied-usd 0}})

(defn- zero-account-equity-metrics
  [_]
  {:spot-equity 0
   :perps-value 0
   :cross-account-value 0
   :unrealized-pnl 0})

(deftest portfolio-vm-summary-exposes-the-entry-source-metadata-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [summary-by-key summary-by-key-gen
                               requested (gen/elements preset-order)]
                  (with-redefs [account-equity-view/account-equity-metrics zero-account-equity-metrics]
                    (let [state (assoc classic-account-state
                                       :portfolio-ui {:summary-scope :all
                                                      :summary-time-range requested
                                                      :chart-tab :pnl}
                                       :portfolio {:summary-by-key summary-by-key})
                          summary (:summary (portfolio-vm/portfolio-vm state))
                          expected (reference-summary-classification (set (keys summary-by-key)) requested)]
                      (= expected
                         (select-keys summary [:requested-key :effective-key :source-key :source]))))))]
    (portfolio-vm/reset-portfolio-vm-cache!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private two-bucket-scenario-gen
  (gen/let [requested (gen/elements [:day :week :month])
            [key-a key-b] (gen/vector-distinct
                           (gen/elements [:day :week :month :three-month :six-month :one-year :two-year])
                           {:num-elements 2})
            gaps (gen/vector (gen/choose 1 120) 4 20)
            accounts (gen/vector (gen/choose 1000 100000) 20)
            pnls (gen/vector (gen/choose -500 500) 20)]
    (let [times (rest (reductions + origin-ms (map #(* % day-ms) gaps)))
          entry (points->summary (mapv vector times accounts pnls))]
      {:requested requested
       :by-key-a {key-a entry}
       :by-key-b {key-b entry}})))

(defn- cached-benchmark-context
  [summary-by-key requested]
  (#'portfolio-vm/benchmark-computation-context
   {:portfolio {:summary-by-key summary-by-key}}
   summary-by-key
   (vm-summary/selected-summary-context summary-by-key :all requested)
   :all
   requested
   {:selected-coins []}))

(defn- uncached-benchmark-context
  [summary-by-key requested]
  (vm-benchmarks/benchmark-computation-context
   {:portfolio {:summary-by-key summary-by-key}}
   (vm-summary/selected-summary-context summary-by-key :all requested)
   :all
   requested
   {:selected-coins []}))

(deftest benchmark-context-cache-misses-when-only-the-effective-bucket-changes-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [requested by-key-a by-key-b]} two-bucket-scenario-gen]
                  (portfolio-vm/reset-portfolio-vm-cache!)
                  (cached-benchmark-context by-key-a requested)
                  (= (uncached-benchmark-context by-key-b requested)
                     (cached-benchmark-context by-key-b requested))))]
    (portfolio-vm/reset-portfolio-vm-cache!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
