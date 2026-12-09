(ns hyperopen.views.portfolio.optimize.execution-tab-regression-properties-test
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
            [hyperopen.views.portfolio.optimize.results-summary :as results-summary]
            [hyperopen.views.portfolio.optimize.scenario-kpi-strip :as kpi-strip]))

(def ^:private all-row-statuses
  [:ready :working :resting :submitted :skipped :failed :blocked])

(def ^:private real-book-sources
  #{:snapshot :depth-extrapolated :live-orderbook :stale-orderbook})

(def ^:private assumption-sources
  #{:fallback-bps :fallback-cost-assumption :untrusted-snapshot-fill})

(def ^:private all-cost-sources
  [:snapshot :depth-extrapolated :live-orderbook :stale-orderbook
   :fallback-bps :fallback-cost-assumption :untrusted-snapshot-fill])

(def ^:private flow-row-gen
  (gen/let [index (gen/choose 0 40)
            prefix (gen/elements ["perp:" "spot:" "xyz:"])
            side (gen/elements [:buy :sell nil])
            notional (gen/one-of [(gen/double* {:infinite? false :NaN? false :min -50000 :max 50000})
                                  (gen/return nil)])
            status (gen/elements all-row-statuses)]
    {:instrument-id (str prefix "ASSET" index)
     :side side
     :delta-notional-usd notional
     :status status}))

(defn- abs-or-zero
  [value]
  (if (number? value) (Math/abs value) 0))

(defn- sendable?
  [row]
  (not (contains? #{:skipped :blocked} (:status row))))

(defn- reference-flow
  [side rows]
  (->> rows
       (filter sendable?)
       (filter #(= side (:side %)))
       (map #(abs-or-zero (:delta-notional-usd %)))
       (reduce + 0)))

(defn- reference-asset-count
  [side rows]
  (->> rows
       (filter sendable?)
       (filter #(= side (:side %)))
       (map #(second (str/split (:instrument-id %) #":")))
       set
       count))

(defn- close-enough?
  [a b]
  (< (Math/abs (- a b)) 1e-6))

(deftest side-totals-count-only-sendable-rows-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows (gen/vector flow-row-gen 0 20)]
                  (let [totals (#'execution-tab/side-totals {} rows)]
                    (and (close-enough? (reference-flow :buy rows) (:buys totals))
                         (close-enough? (reference-flow :sell rows) (:sells totals))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest side-totals-asset-sets-ignore-skipped-and-blocked-rows-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows (gen/vector flow-row-gen 0 20)]
                  (let [totals (#'execution-tab/side-totals {} rows)]
                    (and (= (reference-asset-count :buy rows) (count (:buy-assets totals)))
                         (= (reference-asset-count :sell rows) (count (:sell-assets totals)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest side-totals-unchanged-by-adding-skipped-or-blocked-rows-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows (gen/vector flow-row-gen 0 12)
                               extras (gen/vector flow-row-gen 0 8)
                               extra-status (gen/elements [:skipped :blocked])]
                  (let [inert (map #(assoc % :status extra-status) extras)
                        before (#'execution-tab/side-totals {} rows)
                        after (#'execution-tab/side-totals {} (concat rows inert))]
                    (= before after))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private priced-row-gen
  (gen/let [source (gen/elements all-cost-sources)
            age-ms (gen/choose 0 600000)]
    {:status :ready
     :cost {:source source
            :age-ms age-ms}}))

(defn- diag-strings
  [diag]
  (set (hiccup/collect-strings diag)))

(deftest book-data-live-count-matches-real-book-sources-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rows (gen/vector priced-row-gen 0 8)]
                  (let [strings (diag-strings (#'execution-tab/book-data-diag rows))
                        live (count (filter #(contains? real-book-sources (get-in % [:cost :source])) rows))
                        total (count rows)]
                    (cond
                      (zero? total)
                      (contains? strings "no ready rows sampled")

                      (zero? live)
                      (and (contains? strings "flat estimate")
                           (not-any? #(re-find #" live$" %) strings))

                      :else
                      (and (contains? strings (str live " of " total " live"))
                           (not (contains? strings "flat estimate")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest book-data-never-reports-live-when-every-source-is-an-assumption-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [sources (gen/vector (gen/elements (vec assumption-sources)) 1 8)]
                  (let [rows (map (fn [source] {:status :ready :cost {:source source :age-ms 5}}) sources)
                        strings (diag-strings (#'execution-tab/book-data-diag rows))]
                    (contains? strings "flat estimate"))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest book-data-real-book-sources-always-read-as-live-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [sources (gen/vector (gen/elements (vec real-book-sources)) 1 8)]
                  (let [rows (map (fn [source] {:status :ready :cost {:source source :age-ms 5}}) sources)
                        n (count rows)
                        strings (diag-strings (#'execution-tab/book-data-diag rows))]
                    (contains? strings (str n " of " n " live")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private tolerance-gen
  (gen/one-of [(gen/return nil)
               (gen/return 0)
               (gen/double* {:infinite? false :NaN? false :min 0.0005 :max 0.25})]))

(deftest rebalance-within-tolerance-rows-carry-their-band-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [tolerance tolerance-gen
                               fraction (gen/double* {:infinite? false :NaN? false :min -1 :max 1})]
                  (let [limit (or tolerance 0)
                        delta-weight (* fraction limit)
                        row (#'rebalance/row-status {:rebalance-tolerance tolerance}
                                                    {:id "perp:BTC"} 100 1000 delta-weight 10 1)]
                    (and (= :within-tolerance (:status row))
                         (= limit (:tolerance row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest execution-plan-skipped-rows-keep-the-tolerance-band-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [tolerance (gen/one-of [(gen/return nil)
                                                      (gen/double* {:infinite? false :NaN? false :min 0 :max 0.25})])
                               row-count (gen/choose 1 5)]
                  (let [rows (mapv (fn [index]
                                     (cond-> {:instrument-id (str "perp:ASSET" index)
                                              :instrument-type :perp
                                              :status :within-tolerance
                                              :side :buy
                                              :quantity 1
                                              :delta-notional-usd 100}
                                       (some? tolerance) (assoc :tolerance tolerance)))
                                   (range row-count))
                        plan (execution/build-execution-plan {:scenario-id "s"
                                                              :rebalance-preview {:rows rows}})]
                    (every? (fn [row]
                              (and (= :skipped (:status row))
                                   (= :within-tolerance (:reason row))
                                   (= tolerance (:tolerance row))))
                            (:rows plan)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private skipped-row-gen
  (gen/let [tolerance (gen/one-of [(gen/return nil)
                                   (gen/return 0)
                                   (gen/return -0.02)
                                   (gen/double* {:infinite? false :NaN? false :min 0.001 :max 0.25})])]
    {:tolerance tolerance
     :row {:row-id "perp:BTC"
           :instrument-id "perp:BTC"
           :instrument-label "BTC"
           :instrument-type :perp
           :order-no 1
           :status :skipped
           :reason :within-tolerance
           :tolerance tolerance
           :side :buy
           :delta-notional-usd 120}}))

(defn- skipped-state-text
  [row]
  (let [view (order-table/order-table {:phase :staged :order-filter :all :labels-by-instrument {}}
                                      [row])]
    (->> (hiccup/collect-strings view)
         (filter #(str/starts-with? % "skipped"))
         first)))

(deftest within-tolerance-skip-says-why-with-the-band-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [tolerance row]} skipped-row-gen]
                  (let [text (skipped-state-text row)
                        band (some-> (re-find #"within ([0-9.,]+) pp band — no trade needed$" (str text)) second)]
                    (and (some? text)
                         (str/starts-with? text "skipped · within ")
                         (if (and (number? tolerance) (pos? tolerance))
                           (and (some? band)
                                (< (Math/abs (- (js/parseFloat (str/replace band "," ""))
                                                (* 100 tolerance)))
                                   0.0006))
                           (= "skipped · within tolerance band — no trade needed" text))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private named-skip-reason-wording
  {:already-filled "already filled on a previous attempt"
   :already-resting "already resting on the book"})

(def ^:private reasons-with-dedicated-wording
  #{:within-tolerance :already-filled :already-resting :excluded-from-optimization
    :below-min-notional :quantity-below-lot :solver-fallback-used})

(def ^:private other-skip-reason-gen
  (gen/such-that #(not (contains? reasons-with-dedicated-wording %))
                 (gen/fmap #(keyword (str "reason-" (name %))) gen/keyword)
                 100))

(def ^:private reasoned-skipped-row-gen
  (gen/let [reason (gen/one-of [(gen/elements (keys named-skip-reason-wording))
                                other-skip-reason-gen])
            side (gen/elements [:buy :sell])
            notional (gen/choose 1 50000)]
    {:row-id "perp:ETH"
     :instrument-id "perp:ETH"
     :instrument-label "ETH"
     :instrument-type :perp
     :order-no 1
     :status :skipped
     :reason reason
     :side side
     :delta-notional-usd (if (= :buy side) notional (- notional))}))

(deftest skipped-row-names-why-it-was-skipped-for-every-reason-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [row reasoned-skipped-row-gen]
                  (= (str "skipped · " (get named-skip-reason-wording (:reason row) (name (:reason row))))
                     (skipped-state-text row))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private count-gen
  (gen/one-of [(gen/return nil) (gen/choose 0 12)]))

(defn- preview-result
  [ready blocked]
  {:expected-return 0.1
   :volatility 0.2
   :rebalance-preview {:status :ready
                       :summary {:ready-count ready
                                 :blocked-count blocked}}})

(deftest trade-count-is-sendable-legs-only-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [ready count-gen
                               blocked count-gen]
                  (let [deltas (kpi-strip/recommendation-deltas (preview-result ready blocked))]
                    (and (= (or ready 0) (:trade-count deltas))
                         (= (or blocked 0) (:blocked-count deltas))
                         (= (and (zero? (or ready 0)) (zero? (or blocked 0)))
                            (:at-target? deltas))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest verdict-never-promises-trades-the-plan-cannot-send-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [ready (gen/choose 0 12)
                               blocked (gen/choose 0 12)]
                  (let [deltas (kpi-strip/recommendation-deltas (preview-result ready blocked))
                        view (results-summary/verdict-headline deltas)
                        trades-text (->> (hiccup/find-by-data-role
                                          view "portfolio-optimizer-recommendation-verdict-trades")
                                         hiccup/collect-strings
                                         (apply str))
                        cta-text (->> (hiccup/find-by-data-role
                                       view "portfolio-optimizer-recommendation-rebalance-cta")
                                      hiccup/collect-strings
                                      (str/join " "))]
                    (cond
                      (and (zero? ready) (zero? blocked))
                      (and (str/includes? trades-text "already at target")
                           (str/includes? cta-text "Already at target"))

                      (zero? ready)
                      (and (str/includes? trades-text "No trades can be sent")
                           (str/includes? trades-text (str blocked))
                           (not (str/includes? cta-text "Already at target")))

                      (= 1 ready)
                      (and (= "1 trade gets you there." trades-text)
                           (str/includes? cta-text "Review 1 trade"))

                      :else
                      (and (= (str ready " trades get you there.") trades-text)
                           (str/includes? cta-text (str "Review " ready " trades")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
