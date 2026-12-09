(ns hyperopen.portfolio.fee-schedule-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.portfolio.fee-schedule :as fee-schedule]))

(def ^:private market-type-gen
  (gen/elements (mapv :value fee-schedule/market-type-options)))

(def ^:private hip3-market-type-gen
  (gen/elements (filterv #(str/starts-with? (name %) "hip3-")
                         (map :value fee-schedule/market-type-options))))

(def ^:private referral-gen
  (gen/elements (mapv :value fee-schedule/referral-discount-options)))

(def ^:private staking-gen
  (gen/elements (mapv :value fee-schedule/staking-tier-options)))

(def ^:private rebate-gen
  (gen/elements (mapv :value fee-schedule/maker-rebate-tier-options)))

(def ^:private rebate-adjustment
  {:tier-1 -0.001 :tier-2 -0.002 :tier-3 -0.003})

(def ^:private rebate-scale-by-market-type
  {:spot 1
   :spot-aligned-quote 1.5
   :spot-stable-pair 0.2
   :spot-aligned-stable-pair 0.3
   :perps 1
   :hip3-perps 1
   :hip3-perps-growth-mode 0.1
   :hip3-perps-aligned-quote 1.25
   :hip3-perps-growth-mode-aligned-quote 0.125})

(defn- run-property
  [n property]
  (let [result (tc/quick-check n property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- parse-percent
  [text]
  (js/parseFloat (str/replace text "%" "")))

(defn- scenario
  [referral staking rebate]
  {:referral-discount referral
   :staking-tier staking
   :maker-rebate-tier rebate})

(deftest maker-rebate-shifts-every-row-maker-rate-by-tier-adjustment-property-test
  (run-property
   200
   (prop/for-all [market-type market-type-gen
                  referral referral-gen
                  staking staking-gen
                  tier (gen/elements [:tier-1 :tier-2 :tier-3])]
     (let [without (fee-schedule/fee-schedule-rows market-type (scenario referral staking :none))
           with (fee-schedule/fee-schedule-rows market-type (scenario referral staking tier))
           adjustment (* (get rebate-adjustment tier)
                         (get rebate-scale-by-market-type market-type))]
       (and (= (count without) (count with))
            (every? true?
                    (map (fn [base rebated]
                           (< (js/Math.abs (- (parse-percent (:maker rebated))
                                              (parse-percent (:maker base))
                                              adjustment))
                              1.1e-4))
                         without
                         with)))))))

(deftest maker-rebate-leaves-taker-column-unchanged-property-test
  (run-property
   200
   (prop/for-all [market-type market-type-gen
                  referral referral-gen
                  staking staking-gen
                  tier rebate-gen]
     (= (mapv :taker (fee-schedule/fee-schedule-rows market-type (scenario referral staking :none)))
        (mapv :taker (fee-schedule/fee-schedule-rows market-type (scenario referral staking tier)))))))

(def ^:private hip3-quarter-scale-denominator 4)

(def ^:private rebate-thousandths
  {:none 0 :tier-1 1 :tier-2 2 :tier-3 3})

(defn- keep-percent
  [options value]
  (js/Math.round (* 100 (- 1 (:discount (some #(when (= value (:value %)) %) options))))))

(defn- quarter-scale-maker-factor-quarters
  [scale-quarters]
  (if (< scale-quarters hip3-quarter-scale-denominator)
    (+ hip3-quarter-scale-denominator scale-quarters)
    (* 2 scale-quarters)))

(defn- aligned-rebate-factor-ratio
  [market-type scale-quarters]
  (cond
    (not (str/includes? (name market-type) "aligned-quote")) [1 1]
    (< scale-quarters hip3-quarter-scale-denominator) [(+ 6 scale-quarters)
                                                        (+ hip3-quarter-scale-denominator scale-quarters)]
    :else [5 4]))

(defn- exact-hip3-maker-rate
  [market-type scale-quarters referral staking tier base-maker]
  (let [growth-denominator (if (str/includes? (name market-type) "growth-mode") 10 1)
        [aligned-numerator aligned-denominator] (aligned-rebate-factor-ratio market-type scale-quarters)
        denominator (* 1000 100 hip3-quarter-scale-denominator 100 growth-denominator aligned-denominator)
        numerator (- (* (js/Math.round (* 1000 base-maker))
                        (keep-percent fee-schedule/staking-tier-options staking)
                        (quarter-scale-maker-factor-quarters scale-quarters)
                        (keep-percent fee-schedule/referral-discount-options referral)
                        aligned-denominator)
                     (* (get rebate-thousandths tier)
                        aligned-numerator
                        (/ denominator (* 1000 growth-denominator aligned-denominator))))]
    {:numerator numerator
     :value (/ numerator denominator)}))

(def ^:private perps-base-makers
  (mapv :maker @#'fee-schedule/perps-rates))

(def ^:private max-scale-quarters 12)

(defn- maker-text-matches-exact-rate?
  [text {:keys [numerator value]}]
  (if (zero? numerator)
    (= "0%" text)
    (<= (js/Math.abs (- (parse-percent text) value)) 5.0001e-5)))

(defn- exact-cancellation-scenario?
  [market-type [scale-quarters referral staking tier]]
  (some (fn [base-maker]
          (and (pos? base-maker)
               (zero? (:numerator (exact-hip3-maker-rate market-type scale-quarters referral staking tier base-maker)))))
        perps-base-makers))

(def ^:private exact-cancellation-scenarios-by-market-type
  (into {}
        (for [market-type (filter #(str/starts-with? (name %) "hip3-")
                                  (map :value fee-schedule/market-type-options))]
          [market-type
           (filterv #(exact-cancellation-scenario? market-type %)
                    (for [scale-quarters (range (inc max-scale-quarters))
                          referral (map :value fee-schedule/referral-discount-options)
                          staking (map :value fee-schedule/staking-tier-options)
                          tier (map :value fee-schedule/maker-rebate-tier-options)]
                      [scale-quarters referral staking tier]))])))

(defn- hip3-scenario-maker-texts-match-exact-rates?
  [market-type [scale-quarters referral staking tier]]
  (let [rows (fee-schedule/fee-schedule-rows
              market-type
              (assoc (scenario referral staking tier)
                     :active-fee-context {:deployer-fee-scale (/ scale-quarters hip3-quarter-scale-denominator)}))]
    (every? true?
            (map (fn [row base-maker]
                   (maker-text-matches-exact-rate?
                    (:maker row)
                    (exact-hip3-maker-rate market-type scale-quarters referral staking tier base-maker)))
                 rows
                 perps-base-makers))))

(deftest hip3-maker-rates-print-exact-zero-as-canonical-zero-property-test
  (is (seq (mapcat val exact-cancellation-scenarios-by-market-type)))
  (run-property
   200
   (prop/for-all [market-type hip3-market-type-gen
                  scale-quarters (gen/choose 0 max-scale-quarters)
                  referral referral-gen
                  staking staking-gen
                  tier rebate-gen]
     (every? #(hip3-scenario-maker-texts-match-exact-rates? market-type %)
             (cons [scale-quarters referral staking tier]
                   (get exact-cancellation-scenarios-by-market-type market-type))))))

(deftest hip3-market-type-without-active-market-keeps-selection-and-default-scale-property-test
  (run-property
   200
   (prop/for-all [market-type hip3-market-type-gen
                  referral referral-gen
                  staking staking-gen
                  tier rebate-gen]
     (let [state {:portfolio-ui {:fee-schedule-market-type market-type
                                 :fee-schedule-referral-discount referral
                                 :fee-schedule-staking-tier staking
                                 :fee-schedule-maker-rebate-tier tier}
                  :portfolio {:user-fees nil}}
           model (fee-schedule/fee-schedule-model state)
           reference (fee-schedule/fee-schedule-rows
                      market-type
                      (assoc (scenario referral staking tier)
                             :active-fee-context {:deployer-fee-scale 1}))]
       (and (= market-type (:selected-market-type model))
            (= reference (:rows model))
            (= reference (fee-schedule/fee-schedule-rows market-type (scenario referral staking tier))))))))

(deftest hip3-market-options-stay-enabled-without-active-market-property-test
  (run-property
   100
   (prop/for-all [market-type market-type-gen]
     (let [model (fee-schedule/fee-schedule-model
                  {:portfolio-ui {:fee-schedule-market-type market-type}
                   :portfolio {:user-fees nil}})]
       (and (= market-type (:selected-market-type model))
            (= (count fee-schedule/market-type-options) (count (:market-options model)))
            (every? (fn [option]
                      (and (not (:disabled? option))
                           (not (contains? option :helper))))
                    (:market-options model)))))))

(def ^:private non-unit-scale-quarters-gen
  (gen/such-that #(not= hip3-quarter-scale-denominator %)
                 (gen/choose 0 max-scale-quarters)))

(def ^:private active-market-gen
  (gen/elements [{:hip3? false :dex "xyz" :market {:dex "xyz" :market-type :spot :coin "xyz:ABC"}}
                 {:hip3? false :dex "xyz" :market {:dex "xyz" :market-type :spot :stable-pair? true}}
                 {:hip3? false :dex "xyz" :market {:dex "xyz" :coin "xyz:ABC"}}
                 {:hip3? false :dex "" :market {:dex "  " :market-type :perp :coin "BTC"}}
                 {:hip3? true :dex "xyz" :market {:dex "xyz" :market-type :perp :coin "xyz:ABC"}}
                 {:hip3? true :dex "xyz" :market {:dex " xyz " :market-type :perp :growth-mode? true}}]))

(defn- rows-at-scale
  [market-type referral staking tier scale]
  (fee-schedule/fee-schedule-rows
   market-type
   (assoc (scenario referral staking tier)
          :active-fee-context {:deployer-fee-scale scale})))

(deftest hip3-preview-uses-dex-fee-scale-only-when-active-market-is-hip3-property-test
  (run-property
   200
   (prop/for-all [market-type hip3-market-type-gen
                  {:keys [hip3? dex market]} active-market-gen
                  scale-quarters non-unit-scale-quarters-gen
                  referral referral-gen
                  staking staking-gen
                  tier rebate-gen]
     (let [dex-scale (/ scale-quarters hip3-quarter-scale-denominator)
           model (fee-schedule/fee-schedule-model
                  {:active-market market
                   :perp-dex-fee-config-by-name {dex {:deployer-fee-scale dex-scale}}
                   :portfolio-ui {:fee-schedule-market-type market-type
                                  :fee-schedule-referral-discount referral
                                  :fee-schedule-staking-tier staking
                                  :fee-schedule-maker-rebate-tier tier}
                   :portfolio {:user-fees nil}})
           unit-rows (rows-at-scale market-type referral staking tier 1)
           dex-rows (rows-at-scale market-type referral staking tier dex-scale)]
       (and (= market-type (:selected-market-type model))
            (not= unit-rows dex-rows)
            (= (if hip3? dex-rows unit-rows) (:rows model)))))))
