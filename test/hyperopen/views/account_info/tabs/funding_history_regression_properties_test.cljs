(ns hyperopen.views.account-info.tabs.funding-history-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.account-info.tabs.funding-history :as funding-history]))

(defn- visible-strings
  [tree]
  (->> (tree-seq #(or (vector? %) (seq? %)) seq tree)
       (filter string?)))

(def ^:private dex-gen
  (gen/elements ["xyz" "flx" "vntl" "km"]))

(def ^:private token-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (seq "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")) 1 8)))

(def ^:private coin-parts-gen
  (gen/let [dex (gen/one-of [(gen/return nil) dex-gen])
            token token-gen]
    {:dex dex
     :token token
     :coin (if dex (str dex ":" token) token)}))

(def ^:private size-gen
  (gen/one-of [(gen/double* {:min -1000000000 :max 1000000000 :NaN? false :infinite? false})
               (gen/fmap #(* % 1000) gen/small-integer)]))

(defn- expected-size-number-text
  [size]
  (.toLocaleString (js/Number. (js/Math.abs size))
                   "en-US"
                   #js {:minimumFractionDigits 3
                        :maximumFractionDigits 6}))

(defn- funding-size-text
  [row]
  (@#'funding-history/funding-size-text row))

(deftest funding-size-text-shows-base-symbol-without-dex-prefix-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [dex token coin]} coin-parts-gen
                               size size-gen]
                  (let [text (funding-size-text {:coin coin :position-size-raw size})]
                    (and (str/ends-with? text (str " " token))
                         (not (str/includes? text ":"))
                         (or (nil? dex) (not (str/includes? text dex)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest funding-size-text-number-is-absolute-size-with-three-to-six-fraction-digits-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [token coin]} coin-parts-gen
                               size size-gen]
                  (let [text (funding-size-text {:coin coin :position-size-raw size})]
                    (= (str (expected-size-number-text size) " " token) text))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest funding-history-table-coin-cell-splits-dex-prefix-into-chip-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [dex token coin]} coin-parts-gen
                               size size-gen]
                  (let [row {:coin coin
                             :time-ms 1700000000000
                             :position-size-raw size
                             :payment-usdc-raw 1.5
                             :funding-rate-raw 0.0001}
                        texts (visible-strings (funding-history/funding-history-table [row] {}))]
                    (and (or (nil? dex) (not-any? #(= coin %) texts))
                         (some #(= token %) texts)
                         (or (nil? dex) (some #(= dex %) texts))
                         (some #(= (str (expected-size-number-text size) " " token) %) texts)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
