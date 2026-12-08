(ns hyperopen.views.portfolio.optimize.scenario-kpi-strip-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.domain.rebalance :as rebalance]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.execution-order-table :as order-table]
            [hyperopen.views.portfolio.optimize.execution-tab :as execution-tab]
            [hyperopen.views.portfolio.optimize.format :as opt-format]
            [hyperopen.views.portfolio.optimize.results-summary :as results-summary]
            [hyperopen.views.portfolio.optimize.scenario-kpi-strip :as kpi-strip]))

(def ^:private volatility-role "portfolio-optimizer-scenario-kpi-volatility")
(def ^:private return-role "portfolio-optimizer-scenario-kpi-expected-return")
(def ^:private sharpe-role "portfolio-optimizer-scenario-kpi-sharpe")

(def ^:private hundredths-gen
  (gen/fmap #(/ % 100.0) (gen/choose 0 50)))

(def ^:private maybe-hundredths-gen
  (gen/frequency [[1 (gen/return nil)] [5 hundredths-gen]]))

(def ^:private finite-double-gen
  (gen/double* {:infinite? false :NaN? false :min -5 :max 5}))

(def ^:private non-finite-gen
  (gen/elements [nil ##NaN ##Inf ##-Inf]))

(def ^:private maybe-finite-gen
  (gen/frequency [[3 finite-double-gen] [2 non-finite-gen]]))

(def ^:private volatility-gen
  (gen/frequency [[3 (gen/double* {:infinite? false :NaN? false :min 0.001 :max 5})]
                  [1 (gen/return 0)]
                  [1 (gen/double* {:infinite? false :NaN? false :min -5 :max -0.001})]
                  [1 (gen/return nil)]]))

(def ^:private maybe-shrunk-sharpe-gen
  (gen/frequency [[1 (gen/return nil)]
                  [3 (gen/double* {:infinite? false :NaN? false :min -7 :max 7})]]))

(defn- card-delta-node
  [strip role]
  (last (hiccup/node-children (hiccup/find-by-data-role strip role))))

(defn- delta-class
  [strip role]
  (last (:class (hiccup/node-attrs (card-delta-node strip role)))))

(defn- delta-text
  [strip role]
  (first (hiccup/collect-strings (card-delta-node strip role))))

(defn- finite?
  [x]
  (and (number? x) (not (js/isNaN x)) (js/isFinite x)))

(defn- sharpe-reference
  [performance expected-return volatility]
  (let [in-sample (:in-sample-sharpe performance)]
    (cond
      (finite? in-sample) in-sample
      (and (finite? expected-return) (finite? volatility) (pos? volatility))
      (/ expected-return volatility)
      :else nil)))

(defn- polarity-class
  [delta positive negative]
  (cond
    (pos? delta) positive
    (neg? delta) negative
    :else "text-trading-muted"))

(deftest kpi-delta-colors-follow-metric-direction-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [current-vol maybe-hundredths-gen
                               target-vol hundredths-gen
                               current-return maybe-hundredths-gen
                               target-return hundredths-gen]
                  (let [strip (kpi-strip/kpi-strip {:current-volatility current-vol
                                                    :volatility target-vol
                                                    :current-expected-return current-return
                                                    :expected-return target-return})
                        vol-expected (if (nil? current-vol)
                                       "text-trading-muted"
                                       (polarity-class (- target-vol current-vol)
                                                       "text-warning"
                                                       "text-trading-green"))
                        return-expected (if (nil? current-return)
                                          "text-trading-muted"
                                          (polarity-class (- target-return current-return)
                                                          "text-trading-green"
                                                          "text-warning"))]
                    (and (= vol-expected (delta-class strip volatility-role))
                         (= return-expected (delta-class strip return-role))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest worsening-kpi-delta-is-never-green-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [current hundredths-gen
                               step (gen/choose 1 40)]
                  (let [worse-vol (+ current (/ step 100.0))
                        worse-return (- current (/ step 100.0))
                        strip (kpi-strip/kpi-strip {:current-volatility current
                                                    :volatility worse-vol
                                                    :current-expected-return current
                                                    :expected-return worse-return})]
                    (and (not= "text-trading-green" (delta-class strip volatility-role))
                         (not= "text-trading-green" (delta-class strip return-role))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest sharpe-card-reports-current-to-target-change-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [current-in-sample maybe-finite-gen
                               target-in-sample maybe-finite-gen
                               current-return maybe-finite-gen
                               target-return maybe-finite-gen
                               current-vol volatility-gen
                               target-vol volatility-gen
                               current-shrunk maybe-shrunk-sharpe-gen
                               target-shrunk maybe-shrunk-sharpe-gen]
                  (let [current-performance (cond-> {:in-sample-sharpe current-in-sample}
                                              (some? current-shrunk)
                                              (assoc :shrunk-sharpe current-shrunk))
                        performance (cond-> {:in-sample-sharpe target-in-sample}
                                      (some? target-shrunk)
                                      (assoc :shrunk-sharpe target-shrunk))
                        strip (kpi-strip/kpi-strip {:current-performance current-performance
                                                    :performance performance
                                                    :current-expected-return current-return
                                                    :expected-return target-return
                                                    :current-volatility current-vol
                                                    :volatility target-vol})
                        current (sharpe-reference current-performance current-return current-vol)
                        target (sharpe-reference performance target-return target-vol)
                        card-strings (hiccup/collect-strings
                                      (hiccup/find-by-data-role strip sharpe-role))
                        card-text (str/join " " card-strings)
                        text (delta-text strip sharpe-role)
                        both? (and (some? current) (some? target))
                        delta (when both? (- target current))]
                    (and (not (re-find #"NaN|Infinity" card-text))
                         (if (some? current)
                           (and (str/includes? card-text (opt-format/format-decimal current))
                                (str/includes? card-text " → ")
                                (= (str (if both?
                                          (str (when (pos? delta) "+")
                                               (opt-format/format-decimal delta))
                                          "N/A")
                                        " · raw Sharpe change")
                                   text))
                           (= "raw Sharpe" text))
                         (= (if both?
                              (polarity-class delta "text-trading-green" "text-warning")
                              "text-trading-muted")
                            (delta-class strip sharpe-role))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private count-gen
  (gen/frequency [[1 (gen/return 0)] [1 (gen/return nil)] [6 (gen/choose 0 20)]]))

(def ^:private summary-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap (fn [[ready blocked]] {:ready-count ready :blocked-count blocked})
                         (gen/tuple count-gen count-gen))]))

(defn- result-with-summary
  [summary]
  (cond-> {:rebalance-preview {:status :ready}}
    (some? summary) (assoc-in [:rebalance-preview :summary] summary)))

(deftest commit-point-counts-reconcile-with-sendable-legs-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [summary summary-gen]
                  (let [deltas (kpi-strip/recommendation-deltas (result-with-summary summary))
                        ready (or (:ready-count summary) 0)
                        blocked (or (:blocked-count summary) 0)]
                    (if (nil? summary)
                      (and (nil? (:trade-count deltas))
                           (nil? (:blocked-count deltas))
                           (nil? (:at-target? deltas)))
                      (and (= ready (:trade-count deltas))
                           (= blocked (:blocked-count deltas))
                           (= (and (zero? ready) (zero? blocked))
                              (:at-target? deltas)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest verdict-never-claims-at-target-while-legs-are-blocked-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [ready (gen/choose 0 20)
                               blocked (gen/choose 0 20)]
                  (let [deltas (kpi-strip/recommendation-deltas
                                (result-with-summary {:ready-count ready
                                                      :blocked-count blocked}))
                        verdict (results-summary/verdict-headline deltas)
                        trades-text (str/join " " (hiccup/collect-strings
                                                   (hiccup/find-by-data-role
                                                    verdict
                                                    "portfolio-optimizer-recommendation-verdict-trades")))
                        cta-text (str/join " " (hiccup/collect-strings
                                                (hiccup/find-by-data-role
                                                 verdict
                                                 "portfolio-optimizer-recommendation-rebalance-cta")))
                        expected-trades (cond
                                          (and (zero? ready) (zero? blocked))
                                          "No trades needed — you're already at target."
                                          (zero? ready)
                                          (str "No trades can be sent — " blocked
                                               (if (= 1 blocked) " leg is" " legs are")
                                               " blocked.")
                                          (= 1 ready) "1 trade gets you there."
                                          :else (str ready " trades get you there."))]
                    (and (= expected-trades trades-text)
                         (= (and (zero? ready) (zero? blocked))
                            (str/includes? cta-text "Already at target"))
                         (or (zero? blocked)
                             (not (str/includes? (str/lower-case trades-text)
                                                 "already at target")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private row-gen
  (gen/fmap (fn [[status side cents instrument]]
              {:status status
               :side side
               :delta-notional-usd cents
               :instrument-id instrument})
            (gen/tuple (gen/elements [:ready :blocked :skipped])
                       (gen/elements [:buy :sell :none nil])
                       (gen/choose -50000 50000)
                       (gen/elements ["perp:BTC" "perp:ETH" "spot:PURR"]))))

(defn- sendable-total
  [rows side]
  (reduce + 0
          (for [row rows
                :when (and (= :ready (:status row)) (= side (:side row)))]
            (js/Math.abs (:delta-notional-usd row)))))

(deftest side-totals-count-only-sendable-rows-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows (gen/vector row-gen 0 12)]
                  (let [totals (#'execution-tab/side-totals {} rows)
                        sendable-assets (fn [side]
                                          (set (for [row rows
                                                     :when (and (= :ready (:status row))
                                                                (= side (:side row)))]
                                                 (last (str/split (:instrument-id row) #":")))))]
                    (and (= (sendable-total rows :buy) (:buys totals))
                         (= (sendable-total rows :sell) (:sells totals))
                         (= (sendable-assets :buy) (:buy-assets totals))
                         (= (sendable-assets :sell) (:sell-assets totals))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private tolerance-gen
  (gen/frequency [[1 (gen/return nil)]
                  [1 (gen/return 0)]
                  [6 (gen/fmap #(/ % 1000.0) (gen/choose 1 100))]]))

(defn- within-tolerance-preview
  [tolerance fraction]
  (rebalance/build-rebalance-preview
   {:capital-usd 10000
    :rebalance-tolerance tolerance
    :instrument-ids ["perp:ETH"]
    :current-weights [0]
    :target-weights [(* (or tolerance 0) fraction)]
    :instruments-by-id {"perp:ETH" {:instrument-type :perp :coin "ETH"}}
    :prices-by-id {"perp:ETH" 2000}}))

(deftest within-tolerance-leg-keeps-its-band-through-the-plan-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [tolerance tolerance-gen
                               fraction (gen/elements [0 0.5 1])]
                  (let [preview (within-tolerance-preview tolerance fraction)
                        preview-row (first (:rows preview))
                        plan (execution/build-execution-plan
                              {:scenario-id "s" :rebalance-preview preview})
                        plan-row (first (:rows plan))
                        expected-band (or tolerance 0)
                        label (str/join " " (hiccup/collect-strings
                                             (#'order-table/state-cell :skipped plan-row)))]
                    (and (= :within-tolerance (:status preview-row))
                         (= expected-band (:tolerance preview-row))
                         (= :skipped (:status plan-row))
                         (= :within-tolerance (:reason plan-row))
                         (= expected-band (:tolerance plan-row))
                         (if (pos? expected-band)
                           (str/includes? label
                                          (str "within "
                                               (opt-format/format-decimal (* 100 expected-band))
                                               " pp band"))
                           (str/includes? label "within tolerance band"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private skip-reason-gen
  (gen/elements [:within-tolerance :already-filled :already-resting
                 :no-price :stale-quote :min-notional nil]))

(defn- expected-skip-label
  [reason tolerance]
  (case reason
    :within-tolerance (str "skipped · within "
                           (if (and (number? tolerance) (pos? tolerance))
                             (str (opt-format/format-decimal (* 100 tolerance)) " pp band")
                             "tolerance band")
                           " — no trade needed")
    :already-filled "skipped · already filled on a previous attempt"
    :already-resting "skipped · already resting on the book"
    nil "skipped"
    (str "skipped · " (name reason))))

(deftest skipped-leg-state-names-why-it-was-skipped-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [reason skip-reason-gen
                               tolerance tolerance-gen]
                  (let [row (cond-> {:status :skipped :side :buy :delta-notional-usd 22000}
                              (some? reason) (assoc :reason reason)
                              (some? tolerance) (assoc :tolerance tolerance))
                        label (str/join "" (hiccup/collect-strings
                                            (#'order-table/state-cell :skipped row)))]
                    (= (expected-skip-label reason tolerance) label))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
