(ns hyperopen.api.endpoints.account.portfolio-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.endpoints.account.portfolio :as portfolio]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-equity-view :as view]
            [hyperopen.views.account-equity.format :as format]
            [hyperopen.views.account-equity.metrics :as metrics]))

(def ^:private padding-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements [" " "\t" "\n"]) 0 3)))

(def ^:private known-mode-gen
  (gen/elements ["unifiedAccount" "portfolioMargin" "dexAbstraction"
                 "default" "disabled" "UnifiedAccount" "dexabstraction"]))

(def ^:private raw-mode-gen
  (gen/one-of [known-mode-gen
               gen/string
               gen/string-alphanumeric
               (gen/return nil)
               gen/keyword
               gen/small-integer]))

(def ^:private padded-mode-gen
  (gen/let [core raw-mode-gen
            left padding-gen
            right padding-gen]
    (if (string? core)
      (str left core right)
      core)))

(defn- expected-mode
  [raw]
  (if (contains? #{"unifiedAccount" "portfolioMargin"}
                 (some-> raw str str/trim))
    :unified
    :classic))

(deftest abstraction-mode-is-unified-only-for-unified-account-and-portfolio-margin-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [raw padded-mode-gen]
                  (let [mode (portfolio/normalize-user-abstraction-mode raw)]
                    (and (contains? #{:unified :classic} mode)
                         (= (expected-mode raw) mode)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest dex-abstraction-is-always-classic-regardless-of-padding-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [left padding-gen
                               right padding-gen]
                  (= :classic
                     (portfolio/normalize-user-abstraction-mode
                      (str left "dexAbstraction" right)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private cents-gen
  (gen/choose 1 10000000))

(defn- cents->text
  [cents]
  (.toFixed (/ cents 100) 2))

(defn- approx=
  [expected actual]
  (and (number? actual)
       (< (js/Math.abs (- expected actual)) 1e-6)))

(defn- summary
  [account-value]
  {:accountValue account-value
   :totalNtlPos "0.0"
   :totalRawUsd "0.0"
   :totalMarginUsed "0.0"})

(defn- dex-clearinghouse
  [account-value]
  {:marginSummary (summary account-value)
   :crossMarginSummary (summary account-value)
   :crossMaintenanceMarginUsed "0.0"
   :assetPositions []})

(defn- dex-name
  [idx]
  (str "dx" idx))

(defn- usdc-dex-markets
  [dex-count]
  (into {}
        (map (fn [idx]
               (let [dex (dex-name idx)
                     coin (str dex ":GOLD")]
                 [(str "perp:" coin) {:key (str "perp:" coin)
                                      :market-type :perp
                                      :dex dex
                                      :coin coin
                                      :base "GOLD"
                                      :quote "USDC"}])))
        (range dex-count)))

(defn- spot-with-usdc
  [usdc-total]
  {:meta {:tokens [{:index 0 :name "USDC" :weiDecimals 6}]
          :universe []}
   :clearinghouse-state {:balances (if usdc-total
                                     [{:coin "USDC" :token 0 :hold "0.0"
                                       :total usdc-total :entryNtl "0"}]
                                     [])}})

(defn- account-state
  [{:keys [mode base-account-value usdc-total dex-cents]}]
  {:account {:mode mode}
   :webdata2 (cond-> {:spotAssetCtxs []}
               base-account-value (assoc :clearinghouseState
                                         (dex-clearinghouse base-account-value)))
   :spot (spot-with-usdc usdc-total)
   :asset-selector {:market-by-key (usdc-dex-markets (count dex-cents))}
   :perp-dex-clearinghouse (into {}
                                 (map-indexed (fn [idx cents]
                                                [(dex-name idx)
                                                 (dex-clearinghouse (cents->text cents))]))
                                 dex-cents)})

(defn- fresh-metrics
  [state]
  (view/reset-account-equity-metrics-cache!)
  (let [result (view/account-equity-metrics state)]
    (view/reset-account-equity-metrics-cache!)
    result))

(defn- cents-sum
  [cents]
  (/ (reduce + 0 cents) 100))

(def ^:private unified-without-portfolio-rows-gen
  (gen/let [dex-cents (gen/vector cents-gen 1 3)
            base-account-value (gen/elements [nil "0.0" "0"])
            usdc-total (gen/elements [nil "0.0"])]
    {:mode :unified
     :base-account-value base-account-value
     :usdc-total usdc-total
     :dex-cents dex-cents}))

(deftest unified-account-value-display-falls-back-to-spot-plus-perps-without-portfolio-rows-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [spec unified-without-portfolio-rows-gen]
                  (let [metrics (fresh-metrics (account-state spec))]
                    (and (nil? (:portfolio-value metrics))
                         (approx= (cents-sum (:dex-cents spec))
                                  (:account-value-display metrics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private unified-with-portfolio-rows-gen
  (gen/let [dex-cents (gen/vector cents-gen 0 3)
            base-cents cents-gen
            usdc-cents cents-gen]
    {:mode :unified
     :base-account-value (cents->text base-cents)
     :usdc-total (cents->text usdc-cents)
     :usdc-cents usdc-cents
     :dex-cents dex-cents}))

(deftest unified-account-value-display-prefers-portfolio-value-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [spec unified-with-portfolio-rows-gen]
                  (let [metrics (fresh-metrics (account-state spec))]
                    (and (approx= (/ (:usdc-cents spec) 100)
                                  (:portfolio-value metrics))
                         (approx= (/ (:usdc-cents spec) 100)
                                  (:account-value-display metrics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private classic-gen
  (gen/let [dex-cents (gen/vector cents-gen 0 3)
            base-cents (gen/one-of [(gen/return nil) cents-gen])
            usdc-cents (gen/one-of [(gen/return nil) cents-gen])]
    {:mode :classic
     :base-account-value (some-> base-cents cents->text)
     :base-cents base-cents
     :usdc-total (some-> usdc-cents cents->text)
     :usdc-cents usdc-cents
     :dex-cents dex-cents}))

(deftest classic-account-value-display-is-spot-plus-perps-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [spec classic-gen]
                  (let [{:keys [usdc-cents base-cents dex-cents]} spec
                        metrics (fresh-metrics (account-state spec))
                        perps-cents (concat (when base-cents [base-cents]) dex-cents)
                        expected-cents (concat (when usdc-cents [usdc-cents]) perps-cents)]
                    (if (seq expected-cents)
                      (approx= (cents-sum expected-cents)
                               (:account-value-display metrics))
                      (nil? (:account-value-display metrics))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private maybe-amount-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap #(/ % 100) (gen/choose -10000000 10000000))]))

(defn- display-without-portfolio
  [spot perps]
  (#'metrics/derive-account-value-display nil spot perps))

(deftest account-value-display-without-portfolio-is-additive-in-spot-and-perps-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [spot maybe-amount-gen
                               perps maybe-amount-gen]
                  (let [both (display-without-portfolio spot perps)
                        spot-only (display-without-portfolio spot nil)
                        perps-only (display-without-portfolio nil perps)]
                    (and (= spot spot-only)
                         (= perps perps-only)
                         (if (and (nil? spot) (nil? perps))
                           (nil? both)
                           (approx= (+ (or spot-only 0) (or perps-only 0)) both))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- metric-value-text
  [node label]
  (let [row (hiccup/find-first-node
             node
             (fn [candidate]
               (and (some #(and (vector? %)
                                (contains? (hiccup/node-class-set %) "num"))
                          (hiccup/node-children candidate))
                    (some #{label} (hiccup/collect-strings candidate)))))
        value-node (some #(when (and (vector? %)
                                     (contains? (hiccup/node-class-set %) "num"))
                            %)
                         (hiccup/node-children row))]
    (some-> value-node hiccup/node-text)))

(deftest unified-summary-portfolio-value-row-shows-account-value-display-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [display-cents cents-gen
                               portfolio-cents (gen/one-of [(gen/return nil) cents-gen])]
                  (let [display (/ display-cents 100)
                        portfolio-value (when (and portfolio-cents
                                                   (not= portfolio-cents display-cents))
                                          (/ portfolio-cents 100))
                        node (view/account-equity-view
                              {:account {:mode :unified}}
                              {:show-funding-actions? false
                               :metrics {:account-value-display display
                                         :portfolio-value portfolio-value
                                         :pnl-info {:text "--"}}})]
                    (= (format/display-currency display)
                       (metric-value-text node "Portfolio Value")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
