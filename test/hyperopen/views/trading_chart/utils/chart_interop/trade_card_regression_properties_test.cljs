(ns hyperopen.views.trading-chart.utils.chart-interop.trade-card-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.views.trading-chart.test-support.fake-dom :as fake-dom]
            [hyperopen.views.trading-chart.utils.chart-interop.trade-card :as trade-card]))

(def ^:private fee-gen
  (gen/one-of
   [(gen/fmap (fn [[sign mantissa exponent]]
                (* sign mantissa (js/Math.pow 10 exponent)))
              (gen/tuple (gen/elements [1 -1])
                         (gen/choose 0 9999)
                         (gen/choose -8 0)))
    (gen/elements [0 -0.0 0.01 -0.01 0.009999 -0.009999 -0.004 0.0031 0.00005 -0.00005 -0.0001 1234.5])]))

(def ^:private usdc-token-gen
  (gen/elements ["USDC" "usdc" "UsDc" nil]))

(def ^:private other-token-gen
  (gen/elements ["HYPE" "ETH" "BTC" "kPEPE"]))

(defn- digits-value
  [text]
  (js/parseFloat (str/replace text #"[^0-9.]" "")))

(defn- has-nonzero-digit?
  [text]
  (boolean (re-find #"[1-9]" text)))

(defn- signed-zero-text?
  [text]
  (boolean (re-find #"^[+-]\$0\.0+$" text)))

(deftest usdc-fee-never-renders-a-signed-zero-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [fee fee-gen
                               token usdc-token-gen]
                  (let [text (trade-card/format-fee fee token)]
                    (and (not (signed-zero-text? text))
                         (not (re-find #"^-\$0\.0+$" text))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest usdc-fee-keeps-sub-cent-values-visible-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [fee fee-gen
                               token usdc-token-gen]
                  (let [text (trade-card/format-fee fee token)
                        magnitude (js/Math.abs fee)]
                    (if (>= magnitude 0.0001)
                      (has-nonzero-digit? text)
                      true))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest usdc-fee-precision-and-sign-follow-magnitude-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [fee fee-gen
                               token usdc-token-gen]
                  (let [text (trade-card/format-fee fee token)
                        magnitude (js/Math.abs fee)
                        parsed (digits-value text)
                        tolerance (if (>= magnitude 0.01) 0.005000001 0.00005000001)]
                    (and (<= (js/Math.abs (- parsed magnitude)) tolerance)
                         (if (>= magnitude 0.01)
                           (boolean (re-find #"\.\d{2}$" text))
                           (boolean (re-find #"\.\d{2,4}$" text)))
                         (if (has-nonzero-digit? text)
                           (if (neg? fee)
                             (str/starts-with? text "-$")
                             (str/starts-with? text "$"))
                           (str/starts-with? text "$"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest mixed-and-named-token-fees-keep-their-token-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [fee fee-gen
                               token other-token-gen]
                  (and (= "Mixed tokens" (trade-card/format-fee fee :mixed))
                       (let [text (trade-card/format-fee fee token)]
                         (and (str/ends-with? text (str " " token))
                              (not (str/includes? text "$")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- group-with
  [fees fee-token closed-pnl]
  {:id "g" :time 1700006400 :side-kind :buy :sign 1 :count 1 :size 1
   :avg-price 10 :notional 10 :fees fees :fee-token fee-token :closed-pnl closed-pnl
   :position-after 1
   :fills [{:time-ms 1700010000000 :size 1 :price 10 :maker? true}]})

(defn- card-nodes
  [group opts]
  (trade-card/build-card-content (fake-dom/make-fake-document) group opts))

(defn- all-text
  [nodes]
  (mapcat fake-dom/collect-text-content nodes))

(defn- close-button
  [nodes]
  (some #(fake-dom/find-dom-node % (fn [n] (= "chart-trade-card-close" (aget n "data-role")))) nodes))

(defn- truncating-node?
  [nodes]
  (some #(fake-dom/find-dom-node % (fn [n] (str/includes? (str (aget n "className")) "truncate"))) nodes))

(deftest realized-pnl-and-fee-text-never-show-a-signed-zero-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [fee fee-gen
                               pnl fee-gen
                               token usdc-token-gen]
                  (let [texts (all-text (card-nodes (group-with fee token pnl) {:pinned? true}))]
                    (not-any? signed-zero-text? texts))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest close-button-exists-only-for-a-pinned-card-and-calls-back-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [pinned? gen/boolean
                               closable? gen/boolean
                               clicks (gen/choose 1 4)]
                  (let [closed* (atom 0)
                        opts (cond-> {:pinned? pinned?}
                               closable? (assoc :on-close #(swap! closed* inc)))
                        nodes (card-nodes (group-with 0.01 "USDC" 0) opts)
                        button (close-button nodes)]
                    (if (and pinned? closable?)
                      (do (dotimes [_ clicks] (fake-dom/click-dom-node! button))
                          (and (some? button) (= clicks @closed*)))
                      (nil? button)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest card-stat-values-wrap-instead-of-truncating-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [fee fee-gen
                               token (gen/one-of [usdc-token-gen other-token-gen])
                               pinned? gen/boolean]
                  (and (not (truncating-node? (card-nodes (group-with fee token 0) {:pinned? pinned?})))
                       (let [texts (all-text (card-nodes (group-with fee token 0) {:pinned? pinned?}))]
                         (boolean (some #(= (trade-card/format-fee fee token) %) texts))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
