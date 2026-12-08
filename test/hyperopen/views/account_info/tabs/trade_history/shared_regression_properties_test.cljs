(ns hyperopen.views.account-info.tabs.trade-history.shared-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.account-info.tabs.trade-history.shared :as trade-shared]))

(def ^:private label->side
  {"Open Long" :buy
   "Close Short" :buy
   "Buy" :buy
   "Open Short" :sell
   "Close Long" :sell
   "Sell" :sell})

(def ^:private side->class
  {:buy "text-success"
   :sell "text-error"})

(def ^:private canonical-label-gen
  (gen/elements (keys label->side)))

(defn- vary-label
  [label case-mode pad-left pad-right suffix]
  (str pad-left
       (case case-mode
         :upper (str/upper-case label)
         :lower (str/lower-case label)
         label)
       suffix
       pad-right))

(def ^:private label-variant-gen
  (gen/fmap (fn [[label case-mode pad-left pad-right suffix]]
              {:label label
               :text (vary-label label case-mode pad-left pad-right suffix)})
            (gen/tuple canonical-label-gen
                       (gen/elements [:upper :lower :original])
                       (gen/elements ["" " " "  "])
                       (gen/elements ["" " " "  "])
                       (gen/elements ["" " (Price Improved)"]))))

(def ^:private row-side-gen
  (gen/elements ["B" "A" "S" nil]))

(def ^:private unknown-label-gen
  (gen/elements [nil "" "   " "-" "Long" "Short" "Net Long" "Net Short" "Liquidated"
                 "Spot Dust Conversion" "Auto-Deleveraging"]))

(defn- row-with
  [dir side]
  (cond-> {:coin "BTC"}
    (some? dir) (assoc :dir dir)
    (some? side) (assoc :side side)))

(deftest action-side-from-label-follows-the-intent-table-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [label text]} label-variant-gen]
                  (= (label->side label)
                     (trade-shared/trade-history-action-side-from-label text))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest action-class-follows-recognised-label-over-row-side-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [label text]} label-variant-gen
                               side row-side-gen]
                  (let [expected (side->class (label->side label))
                        row (row-with text side)]
                    (= expected (trade-shared/trade-history-action-class row text)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest action-class-is-never-success-for-a-sell-direction-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [label text]} label-variant-gen
                               side row-side-gen]
                  (let [css (trade-shared/trade-history-action-class (row-with text side) text)]
                    (if (= :sell (label->side label))
                      (and (not= "text-success" css) (= "text-error" css))
                      (and (not= "text-error" css) (= "text-success" css))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest action-class-falls-back-to-row-side-for-unrecognised-labels-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [label unknown-label-gen
                               side row-side-gen]
                  (let [expected (case side
                                   "B" "text-success"
                                   "A" "text-error"
                                   "S" "text-error"
                                   "text-trading-text")]
                    (= expected (trade-shared/trade-history-action-class (row-with label side) label)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private account-address
  "0xAbCdEf0123456789aBcDeF0123456789AbCdEf01")

(def ^:private other-address
  "0x9999999999999999999999999999999999999999")

(def ^:private close-direction-gen
  (gen/fmap (fn [[side-word gap case-mode pad]]
              (let [text (str "Close" gap side-word)
                    cased (case case-mode
                            :upper (str/upper-case text)
                            :lower (str/lower-case text)
                            text)]
                {:text (str pad cased pad)
                 :trimmed cased}))
            (gen/tuple (gen/elements ["Long" "Short"])
                       (gen/elements [" " "  "])
                       (gen/elements [:upper :lower :original])
                       (gen/elements ["" " "]))))

(def ^:private liquidation-prefix
  "Market Order Liquidation: ")

(defn- own-liquidation-row
  [direction user]
  {:coin "BTC"
   :dir direction
   :side "A"
   :liquidation {:markPx "100.0" :method "market" :liquidatedUser user}})

(deftest own-liquidation-close-fills-get-the-market-order-liquidation-label-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [text trimmed]} close-direction-gen
                               user-case (gen/elements [str/lower-case str/upper-case identity])]
                  (let [row (own-liquidation-row text (user-case account-address))
                        expected (str liquidation-prefix trimmed)
                        direction-label (trade-shared/trade-history-direction-label row account-address)]
                    (and (= expected (trade-shared/trade-history-liquidation-close-label row text account-address))
                         (= expected direction-label)
                         (not (trade-shared/trade-history-price-improved? row direction-label))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest counterparty-and-ordinary-fills-never-get-the-liquidation-label-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [text]} close-direction-gen
                               {open-text :text} label-variant-gen]
                  (let [counterparty-row (own-liquidation-row text other-address)
                        ordinary-row {:coin "BTC" :dir text :side "A"}
                        own-row (own-liquidation-row open-text account-address)]
                    (and (nil? (trade-shared/trade-history-liquidation-close-label counterparty-row text account-address))
                         (nil? (trade-shared/trade-history-liquidation-close-label ordinary-row text account-address))
                         (or (re-matches #"close\s+(long|short)" (str/lower-case (str/trim open-text)))
                              (nil? (trade-shared/trade-history-liquidation-close-label own-row open-text account-address)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
