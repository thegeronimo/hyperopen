(ns hyperopen.views.portfolio.vm.summary-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.portfolio.vm :as portfolio-vm]
            [hyperopen.views.portfolio.vm.benchmarks :as vm-benchmarks]
            [hyperopen.views.portfolio.vm.chart :as vm-chart]
            [hyperopen.views.portfolio.vm.summary :as vm-summary]))

(def ^:private hour-ms
  3600000)

(def ^:private day-ms
  (* 24 hour-ms))

(def ^:private origin-ms
  (.getTime (js/Date. "2020-01-01T00:00:00.000Z")))

(def ^:private bounded-range-gen
  (gen/elements [:day :week :month :three-month :six-month :one-year :two-year]))

(def ^:private all-time-points-gen
  (gen/let [n (gen/choose 2 30)
            gaps (gen/vector (gen/choose 1 (* 24 100)) n)
            accounts (gen/vector (gen/choose 1 100000) n)
            pnls (gen/vector (gen/choose -5000 5000) n)]
    (mapv (fn [t account pnl] [t account pnl])
          (rest (reductions + origin-ms (map #(* % hour-ms) gaps)))
          accounts
          pnls)))

(defn- points->summary
  [points]
  {:accountValueHistory (mapv (fn [[t account _]] [t account]) points)
   :pnlHistory (mapv (fn [[t _ pnl]] [t pnl]) points)})

(defn- shift-utc
  [time-ms field-shift]
  (let [date (js/Date. time-ms)]
    (case (first field-shift)
      :months (.setUTCMonth date (+ (.getUTCMonth date) (second field-shift)))
      :years (.setUTCFullYear date (+ (.getUTCFullYear date) (second field-shift))))
    (.getTime date)))

(defn- reference-cutoff
  [range end-ms]
  (case range
    :day (- end-ms day-ms)
    :week (- end-ms (* 7 day-ms))
    :month (- end-ms (* 30 day-ms))
    :three-month (shift-utc end-ms [:months -3])
    :six-month (shift-utc end-ms [:months -6])
    :one-year (shift-utc end-ms [:years -1])
    :two-year (shift-utc end-ms [:years -2])))

(defn- reference-window
  [points range]
  (let [cutoff (reference-cutoff range (first (last points)))
        anchor (last (filter #(<= (first %) cutoff) points))
        inside (filterv #(> (first %) cutoff) points)
        window (if anchor
                 (into [[cutoff (second anchor) (nth anchor 2)]] inside)
                 inside)
        base-pnl (nth (first window) 2)]
    {:cutoff cutoff
     :anchor? (some? anchor)
     :account (mapv (fn [[t account _]] [t account]) window)
     :pnl (mapv (fn [[t _ pnl]] [t (- pnl base-pnl)]) window)}))

(def ^:private selected-entry-gen
  (fn [points]
    (gen/one-of
     [(gen/let [drop-count (gen/choose 0 (dec (count points)))]
        (points->summary (drop drop-count points)))
      (gen/let [keep-flags (gen/vector gen/boolean (count points))
                values (gen/vector (gen/choose -9000 9000) (count points))]
        (points->summary
         (let [kept (keep identity
                              (map (fn [p keep? v] (when keep? [(first p) (+ 1 (js/Math.abs v)) v]))
                                   points keep-flags values))]
           (if (seq kept) kept [(first points)]))))])))

(def ^:private scenario-gen
  (gen/let [points all-time-points-gen
            range bounded-range-gen
            selected (selected-entry-gen points)]
    {:points points
     :range range
     :selected selected
     :summary-by-key {:all-time (points->summary points)
                      range selected}}))

(deftest windowed-all-time-returns-summary-matches-reference-model-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [points range summary-by-key]} scenario-gen]
                  (let [ctx (vm-summary/returns-history-context summary-by-key :all range)
                        expected (reference-window points range)]
                    (and (= :windowed-all-time (:source ctx))
                         (= (:account expected) (get-in ctx [:summary :accountValueHistory]))
                         (= (:pnl expected) (get-in ctx [:summary :pnlHistory]))
                         (= (:cutoff expected) (:cutoff-ms ctx))
                         (= (:anchor? expected) (:complete-window? ctx))
                         (zero? (second (first (get-in ctx [:summary :pnlHistory]))))
                         (every? #(>= (first %) (:cutoff expected))
                                 (get-in ctx [:summary :accountValueHistory]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest windowed-all-time-returns-summary-ignores-the-per-range-entry-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [points range selected]} scenario-gen
                               other-drop (gen/choose 0 1)]
                  (let [all-time (points->summary points)
                        other (points->summary (drop (min other-drop (dec (count points))) points))
                        with-selected (vm-summary/returns-history-context
                                       {:all-time all-time range selected} :all range)
                        with-other (vm-summary/returns-history-context
                                    {:all-time all-time range other} :all range)
                        all-time-only (vm-summary/returns-history-context
                                       {:all-time all-time} :all range)]
                    (and (= (:summary with-selected) (:summary with-other))
                         (= (:summary with-selected) (:summary all-time-only))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest selected-only-returns-summary-is-windowed-to-its-own-end-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [points all-time-points-gen
                               range (gen/elements [:day :week :month])]
                  (let [ctx (vm-summary/returns-history-context
                             {range (points->summary points)} :all range)
                        expected (reference-window points range)]
                    (and (= :windowed-selected (:source ctx))
                         (= (:account expected) (get-in ctx [:summary :accountValueHistory]))
                         (= (:pnl expected) (get-in ctx [:summary :pnlHistory]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest benchmark-computation-context-carries-the-all-time-window-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [points range summary-by-key]} scenario-gen]
                  (let [state {:portfolio {:summary-by-key summary-by-key}}
                        summary-context (vm-summary/selected-summary-context summary-by-key :all range)
                        context (vm-benchmarks/benchmark-computation-context
                                 state summary-context :all range {:selected-coins []})
                        expected (reference-window points range)
                        window-times (set (map first (:account expected)))]
                    (and (= (vm-summary/returns-history-context summary-by-key :all range summary-context)
                            (:strategy-window context))
                         (= :windowed-all-time (get-in context [:strategy-window :source]))
                         (every? #(contains? window-times (first %))
                                 (:strategy-cumulative-rows context))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private cutoff-pair-gen
  (gen/let [cutoff-a (gen/choose 0 1000)
            cutoff-b (gen/one-of [(gen/return cutoff-a) (gen/choose 0 1000)])]
    [cutoff-a cutoff-b]))

(deftest chart-model-cache-keys-on-the-strategy-window-property-test
  (let [result (try
                 (tc/quick-check
                  100
                  (prop/for-all [[cutoff-a cutoff-b] cutoff-pair-gen]
                    (let [builds (atom 0)
                          state {:portfolio-ui {:chart-tab :returns}}
                          selector {:selected-coins [] :label-by-coin {}}
                          context (fn [cutoff]
                                    {:strategy-source-version 1
                                     :benchmark-source-version-map {}
                                     :strategy-window {:cutoff-ms cutoff :source :windowed-all-time}})
                          run (fn [cutoff]
                                (#'portfolio-vm/chart-model state {} :all :one-year selector (context cutoff)))]
                      (portfolio-vm/reset-portfolio-vm-cache!)
                      (with-redefs [vm-chart/build-chart-model (fn [& _] (swap! builds inc))]
                        (let [first-model (run cutoff-a)
                              second-model (run cutoff-b)]
                          (if (= cutoff-a cutoff-b)
                            (and (= 1 @builds) (= first-model second-model))
                            (and (= 2 @builds) (not= first-model second-model))))))))
                 (finally
                   (portfolio-vm/reset-portfolio-vm-cache!)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private selected-outlasts-all-time-scenario-gen
  (gen/let [points all-time-points-gen
            range bounded-range-gen
            drop-count (gen/choose 0 30)
            extra-gaps (gen/vector (gen/choose 1 (* 24 30)) 1 3)
            extra-accounts (gen/vector (gen/choose 1 100000) 3)
            extra-pnls (gen/vector (gen/choose -5000 5000) 3)]
    (let [end-ms (first (last points))
          extra (mapv (fn [t account pnl] [t account pnl])
                      (rest (reductions + end-ms (map #(* % hour-ms) extra-gaps)))
                      extra-accounts
                      extra-pnls)
          selected-points (into (vec (drop (min drop-count (dec (count points))) points)) extra)]
      {:range range
       :selected-points selected-points
       :summary-by-key {:all-time (points->summary points)
                        range (points->summary selected-points)}})))

(deftest returns-summary-falls-back-to-the-selected-entry-when-it-outlasts-all-time-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [{:keys [range selected-points summary-by-key]} selected-outlasts-all-time-scenario-gen]
                  (let [ctx (vm-summary/returns-history-context summary-by-key :all range)
                        expected (reference-window selected-points range)]
                    (and (= :windowed-selected (:source ctx))
                         (= range (:effective-range ctx))
                         (= (:cutoff expected) (:cutoff-ms ctx))
                         (= (:account expected) (get-in ctx [:summary :accountValueHistory]))
                         (= (:pnl expected) (get-in ctx [:summary :pnlHistory]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private all-time-refresh-scenario-gen
  (gen/let [points all-time-points-gen
            range bounded-range-gen
            drop-count (gen/choose 0 30)
            refresh-gap (gen/choose 1 (* 24 30))
            refresh-account (gen/choose 1 100000)
            refresh-pnl (gen/choose -5000 5000)]
    (let [selected (points->summary (drop (min drop-count (dec (count points))) points))
          refreshed (conj points [(+ (first (last points)) (* refresh-gap hour-ms)) refresh-account refresh-pnl])]
      {:range range
       :before {:all-time (points->summary points) range selected}
       :after {:all-time (points->summary refreshed) range selected}})))

(defn- cached-benchmark-context
  [summary-by-key range]
  (#'portfolio-vm/benchmark-computation-context
   {:portfolio {:summary-by-key summary-by-key}}
   summary-by-key
   (vm-summary/selected-summary-context summary-by-key :all range)
   :all
   range
   {:selected-coins []}))

(defn- uncached-benchmark-context
  [summary-by-key range]
  (vm-benchmarks/benchmark-computation-context
   {:portfolio {:summary-by-key summary-by-key}}
   (vm-summary/selected-summary-context summary-by-key :all range)
   :all
   range
   {:selected-coins []}))

(deftest benchmark-context-cache-misses-when-only-the-all-time-entry-changes-property-test
  (let [result (try
                 (tc/quick-check
                  100
                  (prop/for-all [{:keys [range before after]} all-time-refresh-scenario-gen]
                    (portfolio-vm/reset-portfolio-vm-cache!)
                    (cached-benchmark-context before range)
                    (= (uncached-benchmark-context after range)
                       (cached-benchmark-context after range))))
                 (finally
                   (portfolio-vm/reset-portfolio-vm-cache!)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest chart-model-exposes-the-strategy-window-it-was-built-from-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [range summary-by-key]} scenario-gen
                               chart-tab (gen/elements [:returns :pnl :account-value])]
                  (let [state {:portfolio-ui {:chart-tab chart-tab}
                               :portfolio {:summary-by-key summary-by-key}}
                        selector {:selected-coins [] :label-by-coin {}}
                        summary-context (vm-summary/selected-summary-context summary-by-key :all range)
                        context (uncached-benchmark-context summary-by-key range)
                        model (vm-chart/build-chart-model state
                                                          (:entry summary-context)
                                                          :all
                                                          range
                                                          selector
                                                          context)]
                    (and (= :windowed-all-time (get-in context [:strategy-window :source]))
                         (= (:strategy-window context) (:strategy-window model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
