(ns hyperopen.views.account-info.tabs.positions.shared-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.positions-vm :as positions-vm]
            [hyperopen.views.account-info.tabs.positions :as positions-tab]
            [hyperopen.views.account-info.tabs.positions.mobile :as positions-mobile]
            [hyperopen.views.account-info.tabs.positions.shared :as positions-shared]))

(def ^:private finite-double-gen
  (gen/fmap (fn [[mantissa exponent]]
              (* mantissa (js/Math.pow 10 exponent)))
            (gen/tuple (gen/double* {:min -10 :max 10 :NaN? false :infinite? false})
                       (gen/choose -6 12))))

(def ^:private power-of-ten-gen
  (gen/fmap (fn [[exponent negative?]]
              (* (if negative? -1 1) (js/Math.pow 10 exponent)))
            (gen/tuple (gen/choose -3 12) gen/boolean)))

(def ^:private number-gen
  (gen/one-of [finite-double-gen
               power-of-ten-gen
               (gen/fmap #(/ % 1000) gen/large-integer)]))

(defn- integer-digit-count
  [n]
  (let [whole (js/Math.floor (js/Math.abs n))]
    (if (zero? whole)
      1
      (count (.toFixed whole 0)))))

(defn- digit-count
  [text]
  (count (re-seq #"[0-9]" text)))

(defn- fraction-digit-count
  [text]
  (if-let [[_ fraction] (re-find #"\.([0-9]+)" text)]
    (count fraction)
    0))

(defn- parse-output
  [text]
  (let [negative? (str/starts-with? text "-")
        magnitude (js/parseFloat (str/replace text #"[-$,]" ""))]
    (if negative? (- magnitude) magnitude)))

(deftest liquidation-price-stays-within-six-characters-of-precision-property-test
  (let [result (tc/quick-check
                300
                (prop/for-all [n number-gen]
                  (let [text (positions-shared/format-liquidation-price n)
                        integer-digits (integer-digit-count n)
                        allowed-fraction-digits (max 0 (- 5 integer-digits))]
                    (and (or (str/starts-with? text "$") (str/starts-with? text "-$"))
                         (<= (fraction-digit-count text) allowed-fraction-digits)
                         (<= (digit-count text) (max 6 (inc integer-digits)))
                         (or (< integer-digits 6) (not (str/includes? text "."))))))
                )]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest liquidation-price-is-rounded-to-its-displayed-precision-property-test
  (let [result (tc/quick-check
                300
                (prop/for-all [n number-gen]
                  (let [text (positions-shared/format-liquidation-price n)
                        allowed-fraction-digits (max 0 (- 5 (integer-digit-count n)))
                        tolerance (+ (* 0.5000001 (js/Math.pow 10 (- allowed-fraction-digits)))
                                     (* 1e-12 (js/Math.abs n)))]
                    (<= (js/Math.abs (- (parse-output text) n)) tolerance))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest liquidation-price-accepts-numeric-strings-like-numbers-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [raw finite-double-gen]
                  (let [n (+ 0 raw)]
                    (= (positions-shared/format-liquidation-price n)
                       (positions-shared/format-liquidation-price (str n))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest liquidation-price-without-a-number-is-unavailable-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [value (gen/elements [nil "" "abc" "N/A" :kw {} [] true])]
                  (= "N/A" (positions-shared/format-liquidation-price value))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private liquidation-price-text-gen
  (gen/fmap (fn [n] (str (js/Math.abs n)))
            (gen/such-that #(not (zero? %)) finite-double-gen 50)))

(defn- position-with-liquidation-price
  [liquidation-px]
  {:position {:coin "BTC"
              :leverage {:value 10}
              :szi "0.5"
              :positionValue "100.00"
              :entryPx "10.00"
              :unrealizedPnl "1.25"
              :returnOnEquity "0.10"
              :liquidationPx liquidation-px
              :marginUsed "12.00"
              :cumFunding {:allTime "0.5"}}
   :dex nil})

(defn- within-liquidation-precision?
  [text liquidation-px]
  (let [n (js/parseFloat liquidation-px)
        integer-digits (integer-digit-count n)]
    (and (string? text)
         (str/starts-with? text "$")
         (<= (fraction-digit-count text) (max 0 (- 5 integer-digits)))
         (<= (digit-count text) (max 6 (inc integer-digits))))))

(defn- desktop-liquidation-text
  [position-data]
  (let [row-cells (vec (hiccup/node-children (positions-tab/position-row position-data)))]
    (first (remove str/blank? (hiccup/collect-strings (nth row-cells 6))))))

(defn- mobile-liquidation-text
  [position-data]
  (let [row-vm (positions-vm/position-row-vm position-data)
        row-id (some-> (:row-key row-vm) str str/trim)
        card (positions-mobile/mobile-position-card-from-vm row-id row-vm nil nil nil false)
        detail-item (hiccup/find-first-node card
                                            (fn [node]
                                              (let [children (vec (hiccup/node-children node))]
                                                (and (= :div (first node))
                                                     (= 2 (count children))
                                                     (vector? (first children))
                                                     (contains? (hiccup/direct-texts (first children)) "Liq. Price")))))]
    (some->> detail-item
             hiccup/node-children
             second
             hiccup/collect-strings
             (remove str/blank?)
             first)))

(deftest desktop-position-row-liquidation-cell-stays-within-six-characters-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [liquidation-px liquidation-price-text-gen]
                  (let [text (desktop-liquidation-text (position-with-liquidation-price liquidation-px))]
                    (and (= (positions-shared/format-liquidation-price liquidation-px) text)
                         (within-liquidation-precision? text liquidation-px)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest mobile-position-card-liquidation-detail-stays-within-six-characters-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [liquidation-px liquidation-price-text-gen]
                  (let [text (mobile-liquidation-text (position-with-liquidation-price liquidation-px))]
                    (and (= (positions-shared/format-liquidation-price liquidation-px) text)
                         (within-liquidation-precision? text liquidation-px)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
