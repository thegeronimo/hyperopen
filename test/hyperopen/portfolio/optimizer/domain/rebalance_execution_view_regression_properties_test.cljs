(ns hyperopen.portfolio.optimizer.domain.rebalance-execution-view-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.application.execution-order-type :as execution-order-type]
            [hyperopen.portfolio.optimizer.domain.rebalance :as rebalance]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.execution-order-table :as execution-order-table]
            [hyperopen.views.portfolio.optimize.execution-strategy-band :as strategy-band]
            [hyperopen.views.portfolio.optimize.execution-tab :as execution-tab]
            [hyperopen.views.portfolio.optimize.format :as opt-format]))

(defn- abs-num
  [value]
  (js/Math.abs value))

(defn- finite?
  [value]
  (and (number? value) (js/isFinite value)))

(defn- kpi-parts
  [strip data-role]
  (let [[label-node value-node sub-node] (hiccup/node-children (hiccup/find-by-data-role strip data-role))]
    {:label (hiccup/node-text label-node)
     :value (hiccup/node-text value-node)
     :sub (when sub-node (hiccup/node-text sub-node))}))

(defn- diag-parts
  [rail label]
  (when-let [node (hiccup/find-first-node
                   rail
                   (fn [candidate]
                     (and (contains? (hiccup/node-class-set candidate) "optimizer-diag")
                          (= label (hiccup/node-text
                                    (first (hiccup/node-children
                                            (first (hiccup/node-children candidate)))))))))]
    (let [[_ value-node sub-node] (hiccup/node-children node)]
      {:value (hiccup/node-text value-node)
       :sub (when sub-node (hiccup/node-text sub-node))})))

(defn- floored?
  [text]
  (str/starts-with? text "≥ "))

(defn- parse-multiple
  [text]
  (js/parseFloat (str/replace text #"[,x]" "")))

(defn- plan-rows
  [preview]
  (let [plan (execution/build-execution-plan {:rebalance-preview preview})]
    {:summary (:summary plan)
     :rows (vec (map-indexed (fn [index row]
                               (assoc row :order-no (inc index) :instrument-label (:instrument-id row)))
                             (:rows plan)))}))

(defn- staged-model
  [summary selections]
  (merge {:phase :staged :summary summary :labels-by-instrument {} :params {}} selections))

(def ^:private perp-pool
  ["perp:BTC" "perp:ETH" "perp:SOL" "perp:xyz:XYZ" "perp:HYPE"])

(def ^:private perp-book-gen
  (gen/let [n (gen/choose 1 5)
            ids (gen/shuffle perp-pool)
            legs (gen/vector (gen/hash-map :current (gen/fmap #(/ % 100) (gen/choose -50 50))
                                           :target (gen/fmap #(/ % 100) (gen/choose -50 50))
                                           :price (gen/one-of [(gen/elements [1 100 60000])
                                                               (gen/double* {:min 0.5 :max 100000
                                                                             :NaN? false :infinite? false})]))
                             n)
            capital (gen/one-of [(gen/elements [10000 1000000])
                                 (gen/double* {:min 1000 :max 1000000 :NaN? false :infinite? false})])]
    {:capital capital
     :legs (conj (mapv #(assoc %1 :id %2) legs ids)
                 {:id "perp:READY" :current 0 :target 0.25 :price 100})}))

(defn- perp-book-opts
  [{:keys [capital legs]}]
  {:capital-usd capital
   :instrument-ids (mapv :id legs)
   :current-weights (mapv :current legs)
   :target-weights (mapv :target legs)
   :instruments-by-id (into {} (map (fn [{:keys [id]}]
                                      [id {:instrument-id id :instrument-type :perp
                                           :coin (last (str/split id #":"))}]))
                            legs)
   :prices-by-id (into {} (map (juxt :id :price)) legs)
   :default-fee-bps 4.5
   :maker-fee-bps 1.5})

(def ^:private phantom-row-gen
  (gen/let [id (gen/elements perp-pool)
            status (gen/elements [:blocked :blocked :skipped])
            reason (gen/elements [:unsupported-market-type :quantity-below-lot :within-tolerance])
            side (gen/elements [:buy :sell])
            amount (gen/one-of [(gen/elements [1 250 50000])
                                (gen/double* {:min 1 :max 100000 :NaN? false :infinite? false})])]
    {:row-id (str ":" id)
     :instrument-id (str ":" id)
     :instrument-label (str ":" id)
     :instrument-type :perp
     :status status
     :reason reason
     :side side
     :delta-notional-usd (if (= :buy side) amount (- amount))}))

(defn- sendable-total
  [rows side]
  (reduce + 0 (map #(abs-num (:delta-notional-usd %))
                   (filter #(and (= side (:side %))
                                 (not (contains? #{:blocked :skipped} (:status %))))
                           rows))))

(deftest staged-buys-and-sells-headline-excludes-blocked-and-skipped-rows-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [book perp-book-gen
                               phantoms (gen/vector phantom-row-gen 1 4)
                               phantom-first? gen/boolean]
                  (let [{:keys [summary rows]} (plan-rows (rebalance/build-rebalance-preview (perp-book-opts book)))
                        all-rows (vec (if phantom-first? (concat phantoms rows) (concat rows phantoms)))
                        totals (#'execution-tab/side-totals {} all-rows)
                        strip (#'execution-tab/kpi-strip (staged-model summary {:default-order-type :market}) all-rows)
                        buys (sendable-total all-rows :buy)
                        sells (sendable-total all-rows :sell)]
                    (and (= buys (:buys totals))
                         (= sells (:sells totals))
                         (= (str "+" (opt-format/format-usdc buys))
                            (:value (kpi-parts strip "portfolio-optimizer-execution-kpi-buys")))
                         (= (str "−" (opt-format/format-usdc sells))
                            (:value (kpi-parts strip "portfolio-optimizer-execution-kpi-sells")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest staged-margin-kpi-and-health-rail-report-gross-leverage-not-utilization-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [book perp-book-gen
                               gross-multiple (gen/one-of [(gen/elements [0.5 2 10])
                                                           (gen/double* {:min 0.5 :max 10 :NaN? false :infinite? false})])
                               used-share (gen/one-of [(gen/elements [0.05 1])
                                                       (gen/double* {:min 0.01 :max 1 :NaN? false :infinite? false})])]
                  (let [gross (* gross-multiple (:capital book))
                        preview (rebalance/build-rebalance-preview
                                 (assoc (perp-book-opts book)
                                        :current-gross-exposure-usdc gross
                                        :current-margin-used-usdc (* used-share gross)))
                        {:keys [summary rows]} (plan-rows preview)
                        margin (:margin summary)
                        model (staged-model summary {:default-order-type :market})
                        kpi (kpi-parts (#'execution-tab/kpi-strip model rows) "portfolio-optimizer-execution-kpi-margin")
                        rail (diag-parts (#'execution-tab/health-rail model rows) "Gross leverage after")
                        armed (hiccup/node-text
                               (hiccup/find-by-data-role
                                (#'execution-tab/armed-band (assoc model :ready-buys-usd 0 :ready-sells-usd 0) rows)
                                "portfolio-optimizer-execution-armed-figures"))
                        [_ armed-after armed-before] (re-find #"· leverage (-?[0-9.,]+)x \(was (-?[0-9.,]+)x\)" armed)
                        warn? (contains? #{:high-utilization :exceeds-equity} (:warning margin))
                        reports-leverage? (fn [text]
                                            (and (str/ends-with? text "x")
                                                 (not (str/includes? text "%"))
                                                 (<= (abs-num (- (parse-multiple text) (:after-gross-leverage margin)))
                                                     0.0051)))]
                    (and (finite? (:after-gross-leverage margin))
                         (str/starts-with? (:label kpi) "Gross leverage after")
                         (reports-leverage? (:value kpi))
                         (some? rail)
                         (reports-leverage? (:value rail))
                         (not (str/includes? armed "%"))
                         (some? armed-after)
                         (<= (abs-num (- (parse-multiple armed-after) (:after-gross-leverage margin))) 0.0051)
                         (<= (abs-num (- (parse-multiple armed-before) (:before-gross-leverage margin))) 0.0051)
                         (if warn?
                           (and (str/includes? (:sub kpi) "headroom")
                                (str/includes? (:sub rail) "headroom"))
                           (and (str/starts-with? (:sub kpi) "was ")
                                (<= (abs-num (- (parse-multiple (subs (first (str/split (:sub kpi) #" · ")) 4))
                                                (:before-gross-leverage margin)))
                                    0.0051)
                                (str/includes? (:sub kpi) " free")
                                (str/includes? (:sub rail) " free of ")
                                (str/includes? (:sub rail) " equity")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private live-book-row-gen
  (gen/hash-map :side (gen/elements [:buy :sell])
                :reference (gen/one-of [(gen/elements [100 2500 60000]) (gen/choose 100 100000)])
                :ladder (gen/vector (gen/tuple (gen/choose 0 400) (gen/fmap #(/ % 4) (gen/choose 1 20))) 1 5)
                :multiple (gen/one-of [(gen/elements [0.5 1.5 10 100])
                                       (gen/fmap #(/ % 10) (gen/choose 5 1000))])))

(defn- ladder-levels
  [side reference ladder]
  (mapv (fn [[offset-bps size]]
          (let [shift (* reference (/ offset-bps 10000))]
            {:px (str (if (= :buy side) (+ reference shift) (- reference shift)))
             :sz (str size)}))
        (sort-by first ladder)))

(def ^:private live-book-capital 1000000)

(defn- live-book-opts
  [specs maker-fee]
  (let [ids (mapv #(str "perp:L" %) (range (count specs)))]
    (cond-> {:capital-usd live-book-capital
             :instrument-ids ids
             :current-weights (mapv (constantly 0) ids)
             :target-weights (mapv (fn [{:keys [side reference ladder multiple]}]
                                     (* (if (= :buy side) 1 -1)
                                        (/ (* multiple reference (reduce + 0 (map second ladder)))
                                           live-book-capital)))
                                   specs)
             :instruments-by-id (into {} (map (fn [id] [id {:instrument-id id :instrument-type :perp :coin id}])) ids)
             :prices-by-id (zipmap ids (map :reference specs))
             :default-fee-bps 4.5
             :cost-contexts-by-id (zipmap ids
                                          (map (fn [{:keys [side reference ladder]}]
                                                 {:source :snapshot
                                                  (if (= :buy side) :asks :bids) (ladder-levels side reference ladder)})
                                               specs))}
      maker-fee (assoc :maker-fee-bps maker-fee))))

(defn- overrides-gen
  [types]
  (gen/fmap (fn [picks] (into {} (keep-indexed (fn [i t] (when t [(str "perp:L" i) t]))) picks))
            (gen/vector (gen/one-of [(gen/return nil) (gen/elements types)]) 3)))

(defn- ready-only
  [rows]
  (filterv #(= :ready (:status %)) rows))

(defn- expected-slip-text
  [{:keys [crossing? slippage-bps estimate-floor?]}]
  (let [text (str (opt-format/format-decimal slippage-bps {:maximum-fraction-digits 1}) " bp")]
    (if (and crossing? estimate-floor?) (str "≥ " text) text)))

(defn- editor-node
  [model row]
  (#'execution-order-table/order-editor-row model row 9))

(defn- editor-text
  [model row]
  (hiccup/node-text (editor-node model row)))

(defn- cost-stat-texts
  [editor label]
  (when-let [stat (hiccup/find-first-node
                   editor
                   (fn [node]
                     (and (contains? (hiccup/node-class-set node) "optimizer-exec-cost-stat")
                          (= label (hiccup/node-text (first (hiccup/node-children node)))))))]
    (mapv hiccup/node-text (rest (hiccup/node-children stat)))))

(defn- bp-text
  [bps]
  (str (opt-format/format-decimal bps {:maximum-fraction-digits 1}) " bp"))

(def ^:private flat-twap-note
  "no live book to slice — this is the same flat estimate a Market order pays")

(defn- clip-outruns-visible-book?
  [{:keys [notional-usd visible-notional-usd]} suborders]
  (boolean (and (finite? visible-notional-usd)
                (pos? visible-notional-usd)
                (> (/ notional-usd suborders) visible-notional-usd))))

(defn- editor-discloses-crossing-cost?
  [model row]
  (let [crossing (execution-order-type/effective-crossing-cost model row)
        twap? (= :twap (execution-order-type/effective-type model row))
        minutes (:twap-min (execution-order-type/row-params model row))
        cost (:cost row)
        editor (editor-node model row)
        text (hiccup/node-text editor)
        coverage (:depth-coverage cost)
        split? (finite? (:spread-bps cost))
        worked? (and twap? split?)]
    (and (= [(bp-text (:slippage-bps crossing)) (opt-format/format-usdc (:estimated-slippage-usd crossing))]
            (cost-stat-texts editor "Price cost"))
         (if split?
           (and (= [(bp-text (:impact-bps crossing)) (opt-format/format-usdc (:impact-usd crossing))]
                   (cost-stat-texts editor (if worked? "Book impact (worked)" "Book impact")))
                (nil? (cost-stat-texts editor (if worked? "Book impact" "Book impact (worked)"))))
           true)
         (= (and twap? (not split?)) (str/includes? text flat-twap-note))
         (if (and twap? (:twap-adjusted? crossing))
           (and (str/includes? text (str "worked as " (:suborders crossing) " clips over " minutes "m"))
                (if (> (:impact-bps cost) 1e-6)
                  (< (:slippage-bps crossing) (:slippage-bps cost))
                  (<= (:slippage-bps crossing) (:slippage-bps cost)))
                (= (clip-outruns-visible-book? cost (:suborders crossing))
                   (boolean (:slice-exceeds-visible-depth? crossing))
                   (str/includes? text "each clip still exceeds the visible book")))
           true)
         (if twap?
           (str/includes? text (str (rebalance/twap-venue-suborder-count minutes (:notional-usd cost))
                                    " clips · one every "))
           true)
         (= (boolean (:estimate-floor? crossing))
            (str/includes? text "price cost is a floor (≥)"))
         (if (= :insufficient-visible-depth (:depth-status cost))
           (str/includes? text (str "book covers "
                                    (opt-format/format-decimal (* 100 coverage) {:maximum-fraction-digits 1})
                                    "% of order"))
           (not (str/includes? text "book covers"))))))

(deftest staged-cost-surfaces-mark-depth-floors-and-price-twap-rows-sliced-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [specs (gen/vector live-book-row-gen 1 3)
                               default-type (gen/elements [:market :twap])
                               overrides (overrides-gen [:market :twap])]
                  (let [{:keys [summary rows]} (plan-rows (rebalance/build-rebalance-preview (live-book-opts specs 1.5)))
                        rows (ready-only rows)
                        model (staged-model summary {:default-order-type default-type :overrides overrides})
                        crossings (map #(execution-order-type/effective-crossing-cost model %) rows)
                        floor? (boolean (some :estimate-floor? crossings))
                        slip-usd (reduce + 0 (map :estimated-slippage-usd crossings))
                        strip (#'execution-tab/kpi-strip model rows)
                        rail (#'execution-tab/health-rail model rows)
                        price-kpi (:value (kpi-parts strip "portfolio-optimizer-execution-kpi-price-cost"))
                        all-in-kpi (:value (kpi-parts strip "portfolio-optimizer-execution-kpi-all-in"))
                        price-diag (:value (diag-parts rail "Est. price cost"))
                        all-in-diag (:value (diag-parts rail "Est. all-in cost"))]
                    (and (seq rows)
                         (every? (fn [row]
                                   (let [cost (:cost row)
                                         spec (nth specs (js/parseInt (subs (:instrument-id row) 6)))]
                                     (and (= (= :insufficient-visible-depth (:depth-status cost))
                                             (boolean (:estimate-floor? cost)))
                                          (cond
                                            (> (:multiple spec) 1.01) (:estimate-floor? cost)
                                            (< (:multiple spec) 0.99) (not (:estimate-floor? cost))
                                            :else true))))
                                 rows)
                         (= floor? (floored? price-kpi) (floored? price-diag)
                            (floored? all-in-kpi) (floored? all-in-diag))
                         (str/ends-with? price-kpi (opt-format/format-usdc slip-usd))
                         (str/ends-with? price-diag (opt-format/format-usdc slip-usd))
                         (every? (fn [[row crossing]]
                                   (= (expected-slip-text crossing)
                                      (hiccup/node-text
                                       (#'execution-order-table/slip-cell
                                        model row (execution-order-type/effective-type model row) :ready nil))))
                                 (map vector rows crossings))
                         (every? #(editor-discloses-crossing-cost? model %) rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest staged-cost-surfaces-mark-totals-incomplete-when-a-resting-fee-is-unknown-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [specs (gen/vector live-book-row-gen 1 3)
                               maker-fee (gen/one-of [(gen/return nil) (gen/elements [1.5 0.5 3])])
                               default-type (gen/elements [:passive :limit :market :twap])
                               overrides (overrides-gen [:passive :limit :market :twap])]
                  (let [{:keys [summary rows]} (plan-rows (rebalance/build-rebalance-preview (live-book-opts specs maker-fee)))
                        rows (ready-only rows)
                        model (staged-model summary {:default-order-type default-type :overrides overrides})
                        resting? #(contains? execution-order-type/resting-types (execution-order-type/effective-type model %))
                        unknown? (and (nil? maker-fee) (boolean (some resting? rows)))
                        floor? (boolean (some #(:estimate-floor? (execution-order-type/effective-crossing-cost model %)) rows))
                        strip (#'execution-tab/kpi-strip model rows)
                        rail (#'execution-tab/health-rail model rows)
                        fees-kpi (kpi-parts strip "portfolio-optimizer-execution-kpi-fees")
                        all-in-kpi (kpi-parts strip "portfolio-optimizer-execution-kpi-all-in")
                        fees-diag (diag-parts rail "Est. fees")
                        all-in-diag (diag-parts rail "Est. all-in cost")
                        unknown-note? #(str/includes? % "a row's fee is unknown")]
                    (and (seq rows)
                         (= unknown? (floored? (:value fees-kpi)) (floored? (:value fees-diag)))
                         (= (or unknown? floor?) (floored? (:value all-in-kpi)) (floored? (:value all-in-diag)))
                         (= unknown? (unknown-note? (:sub all-in-kpi)) (unknown-note? (:sub all-in-diag)))
                         (every? (fn [row]
                                   (= (and (resting? row) (nil? maker-fee))
                                      (str/includes? (editor-text model row)
                                                     "fee unknown for this order type")))
                                 rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest editor-tells-a-twap-row-without-a-live-book-it-pays-the-flat-market-estimate-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [book perp-book-gen
                               order-type (gen/elements [:market :twap :passive :limit])]
                  (let [{:keys [summary rows]} (plan-rows (rebalance/build-rebalance-preview (perp-book-opts book)))
                        rows (ready-only rows)
                        model (staged-model summary {:default-order-type order-type})
                        market-model (staged-model summary {:default-order-type :market})]
                    (and (seq rows)
                         (every? (fn [row]
                                   (let [editor (editor-node model row)
                                         text (hiccup/node-text editor)]
                                     (and (not (finite? (get-in row [:cost :spread-bps])))
                                          (= (= :twap order-type) (str/includes? text flat-twap-note))
                                          (not (str/includes? text "worked as "))
                                          (nil? (cost-stat-texts editor "Book impact (worked)"))
                                          (if (= :twap order-type)
                                            (= (cost-stat-texts (editor-node market-model row) "Price cost")
                                               (cost-stat-texts editor "Price cost"))
                                            true))))
                                 rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- sliced-or-one-shot
  [model row]
  (let [cost (:cost row)]
    (case (execution-order-type/effective-type model row)
      :market cost
      :twap (rebalance/twap-cost cost (:twap-min (execution-order-type/row-params model row)))
      nil)))

(defn- expected-all-in-label
  [model rows]
  (let [priced (map (fn [row] [(:cost row) (sliced-or-one-shot model row)]) rows)
        fee-of (fn [[cost crossing]] (if crossing (:estimated-fee-usd cost) (:maker-fee-usd cost)))
        slip (reduce + 0 (map (fn [[_ crossing]] (if crossing (:estimated-slippage-usd crossing) 0)) priced))
        fees (reduce + 0 (map #(if (finite? (fee-of %)) (fee-of %) 0) priced))
        lower-bound? (boolean (some (fn [[_ crossing :as pair]]
                                      (or (not (finite? (fee-of pair)))
                                          (and crossing (:estimate-floor? crossing))))
                                    priced))
        text (opt-format/format-usdc (+ slip fees))]
    (if lower-bound? (str "≥ " text) text)))

(deftest high-cost-warning-lists-sliced-costs-and-lower-bound-all-in-savings-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [specs (gen/vector live-book-row-gen 1 3)
                               maker-fee (gen/elements [nil 1.5])
                               default-type (gen/elements [:market :twap])
                               overrides (overrides-gen [:market :twap :passive])]
                  (let [{:keys [summary rows]} (plan-rows (rebalance/build-rebalance-preview (live-book-opts specs maker-fee)))
                        rows (ready-only rows)
                        model (staged-model summary {:default-order-type default-type :overrides overrides})
                        flagged (->> rows
                                     (keep (fn [row]
                                             (when-let [crossing (sliced-or-one-shot model row)]
                                               (when (>= (:slippage-bps crossing) execution-order-type/high-cost-crossing-bps)
                                                 [row (:slippage-bps crossing)]))))
                                     (sort-by (comp - second)))
                        rested (update model :overrides into (map (fn [[row _]] [(:row-id row) :passive]) flagged))
                        banner (#'strategy-band/high-cost-warning model rows)
                        text (hiccup/node-text banner)]
                    (and (seq rows)
                         (if (empty? flagged)
                           (nil? banner)
                           (and (str/includes? text (str (count flagged) (if (= 1 (count flagged)) " order crosses" " orders cross")
                                                         " the spread at ≥ 20 bp estimated cost: "
                                                         (str/join " · " (map (fn [[row bps]]
                                                                                (str (:instrument-label row) " " (bp-text bps)))
                                                                              flagged))))
                                (str/includes? text (str " cuts est. all-in cost from "
                                                         (expected-all-in-label model rows)
                                                         " to "
                                                         (expected-all-in-label rested rows)
                                                         " — but "))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
