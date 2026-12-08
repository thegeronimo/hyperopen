(ns hyperopen.views.portfolio.optimize.frontier-chart-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [clojure.string :as str]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.views.portfolio.optimize.black-litterman-preview-chart :as preview-chart]
            [hyperopen.views.portfolio.optimize.frontier-callout :as callout]
            [hyperopen.views.portfolio.optimize.frontier-chart :as frontier-chart]
            [hyperopen.views.portfolio.optimize.frontier-chart-model :as chart-model]
            [hyperopen.views.portfolio.optimize.frontier-overlay-markers :as markers]
            [hyperopen.views.portfolio.optimize.frontier-regression-support :as support]
            [hyperopen.views.portfolio.optimize.leverage-impact-panel :as leverage-panel]
            [hyperopen.views.portfolio.optimize.risk-return-context :as risk-return]))

(def ^:private unit-gen
  (gen/double* {:min 0.05 :max 0.95 :NaN? false :infinite? false}))

(def ^:private levered-result-gen
  (gen/fmap
   (fn [[gross ret vol]]
     (fixtures/sample-solved-result
      {:diagnostics {:gross-exposure gross}
       :expected-return ret
       :volatility vol}))
   (gen/tuple (gen/double* {:min 2.1 :max 8 :NaN? false :infinite? false})
              (gen/double* {:min -0.3 :max 1.2 :NaN? false :infinite? false})
              (gen/double* {:min 0.05 :max 1.5 :NaN? false :infinite? false}))))

(def ^:private risk-return-result-gen
  (gen/fmap
   (fn [[v r cv cr overlays]]
     {:volatility v
      :expected-return r
      :current-volatility cv
      :current-expected-return cr
      :performance {:in-sample-sharpe (/ r v)}
      :current-performance {:in-sample-sharpe (/ cr cv)}
      :frontier-overlays {:standalone overlays}})
   (gen/tuple support/positive-double-gen
              support/finite-double-gen
              support/positive-double-gen
              support/finite-double-gen
              support/overlay-points-gen)))

(defn- readiness
  [view-return confidence prior-btc]
  {:status :ready
   :request {:universe [{:instrument-id "perp:BTC" :market-type :perp :coin "BTC"}
                        {:instrument-id "perp:ETH" :market-type :perp :coin "ETH"}]
             :return-model {:kind :black-litterman
                            :views [{:id "view-1"
                                     :kind :relative
                                     :instrument-id "perp:BTC"
                                     :comparator-instrument-id "perp:ETH"
                                     :direction :outperform
                                     :return view-return
                                     :confidence confidence
                                     :confidence-variance 1
                                     :weights {"perp:BTC" 1 "perp:ETH" -1}}]}
             :risk-model {:kind :sample-covariance}
             :periods-per-year 10
             :history {:return-series-by-instrument
                       {"perp:BTC" [0.01 0.03 0.02]
                        "perp:ETH" [0.04 0.01 0.04]}}
             :black-litterman-prior
             {:source :market-cap
              :weights-by-instrument {"perp:BTC" prior-btc
                                      "perp:ETH" (- 1 prior-btc)}}}})

(def ^:private preview-readiness-gen
  (gen/fmap (fn [[view-return confidence prior-btc]]
              (readiness view-return confidence prior-btc))
            (gen/tuple (gen/double* {:min 0.01 :max 0.5 :NaN? false :infinite? false})
                       unit-gen
                       unit-gen)))

(defn- no-banned-attrs?
  [tree]
  (empty? (support/banned-attr-hits tree)))

(deftest frontier-chart-never-emits-camel-case-svg-presentation-attrs-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [chart-result (gen/one-of [support/chart-result-gen
                                                         support/rich-chart-result-gen])
                               mode support/overlay-mode-gen
                               constrain? gen/boolean]
                  (let [tree (frontier-chart/frontier-chart support/draft
                                                            chart-result
                                                            mode
                                                            constrain?)]
                    (and (some? tree) (no-banned-attrs? tree)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest risk-return-panel-never-emits-camel-case-svg-presentation-attrs-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [chart-result risk-return-result-gen]
                  (let [tree (risk-return/risk-return-panel chart-result)]
                    (and (some? tree) (no-banned-attrs? tree)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest leverage-impact-panel-never-emits-camel-case-svg-presentation-attrs-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [chart-result levered-result-gen]
                  (let [tree (leverage-panel/leverage-impact-panel chart-result)]
                    (and (some? tree) (no-banned-attrs? tree)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest black-litterman-preview-never-emits-camel-case-svg-presentation-attrs-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [ready preview-readiness-gen]
                  (let [tree (preview-chart/black-litterman-preview-panel ready)]
                    (and (some? tree) (no-banned-attrs? tree)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- has-role-prefix?
  [tree prefix]
  (boolean (some #(str/starts-with? (str (:data-role (support/node-attrs %))) prefix)
                 (support/hiccup-nodes tree))))

(def ^:private crowded-allocation-gen
  (gen/fmap (fn [entries]
              (callout/allocation-summary
               (vec (map-indexed (fn [i [kind]]
                                   (if (= :vault kind)
                                     (str "vault:0x" (apply str (repeat 10 i)))
                                     (str "perp:A" i)))
                                 entries))
               (mapv second entries)))
            (gen/vector (gen/tuple (gen/elements [:vault :perp])
                                   (gen/double* {:min 0.01 :max 1 :NaN? false :infinite? false}))
                        7 10)))

(deftest crowded-blended-callouts-with-vaults-never-emit-camel-case-attrs-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [allocations crowded-allocation-gen
                               pct (gen/tuple (gen/choose 0 100) (gen/choose 0 100))]
                  (let [bounds chart-model/chart-bounds
                        tree (callout/callout
                              {:bounds bounds
                               :data-role "callout-under-test"
                               :label "Frontier Point 1"
                               :point {:x (* (:width bounds) (/ (first pct) 100))
                                       :y (* (:height bounds) (/ (second pct) 100))}
                               :rows [{:label "Expected Return" :value "1.0%"}]
                               :variant :blended
                               :allocations allocations})
                        vault-count (count (filter #(str/starts-with? (:instrument-id %) "vault:")
                                                   (take 6 (sort-by #(- (js/Math.abs (:weight %)))
                                                                    (:rows allocations)))))]
                    (and (some #(and (string? %) (str/ends-with? % " more"))
                               (mapcat support/node-strings (support/hiccup-nodes tree)))
                         (= (pos? vault-count)
                            (has-role-prefix? tree "portfolio-optimizer-frontier-callout-allocation-vault-diamond-"))
                         (no-banned-attrs? tree)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest iconless-overlay-markers-fall-back-to-kebab-case-symbol-text-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [points (gen/such-that
                                       #(some (comp support/iconless-overlay-id? :instrument-id) %)
                                       support/rich-overlay-points-gen
                                       100)
                               mode (gen/elements [:standalone :contribution])]
                  (every?
                   (fn [point]
                     (let [tree (markers/marker {:bounds chart-model/chart-bounds
                                                 :overlay-mode mode
                                                 :point-position chart-model/point-position
                                                 :x-domain [0 2]
                                                 :y-domain [-2 2]
                                                 :point point
                                                 :render-callout? false})
                           symbol-markers (filter #(= "portfolio-frontier-symbol-marker"
                                                      (:class (support/node-attrs %)))
                                                  (support/hiccup-nodes tree))]
                       (and (= (support/iconless-overlay-id? (:instrument-id point))
                               (boolean (seq symbol-markers)))
                            (no-banned-attrs? tree))))
                   points)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
