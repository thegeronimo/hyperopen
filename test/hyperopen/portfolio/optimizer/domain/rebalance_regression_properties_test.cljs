(ns hyperopen.portfolio.optimizer.domain.rebalance-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.domain.rebalance :as rebalance]))

(def ^:private tolerance 1e-6)

(defn- abs-num
  [value]
  (js/Math.abs value))

(defn- slack
  [& values]
  (* tolerance (apply max 1 (map abs-num values))))

(defn- near?
  [a b]
  (<= (abs-num (- a b)) (slack a b)))

(defn- at-most?
  [a b]
  (<= a (+ b (slack a b))))

(defn- finite?
  [value]
  (and (number? value) (js/isFinite value)))

(def ^:private reference-price-gen
  (gen/one-of [(gen/elements [100 250 2500 60000])
               (gen/choose 100 100000)]))

(def ^:private level-size-gen
  (gen/fmap #(/ % 4) (gen/choose 1 20)))

(def ^:private ladder-spec-gen
  (gen/vector (gen/tuple (gen/choose 0 400) level-size-gen) 1 5))

(def ^:private side-gen
  (gen/elements [:buy :sell]))

(def ^:private fallback-bps-gen
  (gen/one-of [(gen/elements [1 25 100])
               (gen/choose 1 100)]))

(defn- sorted-spec
  [spec]
  (vec (sort-by first spec)))

(defn- ladder-levels
  [side reference spec]
  (mapv (fn [[offset-bps size]]
          (let [shift (* reference (/ offset-bps 10000))
                price (if (= :buy side) (+ reference shift) (- reference shift))]
            {:px (str price) :sz (str size)}))
        (sorted-spec spec)))

(defn- visible-size
  [spec]
  (reduce + 0 (map second spec)))

(defn- visible-vwap-slippage-bps
  [spec]
  (/ (reduce + 0 (map (fn [[offset size]] (* offset size)) spec))
     (visible-size spec)))

(defn- thin-book-opts
  [{:keys [side reference spec multiple fallback]}]
  (let [capital (* multiple (visible-size spec) reference)]
    {:capital-usd capital
     :instrument-ids ["perp:THIN"]
     :current-weights [0]
     :target-weights [(if (= :buy side) 1 -1)]
     :instruments-by-id {"perp:THIN" {:instrument-id "perp:THIN"
                                      :instrument-type :perp
                                      :coin "THIN"}}
     :prices-by-id {"perp:THIN" reference}
     :fallback-slippage-bps fallback
     :cost-contexts-by-id {"perp:THIN" {:source :snapshot
                                        (if (= :buy side) :asks :bids)
                                        (ladder-levels side reference spec)}}}))

(defn- thin-book-cost
  [book]
  (get-in (rebalance/build-rebalance-preview (thin-book-opts book))
          [:rows 0 :cost]))

(def ^:private overrun-multiple-gen
  (gen/one-of [(gen/elements [1.5 2 3 10 100])
               (gen/fmap #(/ % 10) (gen/choose 15 5000))]))

(def ^:private id-pool
  ["perp:BTC" "perp:ETH" "perp:SOL" "perp:xyz:XYZ" "spot:@107" "spot:PURR"])

(def ^:private weight-gen
  (gen/fmap #(/ % 100) (gen/choose -50 50)))

(def ^:private price-gen
  (gen/one-of [(gen/elements [0.01 1 100 60000])
               (gen/double* {:min 0.01 :max 100000 :NaN? false :infinite? false})]))

(def ^:private capital-gen
  (gen/one-of [(gen/elements [1000 10000 1000000])
               (gen/double* {:min 1000 :max 1000000 :NaN? false :infinite? false})]))

(defn- instrument-type-of
  [instrument-id]
  (if (str/starts-with? instrument-id "spot:") :spot :perp))

(def ^:private holding-gen
  (gen/hash-map :current weight-gen
                :target (gen/one-of [(gen/return nil) weight-gen])
                :price price-gen))

(def ^:private book-gen
  (gen/let [n (gen/choose 0 5)
            ids (gen/shuffle id-pool)
            holdings (gen/vector holding-gen n)
            ready-target (gen/fmap #(/ % 100) (gen/choose 10 50))
            capital capital-gen
            rebalance-tolerance (gen/elements [0 0.001 0.005 0.01])]
    {:capital capital
     :rebalance-tolerance rebalance-tolerance
     :holdings (conj (mapv #(assoc %1 :id %2) holdings ids)
                     {:id "perp:READY" :current 0 :target ready-target :price 100})}))

(defn- book-opts
  [{:keys [capital rebalance-tolerance holdings]}]
  {:capital-usd capital
   :rebalance-tolerance rebalance-tolerance
   :instrument-ids (mapv :id holdings)
   :current-weights (mapv :current holdings)
   :target-weights (mapv :target holdings)
   :instruments-by-id (into {}
                            (map (fn [{:keys [id]}]
                                   [id {:instrument-id id
                                        :instrument-type (instrument-type-of id)
                                        :coin id}]))
                            holdings)
   :prices-by-id (into {} (map (juxt :id :price)) holdings)})

(defn- ready-rows
  [preview]
  (filter #(= :ready (:status %)) (:rows preview)))

(defn- subset-gen
  [ids value-gen]
  (gen/fmap (fn [pairs] (into {} (keep (fn [[id keep? v]] (when keep? [id v]))) pairs))
            (apply gen/tuple (map (fn [id] (gen/tuple (gen/return id) gen/boolean value-gen)) ids))))

(deftest depth-extrapolated-slippage-grows-with-order-size-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [side side-gen
                               reference reference-price-gen
                               spec ladder-spec-gen
                               fallback fallback-bps-gen
                               multiple overrun-multiple-gen
                               growth (gen/elements [1 1.5 2 5 10 50])]
                  (let [book {:side side :reference reference :spec spec :fallback fallback}
                        smaller (thin-book-cost (assoc book :multiple multiple))
                        larger (thin-book-cost (assoc book :multiple (* multiple growth)))
                        small-bps (:slippage-bps smaller)
                        large-bps (:slippage-bps larger)]
                    (and (= :depth-extrapolated (:source smaller) (:source larger))
                         (at-most? fallback small-bps)
                         (at-most? small-bps large-bps)
                         (or (< multiple 3)
                             (> small-bps (+ fallback (slack fallback))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest depth-extrapolated-slippage-never-beats-the-visible-book-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [side side-gen
                               reference reference-price-gen
                               spec ladder-spec-gen
                               fallback fallback-bps-gen
                               multiple (gen/fmap #(/ % 10) (gen/choose 11 50))]
                  (let [cost (thin-book-cost {:side side :reference reference :spec spec
                                              :fallback fallback :multiple multiple})]
                    (at-most? (max fallback (visible-vwap-slippage-bps spec))
                              (:slippage-bps cost)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest depth-extrapolated-slippage-is-a-capped-flagged-floor-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [side side-gen
                               reference reference-price-gen
                               spec ladder-spec-gen
                               fallback fallback-bps-gen
                               multiple (gen/one-of [(gen/elements [10 100 1000])
                                                     (gen/choose 10 1000)])]
                  (let [cost (thin-book-cost {:side side :reference reference :spec spec
                                              :fallback fallback :multiple multiple})
                        bps (:slippage-bps cost)
                        visible-notional (reduce + 0 (map (fn [{:keys [px sz]}]
                                                            (* (js/parseFloat px) (js/parseFloat sz)))
                                                          (ladder-levels side reference spec)))]
                    (and (finite? bps)
                         (at-most? bps rebalance/max-extrapolated-slippage-bps)
                         (pos? (* reference (- 1 (/ bps 10000))))
                         (true? (:estimate-floor? cost))
                         (near? multiple (:depth-overrun cost))
                         (near? (/ 1 multiple) (:depth-coverage cost))
                         (near? visible-notional (:visible-notional-usd cost))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- minutes-rank
  [minutes]
  (if (and (finite? minutes) (pos? minutes)) minutes 0))

(def ^:private twap-minutes-gen
  (gen/one-of [(gen/elements [nil ##NaN 0 1 5 10 20 60 240])
               (gen/choose 0 240)]))

(def ^:private bps-gen
  (gen/one-of [(gen/elements [0 1 25 500])
               (gen/double* {:min 0 :max 500 :NaN? false :infinite? false})]))

(deftest twap-cost-sits-between-spread-and-one-shot-and-falls-with-runtime-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [spread bps-gen
                               impact bps-gen
                               notional (gen/double* {:min 100 :max 1e7 :NaN? false :infinite? false})
                               minutes-a twap-minutes-gen
                               minutes-b twap-minutes-gen]
                  (let [one-shot (+ spread impact)
                        cost {:spread-bps spread
                              :impact-bps impact
                              :slippage-bps one-shot
                              :notional-usd notional
                              :estimated-slippage-usd (* notional (/ one-shot 10000))}
                        [shorter longer] (sort-by minutes-rank [minutes-a minutes-b])
                        short-twap (rebalance/twap-cost cost shorter)
                        long-twap (rebalance/twap-cost cost longer)
                        bps (:slippage-bps short-twap)]
                    (and (true? (:twap-adjusted? short-twap))
                         (near? spread (:spread-bps short-twap))
                         (at-most? spread bps)
                         (at-most? (+ spread (* 0.5 rebalance/twap-permanent-impact-fraction impact)) bps)
                         (at-most? bps one-shot)
                         (at-most? (:impact-bps short-twap) impact)
                         (or (<= impact 1e-6) (< bps one-shot))
                         (at-most? (:slippage-bps long-twap) bps)
                         (near? (* notional (/ bps 10000)) (:estimated-slippage-usd short-twap))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest twap-clip-count-respects-runtime-floor-and-grows-with-runtime-property-test
  (let [floor-count (rebalance/twap-suborder-count rebalance/twap-min-runtime-minutes)
        result (tc/quick-check
                200
                (prop/for-all [minutes-a twap-minutes-gen
                               minutes-b twap-minutes-gen
                               notional (gen/one-of [(gen/return nil)
                                                     (gen/double* {:min 1 :max 1e7 :NaN? false :infinite? false})])]
                  (let [[shorter longer] (sort-by minutes-rank [minutes-a minutes-b])
                        short-bound (rebalance/twap-suborder-count shorter)
                        venue (rebalance/twap-venue-suborder-count shorter notional)]
                    (and (<= floor-count short-bound (rebalance/twap-suborder-count longer))
                         (or (> (minutes-rank shorter) rebalance/twap-min-runtime-minutes)
                             (= floor-count short-bound))
                         (<= 2 venue short-bound)
                         (<= venue (rebalance/twap-venue-suborder-count longer notional))
                         (= venue (:suborders (rebalance/twap-cost {:spread-bps 1 :impact-bps 1 :notional-usd notional}
                                                                   shorter)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest twap-cost-passes-unsplit-estimates-through-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [slippage bps-gen
                               notional (gen/double* {:min 100 :max 1e7 :NaN? false :infinite? false})
                               floor? gen/boolean
                               minutes twap-minutes-gen]
                  (let [usd (* notional (/ slippage 10000))
                        twap (rebalance/twap-cost {:slippage-bps slippage
                                                   :notional-usd notional
                                                   :estimated-slippage-usd usd
                                                   :estimate-floor? floor?}
                                                  minutes)]
                    (and (false? (:twap-adjusted? twap))
                         (= slippage (:slippage-bps twap))
                         (= usd (:estimated-slippage-usd twap))
                         (= floor? (:estimate-floor? twap))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest fee-estimate-charges-default-fee-unless-overridden-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [book book-gen
                               default-fee (gen/one-of [(gen/elements [4.5 0.1 20])
                                                        (gen/double* {:min 0.1 :max 20 :NaN? false :infinite? false})])
                               overrides (subset-gen (conj id-pool "perp:READY")
                                                     (gen/fmap #(/ % 10) (gen/choose 1 200)))]
                  (let [preview (rebalance/build-rebalance-preview
                                 (assoc (book-opts book)
                                        :default-fee-bps default-fee
                                        :fee-bps-by-id overrides))
                        rows (ready-rows preview)
                        expected-fee (fn [row]
                                       (* (abs-num (:delta-notional-usd row))
                                          (/ (get overrides (:instrument-id row) default-fee) 10000)))]
                    (and (seq rows)
                         (every? (fn [row]
                                   (let [fee-usd (get-in row [:cost :estimated-fee-usd])]
                                     (and (= (get overrides (:instrument-id row) default-fee)
                                             (get-in row [:cost :fee-bps]))
                                          (pos? fee-usd)
                                          (near? (expected-fee row) fee-usd))))
                                 rows)
                         (near? (reduce + 0 (map expected-fee rows))
                                (get-in preview [:summary :estimated-fees-usd]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- exposure-change-usd
  [capital {:keys [current-weight target-weight]}]
  (* capital (- (abs-num target-weight) (abs-num current-weight))))

(deftest margin-impact-charges-account-leverage-not-one-x-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [book book-gen
                               gross-multiple (gen/one-of [(gen/elements [2 0.5 10])
                                                           (gen/double* {:min 0.5 :max 10 :NaN? false :infinite? false})])
                               used-share (gen/one-of [(gen/elements [0.2 1])
                                                       (gen/double* {:min 0.01 :max 1 :NaN? false :infinite? false})])
                               leverage-by-id (subset-gen id-pool (gen/choose 1 50))]
                  (let [{:keys [capital holdings]} book
                        gross (* gross-multiple capital)
                        used (* used-share gross)
                        preview (rebalance/build-rebalance-preview
                                 (assoc (book-opts book)
                                        :current-gross-exposure-usdc gross
                                        :current-margin-used-usdc used
                                        :leverage-by-id leverage-by-id))
                        margin (get-in preview [:summary :margin])
                        rows (ready-rows preview)
                        account-leverage (/ gross used)
                        expected-impact (reduce + 0
                                                (map (fn [row]
                                                       (/ (exposure-change-usd capital row)
                                                          (get leverage-by-id (:instrument-id row) account-leverage)))
                                                     (filter #(= :perp (:instrument-type %)) rows)))
                        gross-change (reduce + 0 (map (fn [{:keys [current-weight target-weight]}]
                                                        (- (abs-num target-weight) (abs-num current-weight)))
                                                      rows))]
                    (and (seq holdings)
                         (near? expected-impact (:estimated-impact-usd margin))
                         (near? (- capital (max 0 (+ used expected-impact))) (:free-margin-usd margin))
                         (near? gross-multiple (:before-gross-leverage margin))
                         (near? gross-change (- (:after-gross-leverage margin)
                                                (:before-gross-leverage margin)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest margin-gross-falls-back-to-the-rows-own-exposure-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [book book-gen
                               used-share (gen/double* {:min 0.01 :max 1 :NaN? false :infinite? false})]
                  (let [{:keys [capital holdings]} book
                        row-gross (* capital (reduce + 0 (map #(abs-num (:current %)) holdings)))
                        used (* used-share (max row-gross capital))
                        preview (rebalance/build-rebalance-preview
                                 (assoc (book-opts book) :current-margin-used-usdc used))
                        margin (get-in preview [:summary :margin])
                        leverage (if (pos? row-gross) (/ row-gross used) 1)
                        expected-impact (reduce + 0 (map #(/ (exposure-change-usd capital %) leverage)
                                                         (filter #(= :perp (:instrument-type %))
                                                                 (ready-rows preview))))]
                    (and (near? (/ row-gross capital) (:before-gross-leverage margin))
                         (near? expected-impact (:estimated-impact-usd margin))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- without-excluded
  [book]
  (update book :holdings #(filterv (comp some? :target) %)))

(deftest missing-target-holds-the-position-instead-of-selling-to-zero-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [book book-gen]
                  (let [opts (book-opts book)
                        preview (rebalance/build-rebalance-preview opts)
                        traded (rebalance/build-rebalance-preview (book-opts (without-excluded book)))
                        pairs (map vector (:holdings book) (:rows preview))
                        excluded (filter (comp nil? :target first) pairs)
                        summary-keys [:ready-count :blocked-count :within-tolerance-count
                                      :gross-trade-notional-usd :estimated-fees-usd
                                      :estimated-slippage-usd]]
                    (and (every? (fn [[holding row]]
                                   (and (= :excluded (:status row))
                                        (= :none (:side row))
                                        (zero? (:delta-notional-usd row))
                                        (nil? (:target-weight row))
                                        (nil? (:cost row))
                                        (= (:current holding) (:current-weight row))))
                                 excluded)
                         (= (count excluded) (get-in preview [:summary :excluded-count]))
                         (= (:rows traded)
                            (vec (keep (fn [[holding row]] (when (some? (:target holding)) row)) pairs)))
                         (= (select-keys (:summary traded) summary-keys)
                            (select-keys (:summary preview) summary-keys))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private maker-fee-gen
  (gen/one-of [(gen/elements [nil ##NaN ##Inf ##-Inf "1.5" 0 1.5])
               (gen/double* {:min 0.01 :max 20 :NaN? false :infinite? false})]))

(deftest maker-fee-is-unknown-rather-than-zero-when-not-supplied-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [book book-gen
                               maker-fee maker-fee-gen]
                  (let [opts (cond-> (book-opts book)
                               (some? maker-fee) (assoc :maker-fee-bps maker-fee))
                        rows (ready-rows (rebalance/build-rebalance-preview opts))]
                    (and (seq rows)
                         (every? (fn [row]
                                   (let [cost (:cost row)
                                         notional (abs-num (:delta-notional-usd row))]
                                     (if (finite? maker-fee)
                                       (and (= maker-fee (:maker-fee-bps cost))
                                            (near? (* notional (/ maker-fee 10000)) (:maker-fee-usd cost))
                                            (or (zero? maker-fee) (pos? (:maker-fee-usd cost))))
                                       (and (not (contains? cost :maker-fee-bps))
                                            (not (contains? cost :maker-fee-usd))))))
                                 rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
