(ns hyperopen.views.portfolio.optimize.frontier-callout-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.engine :as engine]
            [hyperopen.portfolio.optimizer.application.view-model.rebalance :as rebalance-model]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]
            [hyperopen.views.portfolio.optimize.frontier-callout :as callout]
            [hyperopen.views.portfolio.optimize.frontier-chart-layers :as layers]
            [hyperopen.views.portfolio.optimize.frontier-regression-support :as support]))

(def ^:private title-line-height 13)

(def ^:private title-limit
  {nil 26
   :target 30})

(def ^:private words-gen
  (gen/fmap (fn [words] (str/join " " words))
            (gen/vector support/word-gen 0 8)))

(def ^:private long-token-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (vec "abcdefXYZ0123")) 27 70)))

(def ^:private label-gen
  (gen/one-of [words-gen
               long-token-gen
               (gen/fmap (fn [[a b]] (str a " " b)) (gen/tuple words-gen long-token-gen))]))

(def ^:private rows-gen
  (gen/fmap (fn [pairs]
              (mapv (fn [[l v]] {:label (str "L" l) :value (str "V" v)}) pairs))
            (gen/vector (gen/tuple support/word-gen support/word-gen) 1 5)))

(def ^:private bounds-gen
  (gen/fmap (fn [[w h]] {:width w :height h})
            (gen/tuple (gen/choose 300 800) (gen/choose 200 500))))

(def ^:private variant-gen
  (gen/elements [nil :target]))

(defn- point-in
  [{:keys [width height]} [px py]]
  {:x (* width (/ px 100)) :y (* height (/ py 100))})

(def ^:private point-pct-gen
  (gen/tuple (gen/choose 0 100) (gen/choose 0 100)))

(defn- render
  [{:keys [bounds label rows variant pct]}]
  (callout/callout {:bounds bounds
                    :data-role "callout-under-test"
                    :label label
                    :point (point-in bounds pct)
                    :rows rows
                    :variant variant}))

(def ^:private callout-case-gen
  (gen/fmap (fn [[bounds label rows variant pct]]
              {:bounds bounds :label label :rows rows :variant variant :pct pct})
            (gen/tuple bounds-gen label-gen rows-gen variant-gen point-pct-gen)))

(defn- title-lines
  [tree]
  (let [title (first (filter #(= :text (first %)) (support/hiccup-nodes tree)))]
    (mapv #(apply str (support/node-strings %))
          (filter #(= :tspan (first %)) (support/hiccup-nodes title)))))

(defn- first-rect
  [tree]
  (first (filter #(= :rect (first %)) (support/hiccup-nodes tree))))

(defn- first-row-y
  [tree]
  (:y (support/node-attrs
       (first (filter #(= "var(--optimizer-text-2)" (:fill (support/node-attrs %)))
                      (support/hiccup-nodes tree))))))

(defn- translation
  [tree]
  (let [[_ x y] (re-find #"translate\(([-\d.e]+) ([-\d.e]+)\)"
                         (:transform (support/node-attrs tree)))]
    [(js/parseFloat x) (js/parseFloat y)]))

(defn- non-space
  [s]
  (str/replace s #"\s+" ""))

(deftest callout-title-wraps-to-at-most-two-bounded-lines-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [variant label] :as c} callout-case-gen]
                  (let [lines (title-lines (render c))
                        limit (title-limit variant)]
                    (and (<= 1 (count lines) 2)
                         (every? #(<= (count %) limit) lines)
                         (or (> (count (str/trim label)) limit)
                             (= [(str/trim label)] lines))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private two-word-case-gen
  (gen/bind (gen/elements [nil :target])
            (fn [variant]
              (let [limit (title-limit variant)
                    word (gen/fmap #(apply str %)
                                   (gen/vector (gen/elements (vec "abcXYZ019")) 1 limit))]
                (gen/fmap (fn [[a b c]] {:variant variant :words [a b] :case c})
                          (gen/tuple word word callout-case-gen))))))

(deftest callout-title-with-two-words-that-fit-wraps-onto-two-lines-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [variant words] c :case} two-word-case-gen]
                  (let [[a b] words
                        limit (title-limit variant)
                        lines (title-lines (render (assoc c
                                                          :variant variant
                                                          :label (str a " " b))))]
                    (if (<= (+ (count a) 1 (count b)) limit)
                      (= [(str a " " b)] lines)
                      (= [a b] lines)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest callout-title-only-drops-words-behind-a-trailing-ellipsis-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [label] :as c} callout-case-gen]
                  (let [lines (title-lines (render c))
                        shown (non-space (str/join " " lines))
                        truncated? (str/ends-with? shown "...")
                        kept (if truncated? (subs shown 0 (- (count shown) 3)) shown)
                        original (non-space label)]
                    (if truncated?
                      (str/starts-with? original kept)
                      (= original kept)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest callout-grows-and-shifts-rows-by-one-title-line-per-extra-line-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [variant] :as c} callout-case-gen]
                  (let [tree (render c)
                        one-line (render (assoc c :label "x"))
                        extra (* title-line-height (dec (count (title-lines tree))))
                        height #(:height (support/node-attrs (first-rect %)))]
                    (and (= extra (- (height tree) (height one-line)))
                         (= extra (- (first-row-y tree) (first-row-y one-line)))
                         (> (first-row-y tree)
                            (+ 18 extra))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- last-title-baseline
  [tree]
  (let [title (first (filter #(= :text (first %)) (support/hiccup-nodes tree)))
        tspans (filter #(= :tspan (first %)) (support/hiccup-nodes title))]
    (+ (:y (support/node-attrs title))
       (reduce + 0 (map #(:dy (support/node-attrs %)) tspans)))))

(defn- header-divider
  [tree]
  (support/node-attrs (first (filter #(= :line (first %)) (support/hiccup-nodes tree)))))

(deftest callout-header-divider-sits-between-the-last-title-line-and-the-first-row-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [c callout-case-gen]
                  (let [tree (render c)
                        {:keys [y1 y2]} (header-divider tree)]
                    (and (= y1 y2)
                         (< (last-title-baseline tree) y1)
                         (< y1 (first-row-y tree))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- title-line-offsets
  [tree]
  (let [title (first (filter #(= :text (first %)) (support/hiccup-nodes tree)))]
    (mapv #(:dy (support/node-attrs %))
          (filter #(= :tspan (first %)) (support/hiccup-nodes title)))))

(def ^:private wrapping-case-gen
  (gen/fmap (fn [[c token]] (assoc c :label token))
            (gen/tuple callout-case-gen long-token-gen)))

(deftest callout-wrapped-title-lines-each-drop-one-line-height-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [c (gen/one-of [callout-case-gen wrapping-case-gen])]
                  (let [tree (render c)
                        line-count (count (title-lines tree))]
                    (and (= (into [0] (repeat (dec line-count) title-line-height))
                            (title-line-offsets tree))
                         (= (+ 18 (* title-line-height (dec line-count)))
                            (last-title-baseline tree))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest callout-title-longer-than-one-line-is-drawn-on-two-rows-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [label variant] :as c} wrapping-case-gen]
                  (= (if (> (count label) (title-limit variant))
                       [0 title-line-height]
                       [0])
                     (title-line-offsets (render c)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest callout-card-stays-inside-the-chart-bounds-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [bounds] :as c} callout-case-gen]
                  (let [tree (render c)
                        rect (support/node-attrs (first-rect tree))
                        [tx ty] (translation tree)]
                    (and (>= tx 8)
                         (<= (+ tx (:width rect)) (- (:width bounds) 8))
                         (>= ty 8)
                         (<= (+ ty (:height rect)) (- (:height bounds) 8))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private allocation-gen
  (gen/fmap (fn [weights]
              (callout/allocation-summary
               (mapv #(str "perp:A" %) (range (count weights)))
               weights))
            (gen/vector (gen/double* {:min 0.01 :max 1 :NaN? false :infinite? false}) 1 6)))

(def ^:private text-case-gen
  (gen/fmap (fn [[c variant allocations]]
              (if (= :target variant)
                (assoc c :variant :target)
                (cond-> (assoc c :variant variant)
                  allocations (assoc :allocations allocations))))
            (gen/tuple callout-case-gen
                       (gen/elements [nil :target :blended])
                       (gen/one-of [(gen/return nil) allocation-gen]))))

(defn- render-with-allocations
  [{:keys [allocations] :as c}]
  (callout/callout {:bounds (:bounds c)
                    :data-role "callout-under-test"
                    :label (:label c)
                    :point (point-in (:bounds c) (:pct c))
                    :rows (:rows c)
                    :variant (:variant c)
                    :allocations allocations}))

(deftest callout-svg-text-uses-kebab-case-attrs-and-end-anchors-values-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [c text-case-gen]
                  (let [tree (render-with-allocations c)
                        values (concat (map :value (:rows c))
                                       (map :value (:rows (:allocations c))))
                        text-nodes (filter #(= :text (first %)) (support/hiccup-nodes tree))]
                    (and (empty? (support/banned-attr-hits tree))
                         (every?
                          (fn [value]
                            (let [matches (filter #(= [value] (support/node-strings %))
                                                  text-nodes)]
                              (and (seq matches)
                                   (every? #(= "end" (:text-anchor (support/node-attrs %)))
                                           matches))))
                          values)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private horizon-callout-case-gen
  (gen/fmap (fn [[c point horizons variant]]
              (assoc c
                     :variant variant
                     :rows (callout/point-rows
                            point
                            {:horizons (zipmap [:daily :weekly :monthly] horizons)})))
            (gen/tuple callout-case-gen
                       support/frontier-point-gen
                       (gen/vector support/positive-double-gen 3)
                       variant-gen)))

(deftest callout-horizon-divider-row-uses-kebab-case-stroke-attrs-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [c horizon-callout-case-gen]
                  (let [tree (render c)
                        lines (filter #(= :line (first %)) (support/hiccup-nodes tree))]
                    (and (= 1 (count (filter :divider? (:rows c))))
                         (= 2 (count lines))
                         (empty? (support/banned-attr-hits tree))
                         (every? #(= 1 (:stroke-width (support/node-attrs %))) lines)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest chart-hover-targets-never-use-title-nodes-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [chart-result support/chart-result-gen
                               mode support/overlay-mode-gen]
                  (let [tree (layers/chart-svg support/draft
                                               chart-result
                                               (support/chart-model-for chart-result mode))]
                    (empty? (filter #(= :title (first %)) (support/hiccup-nodes tree))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private label-char-gen
  (gen/elements (vec "abcdefghijklmnopqrstuvwxyz ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")))

(def ^:private safe-label-gen
  (gen/such-that #(not (str/blank? %))
                 (gen/fmap #(apply str %) (gen/vector label-char-gen 1 30))))

(def ^:private address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector (gen/elements (vec "0123456789abcdef")) 6 40)))

(def ^:private weight-case-gen
  (gen/one-of [(gen/double* {:min 0.01 :max 1 :NaN? false :infinite? false})
               (gen/double* {:min -1 :max -0.01 :NaN? false :infinite? false})
               (gen/return 0.0)
               (gen/return js/NaN)
               (gen/return js/Infinity)]))

(def ^:private instrument-gen
  (gen/tuple (gen/elements ["perp" "spot" "vault"])
             address-gen
             (gen/one-of [(gen/return nil) safe-label-gen])
             weight-case-gen))

(deftest allocation-rows-use-supplied-labels-and-base-symbols-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [specs (gen/vector instrument-gen 1 6)]
                  (let [indexed (map-indexed (fn [i [kind addr lbl w]]
                                               {:id (str kind ":" addr "-" i)
                                                :symbol (str addr)
                                                :label lbl
                                                :weight w})
                                             specs)
                        labels (into {} (keep (fn [{:keys [id label]}]
                                                (when label [id label]))
                                              indexed))
                        rows (:rows (callout/allocation-summary (mapv :id indexed)
                                                                (mapv :weight indexed)
                                                                labels))
                        kept (filter #(and (js/isFinite (:weight %)) (not (zero? (:weight %))))
                                     indexed)]
                    (and (= (map :id kept) (map :instrument-id rows))
                         (every? (fn [[expected row]]
                                   (= (or (:label expected) (:symbol expected))
                                      (:label row)))
                                 (map vector kept rows))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest vault-allocation-rows-show-the-vault-name-not-the-address-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [addr address-gen
                               name* safe-label-gen
                               weight (gen/double* {:min 0.01 :max 1 :NaN? false :infinite? false})]
                  (let [id (str "vault:" addr)
                        rows (:rows (callout/allocation-summary [id] [weight] {id name*}))]
                    (= [name*] (map :label rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private allocation-label-role-prefix
  "portfolio-optimizer-frontier-callout-allocation-label-")

(defn- nonzero-weight-count
  [weights]
  (count (filter #(and (js/isFinite %) (not (zero? %))) weights)))

(deftest frontier-point-callouts-label-allocations-with-the-result-labels-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [chart-result support/rich-chart-result-gen
                               mode support/overlay-mode-gen]
                  (let [model (support/chart-model-for chart-result mode)
                        tree (layers/chart-svg support/draft chart-result model)
                        names (set (vals (:labels-by-instrument chart-result)))
                        point-callouts (filter #(str/starts-with?
                                                 (str (:data-role (support/node-attrs %)))
                                                 "portfolio-optimizer-frontier-callout-frontier-")
                                               (support/hiccup-nodes tree))
                        label-nodes (filter #(str/starts-with?
                                              (str (:data-role (support/node-attrs %)))
                                              allocation-label-role-prefix)
                                            (mapcat support/hiccup-nodes point-callouts))
                        expected (reduce + 0 (map #(min 6 (nonzero-weight-count (:weights %)))
                                                  (:points model)))]
                    (and (= (count (:points model)) (count point-callouts))
                         (= expected (count label-nodes))
                         (every? #(contains? names (:data-full-label (support/node-attrs %)))
                                 label-nodes)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- group-key-without-label
  [instrument-id]
  (first (str/split (last (str/split instrument-id #":")) #"[/-]")))

(def ^:private exposure-instrument-gen
  (gen/tuple (gen/elements ["perp:P" "spot:S" "vault:0xabc"])
             (gen/one-of [(gen/return nil) support/name-gen])
             (gen/double* {:min -1 :max 1 :NaN? false :infinite? false})))

(deftest target-exposure-rows-group-by-the-result-label-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [specs (gen/vector exposure-instrument-gen 1 8)]
                  (let [ids (vec (map-indexed (fn [i [prefix]] (str prefix i)) specs))
                        labels (into {} (keep (fn [[id [_ label]]] (when label [id label]))
                                              (map vector ids specs)))
                        model (rebalance-model/target-exposure-table-model
                               {:instrument-ids ids
                                :target-weights (mapv #(nth % 2) specs)
                                :current-weights (vec (repeat (count ids) 0))
                                :labels-by-instrument labels})]
                    (= (map #(or (get labels %) (group-key-without-label %)) ids)
                       (map :asset (:rows model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private day-ms 86400000)

(defn- vault-engine-request
  [vault-address vault-name]
  (let [vault-id (str "vault:" vault-address)
        day (fn [n] (* n day-ms))
        btc-rows (mapv (fn [n] {:time-ms (day n) :close (str (+ 100 n))}) (range 12))
        vault-history (mapv (fn [n] [(day (* 2 n)) (+ 100 n)]) (range 6))]
    (fixtures/sample-engine-request
     {:draft (fixtures/sample-draft
              {:id "vault-labels"
               :universe [{:instrument-id "perp:BTC"
                           :market-type :perp
                           :coin "BTC"
                           :shortable? true}
                          {:instrument-id vault-id
                           :market-type :vault
                           :coin vault-id
                           :vault-address vault-address
                           :name vault-name
                           :shortable? false}]
               :objective {:kind :minimum-variance}
               :return-model {:kind :historical-mean}
               :risk-model {:kind :diagonal-shrink}
               :constraints {:long-only? true
                             :max-asset-weight 0.8
                             :rebalance-tolerance 0.001}})
      :history-data {:candle-history-by-coin {"BTC" btc-rows}
                     :funding-history-by-coin {"BTC" [{:time-ms (day 0)
                                                       :funding-rate-raw 0.0001}]}
                     :vault-details-by-address
                     {vault-address
                      {:portfolio
                       {:month
                        {:accountValueHistory vault-history
                         :pnlHistory (mapv (fn [[t v]] [t (- v 100)]) vault-history)}}}}}
      :market-cap-by-coin {"BTC" 600}
      :as-of-ms (day 11)})))

(def ^:private vault-address-gen
  (gen/fmap #(str "0x" (apply str %))
            (gen/vector (gen/elements (vec "0123456789abcdef")) 40)))

(deftest solved-results-carry-the-universe-labels-by-instrument-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [vault-address vault-address-gen
                               vault-name support/name-gen]
                  (let [vault-id (str "vault:" vault-address)
                        solved (engine/run-optimization
                                (vault-engine-request vault-address vault-name)
                                {:solve-problem (fn [_]
                                                  {:status :solved
                                                   :solver :fixture-solver
                                                   :weights [0.5 0.5]})})]
                    (and (= :solved (:status solved))
                         (= vault-name (get-in solved [:labels-by-instrument vault-id]))
                         (= "BTC" (get-in solved [:labels-by-instrument "perp:BTC"]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
