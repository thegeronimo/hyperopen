(ns hyperopen.active-asset.funding-policy-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.active-asset.funding-policy :as funding-policy]
            [hyperopen.asset-selector.markets :as markets]
            [hyperopen.domain.trading.position-lookup :as position-lookup]))

(def ^:private coin-gen
  (gen/elements ["BTC" "ETH" "xyz:GOLD" "hyna:SOL"]))

(def ^:private signed-size-gen
  (gen/let [n (gen/choose 1 1000000)
            negative? gen/boolean]
    {:text (str (when negative? "-") (/ n 1000))
     :sign (if negative? -1 1)}))

(def ^:private position-value-gen
  (gen/fmap #(/ % 100) (gen/choose 100 100000000)))

(def ^:private mark-gen
  (gen/fmap #(/ % 100) (gen/choose 1 100000000)))

(def ^:private edit-input-gen
  (gen/one-of
   [(gen/return {})
    (gen/fmap (fn [n] {:size-input (str n)}) (gen/choose 1 500))
    (gen/fmap (fn [n] {:value-input (str n)}) (gen/choose 1 5000))
    (gen/fmap (fn [n] {:size-input (str "-" n)}) (gen/choose 1 500))
    (gen/fmap (fn [n] {:size-input (str n) :value-input (str (* n 3))})
              (gen/choose 1 500))]))

(def ^:private maybe-edit-gen
  (gen/one-of [(gen/return nil) edit-input-gen]))

(def ^:private live-position-gen
  (gen/let [size signed-size-gen
            value position-value-gen]
    {:size size
     :position {:szi (:text size) :positionValue (str value)}
     :value value}))

(def ^:private flat-position-gen
  (gen/elements [nil
                 {}
                 {:szi "0" :positionValue "0"}
                 {:szi 0 :positionValue "250"}]))

(defn- tooltip-model
  [position coin mark hypothetical-input]
  (funding-policy/funding-tooltip-model position nil coin mark 0.0001 nil hypothetical-input nil))

(defn- approx=
  [a b]
  (< (js/Math.abs (- a b)) 0.0051))

(deftest live-position-without-edit-is-live-mode-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [live live-position-gen
                               coin coin-gen
                               mark mark-gen]
                  (let [model (tooltip-model (:position live) coin mark nil)]
                    (and (= :live (:position-mode model))
                         (= "Edit estimate" (:position-action-label model))
                         (approx= (:value live) (:position-value model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest hypothetical-edit-overrides-live-position-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [live live-position-gen
                               coin coin-gen
                               mark mark-gen
                               edit edit-input-gen]
                  (let [model (tooltip-model (:position live) coin mark edit)]
                    (and (= :hypothetical (:position-mode model))
                         (= "Use live" (:position-action-label model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest hypothetical-mode-reports-edited-inputs-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [live live-position-gen
                               coin coin-gen
                               mark mark-gen
                               size (gen/choose 1 500)]
                  (let [model (tooltip-model (:position live) coin mark {:size-input (str size) :value-input ""})]
                    (and (= :hypothetical (:position-mode model))
                         (= (str size) (:hypothetical-size-input model))
                         (= :long (:hypothetical-side model))
                         (approx= (* size mark) (:position-value model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest live-seed-entry-carries-signed-live-values-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [live live-position-gen
                               coin coin-gen
                               mark mark-gen
                               edit maybe-edit-gen]
                  (let [entry (:position-action-entry (tooltip-model (:position live) coin mark edit))
                        seeded-value (funding-policy/parse-optional-number (:value-input entry))]
                    (and (map? entry)
                         (number? seeded-value)
                         (= (:sign (:size live)) (if (neg? seeded-value) -1 1))
                         (approx= (:value live) (js/Math.abs seeded-value))
                         (= (:text (:size live)) (:size-input entry))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private any-position-gen
  (gen/one-of [(gen/fmap (fn [live] {:live? true :position (:position live)})
                         live-position-gen)
               (gen/fmap (fn [position] {:live? false :position position})
                         flat-position-gen)]))

(defn- expected-position-chrome
  [live? edit]
  (let [editing? (or (not live?) (map? edit))]
    {:position-mode (if editing? :hypothetical :live)
     :position-title (if editing? "If you hold" "Your position")
     :position-action-label (cond
                              (and live? editing?) "Use live"
                              live? "Edit estimate"
                              :else nil)
     :hypothetical-helper-text (if live?
                                 "Edit size or value to estimate payments. Use negative size or value for short."
                                 "Enter size or value to estimate payments. Use negative size or value for short.")}))

(deftest position-chrome-and-action-targets-follow-live-and-edit-state-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [live? position]} any-position-gen
                               coin coin-gen
                               mark mark-gen
                               other-mark mark-gen
                               edit maybe-edit-gen]
                  (let [model (tooltip-model position coin mark edit)
                        remarked (tooltip-model position coin other-mark edit)
                        chrome-keys (keys (expected-position-chrome live? edit))]
                    (and (= (expected-position-chrome live? edit)
                            (select-keys model chrome-keys))
                         (= (select-keys model chrome-keys)
                            (select-keys remarked chrome-keys))
                         (= coin (:position-action-coin model))
                         (= mark (:position-action-mark model))
                         (= (funding-policy/funding-tooltip-pin-id coin) (:position-pin-id model))
                         (= live? (map? (:position-action-entry model)))
                         (if live?
                           (str/starts-with? (:position-size-label model) (if (str/starts-with? (str (:szi position)) "-") "Short " "Long "))
                           (= "No open position" (:position-size-label model)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private base-gen
  (gen/elements ["GOLD" "SOL" "BTC" "ETH"]))

(def ^:private dex-gen
  (gen/elements ["xyz" "hyna" "flx"]))

(defn- clearinghouse-with
  [position-coin wrapped?]
  (let [payload {:assetPositions [{:position {:coin position-coin :szi "1.5" :positionValue "100"}}]}]
    (if wrapped? {:clearinghouseState payload} payload)))

(deftest position-lookup-matches-prefixed-and-bare-coin-aliases-only-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [dex dex-gen
                               base base-gen
                               active-prefixed? gen/boolean
                               position-prefixed? gen/boolean
                               lower? gen/boolean
                               wrapped? gen/boolean
                               other (gen/elements ["DOGE" "AVAX" "LINK"])]
                  (let [prefixed (str dex ":" base)
                        active (if active-prefixed? prefixed base)
                        raw-coin (if position-prefixed? prefixed base)
                        position-coin (if lower? (str/lower-case raw-coin) raw-coin)
                        market {:coin prefixed :symbol (str base "-USDC") :base base}
                        lookup (fn [coin]
                                 (position-lookup/position-for-market
                                  {:active-asset active
                                   :market market
                                   :clearinghouse (clearinghouse-with coin wrapped?)}))]
                    (and (= position-coin (:coin (lookup position-coin)))
                         (nil? (lookup other))
                         (nil? (lookup (str dex ":" other)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- coin-case-variant
  [text style]
  (case style
    :upper (str/upper-case text)
    :lower (str/lower-case text)
    text))

(deftest market-matches-coin-across-namespace-and-base-forms-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [dex dex-gen
                               other-dex dex-gen
                               base base-gen
                               other-base (gen/elements ["DOGE" "AVAX" "LINK"])
                               with-base? gen/boolean
                               with-symbol? gen/boolean
                               style (gen/elements [:as-is :upper :lower])]
                  (let [prefixed (str dex ":" base)
                        market (cond-> {:coin prefixed :dex dex :market-type :perp}
                                 with-base? (assoc :base base)
                                 with-symbol? (assoc :symbol (str base "-USDC")))]
                    (and (markets/market-matches-coin? market (coin-case-variant base style))
                         (markets/market-matches-coin? market (coin-case-variant prefixed style))
                         (= (= dex other-dex)
                            (markets/market-matches-coin? market (str other-dex ":" base)))
                         (not (markets/market-matches-coin? market other-base))
                         (not (markets/market-matches-coin? market (str dex ":" other-base)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private optional-source-gen
  (gen/one-of [(gen/return nil) base-gen]))

(deftest coin-aliases-include-every-source-and-its-base-symbol-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [dex dex-gen
                               active-base optional-source-gen
                               active-prefixed? gen/boolean
                               coin-base optional-source-gen
                               base-base optional-source-gen
                               symbol-base optional-source-gen]
                  (let [active (when active-base
                                 (if active-prefixed? (str dex ":" active-base) active-base))
                        market (cond-> {}
                                 coin-base (assoc :coin (str dex ":" coin-base))
                                 base-base (assoc :base base-base)
                                 symbol-base (assoc :symbol (str symbol-base "-USDC")))
                        expected (cond-> #{}
                                   active (conj active active-base)
                                   coin-base (conj (str dex ":" coin-base) coin-base)
                                   base-base (conj base-base)
                                   symbol-base (conj symbol-base))
                        aliases (markets/coin-aliases active market)]
                    (and (set/subset? expected (set aliases))
                         (= (count aliases) (count (distinct aliases)))
                         (every? #(and (string? %) (seq (str/trim %))) aliases)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest namespaced-coin-infers-a-market-every-alias-matches-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [dex dex-gen
                               base base-gen]
                  (let [coin (str dex ":" base)
                        market (markets/resolve-or-infer-market-by-coin {} coin)
                        aliases (markets/coin-aliases base market)]
                    (and (= coin (:coin market))
                         (= dex (:dex market))
                         (= base (:base market))
                         (= (str base "-USDC") (:symbol market))
                         (contains? (set aliases) coin)
                         (every? #(markets/market-matches-coin? market %) aliases)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
