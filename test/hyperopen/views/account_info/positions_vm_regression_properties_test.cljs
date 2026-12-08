(ns hyperopen.views.account-info.positions-vm-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.account-info.positions-vm :as positions-vm]
            [hyperopen.views.account-info.shared :as shared]
            [hyperopen.views.account-info.tabs.positions.desktop :as positions-desktop]
            [hyperopen.views.account-info.tabs.positions.mobile :as positions-mobile]
            [hyperopen.views.account-info.test-support.hiccup :as hiccup]))

(def ^:private finite-double-gen
  (gen/one-of
   [(gen/double* {:infinite? false :NaN? false :min -1e6 :max 1e6})
    (gen/fmap #(/ % 100) (gen/choose -100000 100000))
    (gen/elements [0 0.0 -0.0 62.26 -12.5 1 -1])]))

(def ^:private cents-gen
  (gen/fmap #(/ % 100) (gen/choose -100000 100000)))

(def ^:private cents-text-gen
  (gen/one-of [(gen/fmap str cents-gen)
               (gen/return "0")
               (gen/return "0.0")]))

(defn- negative-zero?
  [x]
  (and (zero? x) (neg? (/ 1 x))))

(defn- position-with-funding
  [cum-funding]
  {:position {:coin "BTC"
              :szi "1"
              :entryPx "100"
              :positionValue "100"
              :unrealizedPnl "0"
              :returnOnEquity "0"
              :liquidationPx "50"
              :marginUsed "10"
              :leverage {:value 10}
              :cumFunding cum-funding}
   :dex nil})

(deftest funding-display-value-negates-every-finite-number-without-negative-zero-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [x finite-double-gen]
                  (let [display (positions-vm/funding-display-value x)]
                    (and (== display (- x))
                         (not (negative-zero? display))
                         (== x (positions-vm/funding-display-value display))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest funding-display-value-ignores-non-numbers-property-test
  (let [result (tc/quick-check
                50
                (prop/for-all [x (gen/elements [nil "1.5" :x [] {}])]
                  (nil? (positions-vm/funding-display-value x))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest format-funding-currency-puts-minus-sign-before-dollar-sign-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [v finite-double-gen]
                  (let [text (positions-vm/format-funding-currency v)]
                    (and (not (str/includes? text "$-"))
                         (if (>= (js/Math.abs v) 0.005)
                           (= (neg? v) (str/starts-with? text "-$"))
                           (str/includes? text "$0.00"))
                         (or (not (zero? v)) (= "$0.00" text))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest funding-row-display-text-and-tone-follow-the-cost-sign-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [raw cents-gen]
                  (let [row (positions-vm/position-row-vm
                             (position-with-funding {:allTime (str raw)}))
                        display (:funding-display row)
                        text (:funding-display-text row)]
                    (and (== display (- raw))
                         (= (cond (pos? raw) "text-error"
                                  (neg? raw) "text-success"
                                  :else "text-trading-text")
                            (:funding-tone-class row))
                         (if (>= (js/Math.abs raw) 0.005)
                           (= (pos? raw) (str/starts-with? text "-$"))
                           true)
                         (not (str/includes? text "$-"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest funding-tooltip-signs-all-time-and-since-change-values-as-costs-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [all-time cents-gen
                               since-change cents-gen]
                  (let [row (positions-vm/position-row-vm
                             (position-with-funding {:allTime (str all-time)
                                                     :sinceChange (str since-change)}))
                        tooltip (:funding-tooltip row)
                        [_ all-time-part since-change-part]
                        (re-matches #"All-time: (.*) Since change: (.*)" tooltip)]
                    (and (some? all-time-part)
                         (or (< (js/Math.abs all-time) 0.005)
                             (= (pos? all-time) (str/starts-with? all-time-part "-$")))
                         (or (< (js/Math.abs since-change) 0.005)
                             (= (pos? since-change) (str/starts-with? since-change-part "-$")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private funding-positions-gen
  (gen/vector (gen/one-of [(gen/fmap (fn [raw] (position-with-funding {:allTime raw}))
                                     cents-text-gen)
                           (gen/return (position-with-funding nil))])
              2 8))

(defn- raw-funding
  [position-row]
  (or (some-> (get-in position-row [:position :cumFunding :allTime]) js/parseFloat)
      0))

(deftest funding-sort-orders-rows-by-displayed-funding-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [positions funding-positions-gen
                               direction (gen/elements [:asc :desc])]
                  (let [sorted (positions-vm/sort-position-rows-by-column positions "Funding" direction)
                        raws (mapv raw-funding sorted)
                        displayed (mapv #(- %) raws)
                        ordered? (if (= direction :asc)
                                   (apply <= displayed)
                                   (apply >= displayed))]
                    (and ordered?
                         (= (frequencies (map raw-funding positions))
                            (frequencies raws))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private funding-value-text-gen
  (gen/one-of [cents-text-gen (gen/return "oops")]))

(defn- funding-key-pair-gen
  [camel-key kebab-key]
  (gen/one-of [(gen/return {})
               (gen/fmap (fn [v] {camel-key v}) funding-value-text-gen)
               (gen/fmap (fn [v] {kebab-key v}) funding-value-text-gen)
               (gen/fmap (fn [[a b]] {camel-key a kebab-key b})
                         (gen/tuple funding-value-text-gen funding-value-text-gen))]))

(def ^:private cum-funding-gen
  (gen/fmap (fn [parts] (apply merge parts))
            (gen/tuple (funding-key-pair-gen :allTime :all-time)
                       (funding-key-pair-gen :sinceOpen :since-open)
                       (funding-key-pair-gen :sinceChange :since-change))))

(defn- first-funding-num
  [cum-funding camel-key kebab-key]
  (or (shared/parse-optional-num (get cum-funding camel-key))
      (shared/parse-optional-num (get cum-funding kebab-key))))

(defn- expected-display
  [raw]
  (when (number? raw)
    (let [display (- raw)]
      (if (zero? display) 0 display))))

(defn- expected-funding-text
  [display]
  (str (when (neg? display) "-") "$" (shared/format-currency (js/Math.abs display))))

(defn- expected-tooltip
  [all-time since-change]
  (when (or (number? all-time) (number? since-change))
    (str "All-time: " (if (number? all-time) (expected-funding-text (expected-display all-time)) "--")
         " Since change: " (if (number? since-change) (expected-funding-text (expected-display since-change)) "--"))))

(deftest funding-display-prefers-since-open-and-tooltip-reads-all-time-and-since-change-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [cum-funding cum-funding-gen]
                  (let [row (positions-vm/position-row-vm (position-with-funding cum-funding))
                        all-time (first-funding-num cum-funding :allTime :all-time)
                        since-open (first-funding-num cum-funding :sinceOpen :since-open)
                        since-change (or (first-funding-num cum-funding :sinceChange :since-change)
                                         since-open)
                        display (expected-display (or since-open all-time))]
                    (and (= display (:funding-display row))
                         (= (some-> display expected-funding-text) (:funding-display-text row))
                         (= (expected-tooltip all-time since-change) (:funding-tooltip row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- funding-value-span?
  [expected-text tone-class node]
  (and (= :span (first node))
       (contains? (hiccup/node-class-set node) tone-class)
       (contains? (hiccup/direct-texts node) expected-text)))

(defn- rendered-funding-ok?
  [view row-vm expected-text]
  (and (some? (hiccup/find-first-node view #(funding-value-span? expected-text (:funding-tone-class row-vm) %)))
       (not-any? #(str/includes? % "$-") (hiccup/collect-strings view))))

(def ^:private rendered-cum-funding-gen
  (gen/one-of [(gen/fmap (fn [v] {:allTime (str v)}) cents-gen)
               (gen/fmap (fn [[a o]] {:allTime (str a) :sinceOpen (str o)})
                         (gen/tuple cents-gen cents-gen))]))

(deftest desktop-and-mobile-rows-render-funding-with-sign-before-dollar-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [cum-funding rendered-cum-funding-gen]
                  (let [row-vm (positions-vm/position-row-vm (position-with-funding cum-funding))
                        raw (shared/parse-optional-num (or (:sinceOpen cum-funding) (:allTime cum-funding)))
                        expected-text (expected-funding-text (expected-display raw))
                        row-id (str/trim (str (:row-key row-vm)))
                        desktop-view (positions-desktop/position-row-from-vm row-vm nil nil nil false {})
                        mobile-view (positions-mobile/mobile-position-card-from-vm row-id row-vm nil nil nil false)]
                    (and (rendered-funding-ok? desktop-view row-vm expected-text)
                         (rendered-funding-ok? mobile-view row-vm expected-text)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
