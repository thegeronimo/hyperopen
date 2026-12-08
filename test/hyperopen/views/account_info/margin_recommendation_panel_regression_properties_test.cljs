(ns hyperopen.views.account-info.margin-recommendation-panel-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.account-info.margin-recommendation-panel :as panel]
            [hyperopen.views.account-info.positions-vm :as positions-vm]))

(def ^:private rec-result
  {:status :ok
   :coin "xyz:TSM"
   :dex "xyz"
   :risk-mode :balanced
   :alpha 0.02
   :horizon {:hours 72 :source :per-coin :samples 22 :bars 72}
   :as-of {:mark 437.51 :equity 12.42 :liquidation-px 424.2
           :notional 157.5 :side :long}
   :sigma {:hourly 0.017 :daily 0.083 :annualized 0.87
           :distance-frac 0.0304 :buffer-sigmas 0.74}
   :p-now 0.146
   :p-after 0.021
   :paths-count 4000
   :risk-level :high
   :recommended {:equity 18.64
                 :additional 6.22
                 :new-liquidation-px 403.1
                 :new-liq-change-frac 0.0497
                 :effective-leverage 8.4}
   :breakdown [{:key :maintenance :label "Maintenance requirement" :amount 5.41}]
   :confidence {:tier :high :n-bars 1080}})

(def ^:private row-vm
  (positions-vm/position-row-vm
   {:position {:coin "xyz:TSM"
               :szi "0.36"
               :entryPx "446.441"
               :positionValue "157.5"
               :liquidationPx "424.20"
               :marginUsed "12.42"
               :maxLeverage 10
               :leverage {:type "isolated" :value 10}}
    :dex "xyz"}))

(defn- node-children
  [node]
  (if (map? (second node))
    (drop 2 node)
    (rest node)))

(defn- all-nodes
  [root]
  (tree-seq vector? node-children root))

(defn- role-node
  [root role]
  (some #(when (and (vector? %)
                    (map? (second %))
                    (= role (:data-role (second %))))
           %)
        (all-nodes root)))

(defn- new-liq-strings
  [new-liquidation-px]
  (let [tree (panel/margin-recommendation-panel
              {:position-key "xyz:TSM|xyz"
               :rec {:status :ok
                     :result (assoc-in rec-result
                                       [:recommended :new-liquidation-px]
                                       new-liquidation-px)
                     :computed-at 1}
               :row-vm row-vm
               :read-only? false
               :risk-mode :balanced
               :anchor {:left 400 :right 460 :top 500
                        :viewport-width 1440 :viewport-height 900}})]
    (->> (all-nodes (role-node tree "margin-rec-new-liq"))
         (filter string?)
         (filter #(str/starts-with? % "$")))))

(def ^:private noisy-price-gen
  (gen/one-of
   [(gen/double* {:infinite? false :NaN? false :min 1e-4 :max 1e6})
    (gen/fmap (fn [[whole frac]] (+ whole (/ frac 1e8)))
              (gen/tuple (gen/choose 1 100000) (gen/choose 1 99999999)))
    (gen/return 367.15550076)]))

(deftest new-liquidation-price-text-is-fixed-two-decimals-near-the-input-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [price noisy-price-gen]
                  (let [texts (new-liq-strings price)
                        text (first texts)]
                    (and (= 1 (count texts))
                         (some? (re-matches #"\$[0-9,]+\.[0-9]{2}" text))
                         (<= (js/Math.abs (- (js/parseFloat (str/replace (subs text 1) "," ""))
                                             price))
                             (+ 0.005 (* 1e-9 price)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest new-liquidation-price-placeholder-for-non-numbers-property-test
  (let [result (tc/quick-check
                50
                (prop/for-all [value (gen/elements [nil "403.1" :none "abc"])]
                  (empty? (new-liq-strings value))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
