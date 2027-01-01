(ns hyperopen.views.active-asset.row-regression-properties-test
  (:require [clojure.string :as str]
            [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.active-asset.funding-policy :as funding-policy]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.active-asset-view :as active-asset-view]
            [hyperopen.views.active-asset.funding-tooltip :as funding-tooltip]
            [hyperopen.views.active-asset.row :as row]))

(def ^:private finite-double-gen
  (gen/double* {:infinite? false :NaN? false :min -1e9 :max 1e9}))

(def ^:private non-negative-double-gen
  (gen/double* {:infinite? false :NaN? false :min 0 :max 1e9}))

(def ^:private change-value-gen
  (gen/one-of [finite-double-gen
               (gen/elements [0 0.0 -0.0 1e-9 -1e-9 -0.004 0.004 12.5 -12.5])
               (gen/fmap #(* % 1e-7) (gen/choose -1000 1000))]))

(def ^:private optional-pct-gen
  (gen/one-of [(gen/return nil) finite-double-gen]))

(def ^:private nilable-non-negative-gen
  (gen/one-of [(gen/return nil) non-negative-double-gen]))

(def ^:private nilable-change-gen
  (gen/one-of [(gen/return nil) change-value-gen]))

(def ^:private coin-gen
  (gen/fmap #(apply str "COIN" %)
            (gen/vector (gen/elements (seq "ABCDEFGHIJKLMNOPQRSTUVWXYZ")) 1 4)))

(defn- class-attrs
  [node]
  (keep #(:class (hiccup/node-attrs %))
        (hiccup/find-all-nodes node (constantly true))))

(defn- class-attr-well-formed?
  [class-attr]
  (cond
    (string? class-attr) (not (re-find #"\s" class-attr))
    (sequential? class-attr) (every? #(or (nil? %)
                                          (and (string? %) (not (re-find #"\s" %))))
                                     class-attr)
    :else false))

(defn- change-class-set
  [change-value change-pct]
  (hiccup/node-class-set (#'row/change-indicator change-value change-pct)))

(deftest change-indicator-colour-follows-numeric-sign-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [change-value nilable-change-gen
                               change-pct optional-pct-gen]
                  (let [classes (change-class-set change-value change-pct)
                        positive? (and (some? change-value) (>= change-value 0))]
                    (and (= positive? (contains? classes "text-success"))
                         (= (not positive?) (contains? classes "text-error"))
                         (not (and (contains? classes "text-success")
                                   (contains? classes "text-error")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest change-indicator-without-value-renders-placeholder-in-error-colour-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [change-pct optional-pct-gen]
                  (let [node (#'row/change-indicator nil change-pct)]
                    (and (contains? (hiccup/node-class-set node) "text-error")
                         (str/starts-with? (apply str (hiccup/collect-strings node)) "--")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private data-column-options-gen
  (gen/let [title (gen/elements [nil "Oracle $86.90"])
            numeric? gen/boolean
            change? gen/boolean
            change-value nilable-change-gen
            change-pct optional-pct-gen]
    {:title title
     :numeric? numeric?
     :change? change?
     :change-value change-value
     :change-pct change-pct}))

(deftest data-column-class-values-are-token-collections-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [label gen/string-alphanumeric
                               value gen/string-alphanumeric
                               options data-column-options-gen]
                  (every? class-attr-well-formed?
                          (class-attrs (#'row/data-column label value options)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest change-indicator-class-values-are-token-collections-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [change-value nilable-change-gen
                               change-pct optional-pct-gen]
                  (every? class-attr-well-formed?
                          (class-attrs (#'row/change-indicator change-value change-pct)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private metrics-gen
  (gen/let [mark nilable-non-negative-gen
            oracle nilable-non-negative-gen
            change nilable-change-gen
            volume nilable-non-negative-gen
            open-interest nilable-non-negative-gen
            funding (gen/one-of [(gen/return nil) (gen/double* {:infinite? false :NaN? false :min -0.01 :max 0.01})])
            coin coin-gen
            spot? gen/boolean]
    {:coin coin
     :spot? spot?
     :ctx (cond-> {:coin coin}
            (some? mark) (assoc :mark mark)
            (some? oracle) (assoc :oracle oracle)
            (some? change) (assoc :change24h change :change24hPct 1.5)
            (some? volume) (assoc :volume24h volume)
            (some? open-interest) (assoc :openInterest open-interest)
            (some? funding) (assoc :fundingRate funding))
     :nil-flags {:mark (nil? mark)
                 :oracle (nil? oracle)
                 :change (nil? change)
                 :volume (nil? volume)
                 :open-interest (or (nil? open-interest) (nil? mark))
                 :funding (nil? funding)}}))

(defn- render-row
  [{:keys [ctx spot?]} width details-open?]
  (hiccup/with-viewport-width
    width
    (fn []
      (row/active-asset-row ctx
                            {:market-type (if spot? :spot :perp)}
                            {:visible-dropdown nil}
                            {:asset-selector {:missing-icons #{} :loaded-icons #{}}
                             :trade-ui {:mobile-asset-details-open? details-open?}}))))

(defn- loading-count
  [node]
  (count (filter #(= "Loading..." %) (hiccup/collect-strings node))))

(defn- expected-desktop-loading
  [{:keys [spot? nil-flags]}]
  (let [nil-count #(if (get nil-flags %) 1 0)]
    (if spot?
      (+ (nil-count :mark) (nil-count :change) (nil-count :volume))
      (reduce + (map nil-count [:mark :oracle :change :volume :open-interest :funding])))))

(defn- expected-mobile-loading
  [{:keys [spot? nil-flags]}]
  (let [nil-count #(if (get nil-flags %) 1 0)]
    (if spot?
      (+ (nil-count :mark) (nil-count :volume))
      (+ (* 2 (nil-count :mark)) (nil-count :oracle) (nil-count :volume)
         (nil-count :open-interest) (nil-count :funding)))))

(defn- clean-text?
  [node]
  (let [text (str/join " " (hiccup/collect-strings node))]
    (not (or (str/includes? text "NaN")
             (str/includes? text "undefined")
             (str/includes? text "Infinity")))))

(deftest desktop-row-shows-loading-placeholder-per-missing-metric-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario metrics-gen]
                  (let [node (render-row scenario 1280 false)
                        strings (set (hiccup/collect-strings node))]
                    (and (contains? strings (:coin scenario))
                         (clean-text? node)
                         (= (expected-desktop-loading scenario) (loading-count node))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest mobile-row-shows-loading-placeholder-per-missing-metric-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario metrics-gen]
                  (let [node (render-row scenario 800 true)
                        strings (set (hiccup/collect-strings node))]
                    (and (contains? strings (:coin scenario))
                         (clean-text? node)
                         (or (not (:spot? scenario))
                             (not-any? strings ["Mark / Oracle" "Open Interest" "Funding / Countdown"]))
                         (= (expected-mobile-loading scenario) (loading-count node))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest rendered-row-class-values-are-token-collections-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [scenario metrics-gen
                               desktop? gen/boolean]
                  (every? class-attr-well-formed?
                          (class-attrs (if desktop?
                                         (render-row scenario 1280 false)
                                         (render-row scenario 800 true))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private misleading-value-gen
  (gen/one-of [(gen/return nil)
               (gen/elements ["-- / --" "-1.00" "+1.00" "0" "-" "Loading..."])
               gen/string-alphanumeric]))

(defn- change-span
  [node]
  (hiccup/find-first-node node #(let [classes (hiccup/node-class-set %)]
                                  (or (contains? classes "text-success")
                                      (contains? classes "text-error")))))

(deftest data-column-change-colour-follows-change-value-not-display-value-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [change-value change-value-gen
                               change-pct optional-pct-gen
                               value misleading-value-gen]
                  (let [node (#'row/data-column "24h Change" value {:change? true
                                                                     :change-value change-value
                                                                     :change-pct change-pct
                                                                     :numeric? true})
                        classes (hiccup/node-class-set (change-span node))
                        text (apply str (hiccup/collect-strings (change-span node)))]
                    (and (= (>= change-value 0) (contains? classes "text-success"))
                         (= (< change-value 0) (contains? classes "text-error"))
                         (not (str/starts-with? text "--"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- stat-column
  [node label]
  (hiccup/find-first-node node #(and (contains? (hiccup/node-class-set %) "text-center")
                                     (= label (first (hiccup/collect-strings %))))))

(deftest desktop-change-cell-colour-follows-24h-change-sign-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [change change-value-gen
                               coin coin-gen
                               spot? gen/boolean]
                  (let [scenario {:coin coin
                                  :spot? spot?
                                  :ctx {:coin coin :mark 10.0 :oracle 10.0 :change24h change :change24hPct 1.5
                                        :volume24h 100.0 :openInterest 5.0 :fundingRate 0.0001}}
                        column (stat-column (render-row scenario 1280 false) "24h Change")
                        span (change-span column)
                        classes (hiccup/node-class-set span)
                        text (apply str (hiccup/collect-strings span))]
                    (and (some? span)
                         (= (>= change 0) (contains? classes "text-success"))
                         (= (< change 0) (contains? classes "text-error"))
                         (not (str/starts-with? text "--"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private open-funding-tooltip-gen
  (gen/let [coin coin-gen
            funding (gen/double* {:infinite? false :NaN? false :min -0.01 :max 0.01})
            field (gen/elements [:visible-id :pinned-id :both])
            details-open? gen/boolean]
    (let [pin (funding-policy/funding-tooltip-pin-id coin)]
      {:coin coin
       :ctx {:coin coin :mark 10.0 :oracle 10.0 :change24h 1.0 :change24hPct 1.5
             :volume24h 100.0 :openInterest 5.0 :fundingRate funding}
       :tooltip (case field
                  :visible-id {:visible-id pin}
                  :pinned-id {:pinned-id pin}
                  :both {:visible-id pin :pinned-id pin})
       :details-open? details-open?})))

(defn- render-row-with-open-funding-tooltip
  [{:keys [coin ctx tooltip details-open?]} width]
  (hiccup/with-viewport-width
    width
    (fn []
      (row/active-asset-row ctx
                            {:coin coin :market-type :perp}
                            {:visible-dropdown nil}
                            {:asset-selector {:missing-icons #{} :loaded-icons #{}}
                             :funding-ui {:tooltip tooltip}
                             :trade-ui {:mobile-asset-details-open? details-open?}}))))

(deftest open-funding-tooltip-class-values-are-token-collections-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [scenario open-funding-tooltip-gen]
                  (let [desktop (render-row-with-open-funding-tooltip scenario 1280)
                        mobile (render-row-with-open-funding-tooltip scenario 800)]
                    (and (some? (hiccup/find-by-data-role desktop "active-asset-funding-tooltip"))
                         (every? class-attr-well-formed? (class-attrs desktop))
                         (every? class-attr-well-formed? (class-attrs mobile))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest open-funding-popover-class-values-are-token-collections-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [position (gen/elements [nil "top" "bottom" "left" "right"])
                               pinned? gen/boolean
                               viewport-layer? gen/boolean
                               anchor (gen/elements [nil {:left 10 :right 40 :top 20 :bottom 30 :width 30 :height 10
                                                          :viewport-width 1280 :viewport-height 800}])]
                  (let [node (funding-tooltip/funding-tooltip-popover
                              {:trigger [:span "t"]
                               :body [:div "b"]
                               :position position
                               :open? true
                               :pin-id "funding-rate-tooltip-pin-x"
                               :pinned? pinned?
                               :anchor anchor
                               :viewport-layer? viewport-layer?})]
                    (and (some? (hiccup/find-by-data-role node "active-asset-funding-tooltip"))
                         (every? class-attr-well-formed? (class-attrs node))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private no-context-panel-gen
  (gen/let [coin coin-gen
            other coin-gen
            contexts-mode (gen/elements [:empty :other-coin :missing])
            market-mode (gen/elements [:none :bare-perp])
            width (gen/elements [800 1280])]
    {:coin coin
     :width width
     :state (cond-> {:active-asset coin
                     :asset-selector {:visible-dropdown nil
                                      :missing-icons #{}
                                      :loaded-icons #{}
                                      :market-by-key {}}
                     :funding-ui {:tooltip {}}
                     :trade-ui {:mobile-asset-details-open? true}}
              (= :empty contexts-mode) (assoc :active-assets {:contexts {}})
              (and (= :other-coin contexts-mode) (not= other coin))
              (assoc :active-assets {:contexts {other {:coin other :mark 3.0 :oracle 3.0 :volume24h 1.0
                                                       :openInterest 1.0 :fundingRate 0.0001
                                                       :change24h 0.1 :change24hPct 1.0}}})
              (= :bare-perp market-mode) (assoc :active-market {:key (str "perp:" coin) :coin coin
                                                                :symbol coin :base coin
                                                                :market-type :perp}))}))

(deftest active-asset-without-context-still-renders-row-with-loading-placeholders-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [coin width state]} no-context-panel-gen]
                  (let [node (hiccup/with-viewport-width width #(active-asset-view/active-asset-panel state))
                        strings (hiccup/collect-strings node)]
                    (and (some #(= coin %) strings)
                         (not-any? #(= "Select Asset" %) strings)
                         (clean-text? node)
                         (= 6 (loading-count node))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
