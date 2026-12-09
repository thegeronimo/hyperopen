(ns hyperopen.portfolio.optimizer.domain.rebalance-wiring-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.domain.trading.core :as trading-core]
            [hyperopen.portfolio.optimizer.application.engine.payload :as payload]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.application.execution-order-type :as execution-order-type]
            [hyperopen.portfolio.optimizer.application.rebalance-preview :as rebalance-preview]
            [hyperopen.portfolio.optimizer.application.request-builder :as request-builder]
            [hyperopen.portfolio.optimizer.contracts.constants :as contracts-constants]
            [hyperopen.portfolio.optimizer.contracts.specs :as specs]
            [hyperopen.portfolio.optimizer.domain.rebalance :as rebalance]
            [hyperopen.portfolio.optimizer.instrument-keyed-codec :as codec]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.execution-order-table :as execution-order-table]
            [hyperopen.views.portfolio.optimize.execution-shared :as execution-shared]
            [hyperopen.views.portfolio.optimize.execution-strategy-band :as strategy-band]
            [hyperopen.views.portfolio.optimize.format :as opt-format]))

(def ^:private tolerance 1e-6)

(defn- abs-num
  [value]
  (js/Math.abs value))

(defn- slack
  [& values]
  (* tolerance (apply max 1 (map abs-num values))))

(defn- near?
  [a b]
  (and (number? a) (number? b) (<= (abs-num (- a b)) (slack a b))))

(defn- finite?
  [value]
  (and (number? value) (js/isFinite value)))

(def ^:private id-pool
  ["perp:BTC" "perp:ETH" "perp:SOL" "perp:xyz:XYZ" "spot:@107" "spot:PURR"])

(defn- instrument-type-of
  [instrument-id]
  (if (str/starts-with? instrument-id "spot:") :spot :perp))

(def ^:private coin-by-id
  {"perp:xyz:XYZ" "xyz:XYZ" "spot:@107" "HYPE"})

(def ^:private market-alias-by-id
  {"perp:xyz:XYZ" "perp:XYZ" "spot:@107" "spot:HYPE"})

(defn- instrument
  [instrument-id]
  {:instrument-id instrument-id
   :instrument-type (instrument-type-of instrument-id)
   :coin (get coin-by-id instrument-id (last (str/split instrument-id #":")))})

(def ^:private weight-gen
  (gen/fmap #(/ % 100) (gen/choose -50 50)))

(def ^:private price-gen
  (gen/one-of [(gen/elements [0.01 1 100 60000])
               (gen/double* {:min 0.01 :max 100000 :NaN? false :infinite? false})]))

(def ^:private capital-gen
  (gen/one-of [(gen/elements [1000 10000 1000000])
               (gen/double* {:min 1000 :max 1000000 :NaN? false :infinite? false})]))

(def ^:private book-gen
  (gen/let [n (gen/choose 0 5)
            ids (gen/shuffle id-pool)
            holdings (gen/vector (gen/hash-map :current weight-gen
                                               :target (gen/one-of [(gen/return nil) weight-gen])
                                               :price price-gen)
                                 n)
            ready-target (gen/fmap #(/ % 100) (gen/choose 10 50))
            capital capital-gen]
    {:capital capital
     :holdings (conj (mapv #(assoc %1 :id %2) holdings ids)
                     {:id "perp:READY" :current 0 :target ready-target :price 100})}))

(defn- subset-gen
  [ids value-gen]
  (gen/fmap (fn [pairs] (into {} (keep (fn [[id keep? v]] (when keep? [id v]))) pairs))
            (apply gen/tuple (map (fn [id] (gen/tuple (gen/return id) gen/boolean value-gen)) ids))))

(defn- domain-opts
  [{:keys [capital holdings]}]
  {:capital-usd capital
   :instrument-ids (mapv :id holdings)
   :current-weights (mapv :current holdings)
   :target-weights (mapv :target holdings)
   :instruments-by-id (into {} (map (juxt :id (comp instrument :id))) holdings)
   :prices-by-id (into {} (map (juxt :id :price)) holdings)})

(defn- portfolio-request
  [{:keys [capital holdings]} {:keys [capital-extra execution-assumptions constraints]}]
  {:current-portfolio {:capital (merge {:nav-usdc capital} capital-extra)
                       :by-instrument (into {}
                                            (map (fn [{:keys [id current price]}]
                                                   [id {:instrument-id id
                                                        :market-type (instrument-type-of id)
                                                        :coin (:coin (instrument id))
                                                        :weight current
                                                        :mark-price price}]))
                                            holdings)}
   :universe (mapv (comp instrument :id) holdings)
   :constraints (or constraints {})
   :execution-assumptions (merge {:prices-by-id (into {} (map (juxt :id :price)) holdings)}
                                 execution-assumptions)})

(defn- solved-result
  [holdings]
  (let [targeted (filter (comp some? :target) holdings)]
    {:status :solved
     :instrument-ids (mapv :id targeted)
     :target-weights (mapv :target targeted)}))

(defn- refreshed-preview
  [request result]
  (:rebalance-preview (rebalance-preview/result-with-refreshed-rebalance-preview request result)))

(defn- ready-rows
  [preview]
  (filter #(= :ready (:status %)) (:rows preview)))

(deftest worker-boundary-restores-current-portfolio-weight-ids-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [weights (subset-gen id-pool weight-gen)]
                  (let [solved {:status "solved" :current-portfolio-weights-by-instrument weights}
                        crossed (js->clj (clj->js solved) :keywordize-keys true)
                        normalized (codec/normalize-worker-boundary crossed)]
                    (= weights (:current-portfolio-weights-by-instrument normalized)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest refreshed-preview-never-spawns-colon-prefixed-phantom-legs-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [book book-gen]
                  (let [holdings (:holdings book)
                        keyword-weights (into {} (map (fn [{:keys [id current]}] [(keyword id) current])) holdings)
                        solved (assoc (solved-result holdings)
                                      :current-portfolio-weights-by-instrument keyword-weights)
                        preview (refreshed-preview (portfolio-request book {}) solved)
                        row-ids (map :instrument-id (:rows preview))]
                    (and (seq row-ids)
                         (not-any? #(str/starts-with? % ":") row-ids)
                         (= (set (map :id holdings)) (set row-ids))
                         (= (count row-ids) (count (distinct row-ids)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private schedule-maker-fee-bps
  (* 100 (:maker trading-core/default-fees)))

(deftest both-preview-build-sites-charge-the-schedule-fees-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [book book-gen
                               default-fee (gen/one-of [(gen/elements [4.5 0.1 20])
                                                        (gen/double* {:min 0.1 :max 20 :NaN? false :infinite? false})])]
                  (let [holdings (:holdings book)
                        request (portfolio-request book {:execution-assumptions {:default-fee-bps default-fee}})
                        frontend (refreshed-preview request (solved-result holdings))
                        worker (#'payload/rebalance-preview request
                                                            (mapv :id holdings)
                                                            (mapv :current holdings)
                                                            (mapv #(or (:target %) (:current %)) holdings))
                        charged? (fn [row]
                                   (let [cost (:cost row)
                                         notional (abs-num (:delta-notional-usd row))]
                                     (and (= default-fee (:fee-bps cost))
                                          (pos? (:estimated-fee-usd cost))
                                          (near? (* notional (/ default-fee 10000)) (:estimated-fee-usd cost))
                                          (near? schedule-maker-fee-bps (:maker-fee-bps cost))
                                          (pos? (:maker-fee-usd cost)))))]
                    (and (seq (ready-rows frontend))
                         (seq (ready-rows worker))
                         (every? charged? (ready-rows frontend))
                         (every? charged? (ready-rows worker))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest execution-assumptions-always-carry-a-positive-schedule-fee-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [fee-mode (gen/elements [nil :taker :maker :bogus "taker"])
                               fallback (gen/one-of [(gen/return nil) (gen/choose 1 100)])]
                  (let [normalized (#'request-builder/normalize-execution-assumptions
                                    (cond-> {:fee-mode fee-mode}
                                      fallback (assoc :fallback-slippage-bps fallback)))
                        fee (:default-fee-bps normalized)
                        taker (request-builder/fee-bps-for-mode :taker)]
                    (and (finite? fee)
                         (pos? fee)
                         (near? contracts-constants/maker-fee-bps (request-builder/fee-bps-for-mode :maker))
                         (near? (* 100 (:taker trading-core/default-fees)) taker)
                         (if (= :maker fee-mode)
                           (near? contracts-constants/maker-fee-bps fee)
                           (near? taker fee))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest execution-assumptions-contract-rejects-non-finite-default-fee-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [fee (gen/one-of [(gen/elements [##NaN ##Inf ##-Inf "4.5" :taker [4.5]])
                                                (gen/return nil)
                                                (gen/double* {:min -100 :max 100 :NaN? false :infinite? false})])]
                  (= (or (nil? fee) (finite? fee))
                     (boolean (#'specs/execution-assumptions? {:fee-mode :taker :default-fee-bps fee})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest refreshed-preview-charges-margin-at-account-leverage-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [book book-gen
                               gross-multiple (gen/one-of [(gen/elements [2 0.5 10])
                                                           (gen/double* {:min 0.5 :max 10 :NaN? false :infinite? false})])
                               used-share (gen/one-of [(gen/elements [0.2 1])
                                                       (gen/double* {:min 0.01 :max 1 :NaN? false :infinite? false})])]
                  (let [{:keys [capital holdings]} book
                        gross (* gross-multiple capital)
                        used (* used-share gross)
                        preview (refreshed-preview
                                 (portfolio-request book {:capital-extra {:gross-exposure-usdc gross
                                                                          :total-margin-used-usdc used}})
                                 (solved-result holdings))
                        margin (get-in preview [:summary :margin])
                        perp-exposure-change (reduce + 0 (map (fn [{:keys [current-weight target-weight]}]
                                                                (* capital (- (abs-num target-weight)
                                                                              (abs-num current-weight))))
                                                              (filter #(= :perp (:instrument-type %))
                                                                      (ready-rows preview))))]
                    (and (near? gross-multiple (:before-gross-leverage margin))
                         (near? (* perp-exposure-change (/ used gross)) (:estimated-impact-usd margin))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest refreshed-preview-holds-untargeted-holdings-unless-blocklisted-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [book book-gen
                               blocklist-style (gen/vector (gen/elements [:none :id :alias]) 7)]
                  (let [holdings (:holdings book)
                        styles (zipmap (map :id holdings) blocklist-style)
                        blocklist (vec (keep (fn [{:keys [id]}]
                                               (case (get styles id)
                                                 :id id
                                                 :alias (get market-alias-by-id id id)
                                                 nil))
                                             holdings))
                        preview (refreshed-preview (portfolio-request book {:constraints {:blocklist blocklist}})
                                                   (solved-result holdings))
                        rows-by-id (into {} (map (juxt :instrument-id identity)) (:rows preview))]
                    (every? (fn [{:keys [id target]}]
                              (let [row (get rows-by-id id)]
                                (cond
                                  (some? target) (= target (:target-weight row))
                                  (not= :none (get styles id)) (= 0 (:target-weight row))
                                  :else (and (= :excluded (:status row))
                                             (nil? (:target-weight row))))))
                            holdings))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest execution-plan-skips-excluded-holdings-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [book book-gen]
                  (let [preview (rebalance/build-rebalance-preview (domain-opts book))
                        plan (execution/build-execution-plan {:rebalance-preview preview})
                        pairs (map vector (:rows preview) (:rows plan))
                        excluded (filter #(= :excluded (:status (first %))) pairs)]
                    (and (every? (fn [[_ plan-row]]
                                   (and (= :skipped (:status plan-row))
                                        (= :excluded-from-optimization (:reason plan-row))
                                        (nil? (:intent plan-row))))
                                 excluded)
                         (= (count (filter (comp nil? :target) (:holdings book))) (count excluded))
                         (<= (count excluded) (get-in plan [:summary :skipped-count]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private level-size-gen
  (gen/fmap #(/ % 4) (gen/choose 1 20)))

(def ^:private tight-touch-steep-book-row-gen
  (gen/hash-map :side (gen/elements [:buy :sell])
                :reference (gen/one-of [(gen/elements [100 2500 60000]) (gen/choose 100 100000)])
                :ladder (gen/fmap (fn [[touch deeper]] (into [touch] deeper))
                                  (gen/tuple (gen/tuple (gen/choose 0 12) level-size-gen)
                                             (gen/vector (gen/tuple (gen/choose 20 120) level-size-gen) 1 4)))
                :multiple (gen/fmap #(/ % 10) (gen/choose 5 30))))

(def ^:private live-book-row-gen
  (gen/one-of
   [tight-touch-steep-book-row-gen
    (gen/hash-map :side (gen/elements [:buy :sell])
                  :reference (gen/one-of [(gen/elements [100 2500 60000]) (gen/choose 100 100000)])
                  :ladder (gen/vector (gen/tuple (gen/choose 0 400) level-size-gen) 1 5)
                  :multiple (gen/one-of [(gen/elements [0.5 1.5 10 100])
                                         (gen/fmap #(/ % 10) (gen/choose 5 1000))]))]))

(defn- ladder-levels
  [side reference ladder]
  (mapv (fn [[offset-bps size]]
          (let [shift (* reference (/ offset-bps 10000))]
            {:px (str (if (= :buy side) (+ reference shift) (- reference shift)))
             :sz (str size)}))
        (sort-by first ladder)))

(def ^:private live-book-capital 1000000)

(defn- live-book-opts
  [specs]
  (let [ids (mapv #(str "perp:L" %) (range (count specs)))]
    {:capital-usd live-book-capital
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
     :maker-fee-bps 1.5
     :cost-contexts-by-id (zipmap ids
                                  (map (fn [{:keys [side reference ladder]}]
                                         {:source :snapshot
                                          (if (= :buy side) :asks :bids) (ladder-levels side reference ladder)})
                                       specs))}))

(defn- staged-rows
  [preview]
  (filter #(= :ready (:status %))
          (:rows (execution/build-execution-plan {:rebalance-preview preview}))))

(defn- sliced-bps
  [row]
  (:slippage-bps (rebalance/twap-cost (:cost row) (:twap-min (execution-order-type/row-params {} row)))))

(deftest twap-projection-slices-impact-below-market-and-keeps-floors-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [specs (gen/vector live-book-row-gen 1 3)]
                  (let [rows (staged-rows (rebalance/build-rebalance-preview (live-book-opts specs)))
                        market (execution-shared/type-aware-costs {:default-order-type :market} rows)
                        twap (execution-shared/type-aware-costs {:default-order-type :twap} rows)
                        passive (execution-shared/type-aware-costs {:default-order-type :passive} rows)
                        any-impact? (some #(> (get-in % [:cost :impact-usd]) 1e-9) rows)
                        any-floor? (boolean (some #(get-in % [:cost :estimate-floor?]) rows))]
                    (and (seq rows)
                         (every? (fn [row]
                                   (let [one-shot (get-in row [:cost :slippage-bps])
                                         sliced (:slippage-bps (execution-order-type/effective-crossing-cost
                                                                {:default-order-type :twap} row))]
                                     (if (> (get-in row [:cost :impact-bps]) 1e-6)
                                       (< sliced one-shot)
                                       (near? sliced one-shot))))
                                 rows)
                         (if any-impact?
                           (< (:slippage-usd twap) (:slippage-usd market))
                           (near? (:slippage-usd twap) (:slippage-usd market)))
                         (zero? (:slippage-usd passive))
                         (= any-floor? (:floor? market) (:floor? twap))
                         (false? (:floor? passive))
                         (every? (fn [row]
                                   (and (= (boolean (get-in row [:cost :estimate-floor?]))
                                           (:floor? (#'execution-order-table/cost-breakdown
                                                     {:default-order-type :market} row)))
                                        (false? (:floor? (#'execution-order-table/cost-breakdown
                                                          {:default-order-type :limit} row)))))
                                 rows)
                         (= (set (keep (fn [row]
                                         (when (>= (sliced-bps row) execution-order-type/high-cost-crossing-bps)
                                           (:row-id row)))
                                       rows))
                            (set (map :row-id (strategy-band/high-cost-crossing-rows
                                               {:default-order-type :twap} rows))))
                         (= any-floor? (str/includes? (#'strategy-band/tile-consequence {} :market rows) "≥"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest high-cost-warning-rows-clear-the-bar-when-slicing-takes-them-under-it-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [specs (gen/vector tight-touch-steep-book-row-gen 1 3)]
                  (let [rows (staged-rows (rebalance/build-rebalance-preview (live-book-opts specs)))
                        bar execution-order-type/high-cost-crossing-bps
                        flagged-ids (fn [order-type]
                                      (set (map :row-id (strategy-band/high-cost-crossing-rows
                                                         {:default-order-type order-type} rows))))]
                    (and (seq rows)
                         (= (set (keep #(when (>= (sliced-bps %) bar) (:row-id %)) rows))
                            (flagged-ids :twap))
                         (= (set (keep #(when (>= (get-in % [:cost :slippage-bps]) bar) (:row-id %)) rows))
                            (flagged-ids :market))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest resting-rows-without-a-maker-fee-mark-totals-incomplete-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [book book-gen
                               maker-fee (gen/one-of [(gen/return nil) (gen/elements [1.5 0.5 3])])]
                  (let [preview (rebalance/build-rebalance-preview
                                 (cond-> (assoc (domain-opts book) :default-fee-bps 4.5)
                                   maker-fee (assoc :maker-fee-bps maker-fee)))
                        rows (staged-rows preview)
                        passive (execution-shared/type-aware-costs {:default-order-type :passive} rows)
                        market (execution-shared/type-aware-costs {:default-order-type :market} rows)
                        unknown? (nil? maker-fee)
                        breakdowns (map #(#'execution-order-table/cost-breakdown {:default-order-type :passive} %) rows)]
                    (and (seq rows)
                         (= unknown? (:fees-unknown? passive))
                         (= unknown? (execution-shared/cost-total-incomplete? passive))
                         (= unknown? (str/includes? (execution-shared/fee-mix-label passive) "fee unknown"))
                         (near? (reduce + 0 (map #(or (get-in % [:cost :maker-fee-usd]) 0) rows))
                                (:fees-usd passive))
                         (false? (:fees-unknown? market))
                         (every? (fn [breakdown]
                                   (if unknown?
                                     (and (not (:fee-known? breakdown))
                                          (nil? (:all-in-usd breakdown)))
                                     (and (:fee-known? breakdown)
                                          (pos? (:all-in-usd breakdown)))))
                                 breakdowns)
                         (= unknown? (str/includes? (#'strategy-band/tile-consequence {} :passive rows) "≥"))
                         (str/includes? (#'strategy-band/tile-consequence {} :twap rows) "same as Market")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- parse-leading-number
  [text]
  (js/parseFloat (str/replace (str/replace text #"^was " "") #"[,x]" "")))

(deftest execution-margin-copy-reports-account-leverage-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [book book-gen
                               gross-multiple (gen/double* {:min 0.5 :max 10 :NaN? false :infinite? false})
                               used-share (gen/double* {:min 0.01 :max 1 :NaN? false :infinite? false})]
                  (let [{:keys [capital]} book
                        gross (* gross-multiple capital)
                        margin (get-in (rebalance/build-rebalance-preview
                                        (assoc (domain-opts book)
                                               :current-gross-exposure-usdc gross
                                               :current-margin-used-usdc (* used-share gross)))
                                       [:summary :margin])
                        label (execution-shared/leverage-after-label margin)
                        sub (execution-shared/leverage-headroom-sub margin)
                        warn? (contains? #{:high-utilization :exceeds-equity} (:warning margin))]
                    (and (str/ends-with? label "x")
                         (<= (abs-num (- (parse-leading-number label) (:after-gross-leverage margin))) 0.0051)
                         (= warn? (execution-shared/margin-warn? margin))
                         (if warn?
                           (str/includes? sub "headroom")
                           (and (str/starts-with? sub "was ")
                                (<= (abs-num (- (parse-leading-number sub) (:before-gross-leverage margin)))
                                    0.0051)
                                (str/includes? sub (str (execution-shared/format-compact-usd
                                                         (:free-margin-usd margin))
                                                        " free"))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest skipped-excluded-holdings-render-as-held-not-sold-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [book book-gen]
                  (let [preview (rebalance/build-rebalance-preview (domain-opts book))
                        plan-rows (map-indexed (fn [index row]
                                                 (assoc row :order-no (inc index)
                                                        :instrument-label (:instrument-id row)))
                                               (:rows (execution/build-execution-plan
                                                       {:rebalance-preview preview})))
                        excluded (filter #(= :excluded-from-optimization (:reason %)) plan-rows)
                        section (#'execution-order-table/skipped-section {} (vec plan-rows))
                        row-text (fn [row]
                                   (hiccup/node-text
                                    (hiccup/find-by-data-role
                                     section
                                     (str "portfolio-optimizer-execution-order-row-"
                                          (#'execution-order-table/data-role-token (:instrument-id row))))))]
                    (and (= (count (filter (comp nil? :target) (:holdings book))) (count excluded))
                         (every? (fn [row]
                                   (let [text (row-text row)]
                                     (and (str/includes? text "hold")
                                          (str/includes? text "held, not sold")
                                          (str/includes? text "—")
                                          (not (str/includes? text "$"))
                                          (str/includes? (opt-format/keyword-label (:reason row)) "held"))))
                                 excluded)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
