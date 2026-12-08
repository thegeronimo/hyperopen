(ns hyperopen.views.funding-comparison.vm-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.funding-comparison-view :as view]
            [hyperopen.views.funding-comparison.vm :as vm]))

(def ^:private coin-pool
  ["AAA" "BBB" "CCC" "DDD" "EEE" "FFF" "GGG"])

(def ^:private interval-gen
  (gen/elements [1 4 8]))

(def ^:private rate-gen
  (gen/fmap #(/ % 10000.0) (gen/choose -60 60)))

(def ^:private numeric-payload-gen
  (gen/let [rate rate-gen
            interval interval-gen]
    {:fundingRate (str rate)
     :fundingIntervalHours interval}))

(def ^:private non-numeric-payload-gen
  (gen/let [interval interval-gen
            bad-rate (gen/elements [::missing nil "" "   " "abc" "NaN" "Infinity"])]
    (if (= ::missing bad-rate)
      {:fundingIntervalHours interval}
      {:fundingRate bad-rate
       :fundingIntervalHours interval})))

(def ^:private venue-payload-gen
  (gen/frequency [[2 (gen/return nil)]
                  [5 numeric-payload-gen]
                  [3 non-numeric-payload-gen]]))

(def ^:private spec-gen
  (gen/let [hl venue-payload-gen
            bin venue-payload-gen
            bybit venue-payload-gen
            open-interest (gen/one-of [(gen/return nil) (gen/choose 0 1000)])]
    {:hl hl :bin bin :bybit bybit :open-interest open-interest}))

(def ^:private specs-gen
  (gen/let [n (gen/choose 1 7)
            specs (gen/vector spec-gen n)
            order (gen/shuffle coin-pool)]
    (mapv vector (take n order) specs)))

(def ^:private favorites-gen
  (gen/fmap (fn [coins] (set (map #(str "perp:" %) coins)))
            (gen/vector (gen/elements coin-pool) 0 7)))

(def ^:private column-gen
  (gen/elements [:coin :open-interest :hyperliquid :binance :bybit
                 :binance-hl-arb :bybit-hl-arb]))

(def ^:private arb-column-gen
  (gen/elements [:binance-hl-arb :bybit-hl-arb]))

(def ^:private direction-gen
  (gen/elements [:asc :desc]))

(defn- venue-entries
  [{:keys [hl bin bybit]}]
  (vec (keep (fn [[venue payload]] (when payload [venue payload]))
             [["HlPerp" hl] ["BinPerp" bin] ["BybitPerp" bybit]])))

(defn- build-state
  [coin-specs favorites column direction]
  {:funding-comparison-ui {:query "" :timeframe :hour
                           :sort {:column column :direction direction}}
   :funding-comparison
   {:predicted-fundings (mapv (fn [[coin spec]] [coin (venue-entries spec)])
                              coin-specs)}
   :asset-selector
   {:favorites favorites
    :market-by-key (into {}
                         (keep (fn [[coin {:keys [open-interest]}]]
                                 (when open-interest
                                   [(str "perp:" coin)
                                    {:coin coin :openInterest open-interest}])))
                         coin-specs)}})

(defn- run-vm
  [state]
  (vm/reset-funding-comparison-vm-cache!)
  (:rows (vm/funding-comparison-vm state)))

(defn- numeric-rate
  [payload]
  (let [raw (:fundingRate payload)
        parsed (when (string? raw) (js/parseFloat raw))]
    (when (and (number? parsed) (js/isFinite parsed))
      parsed)))

(defn- hourly
  [payload]
  (when-let [rate (numeric-rate payload)]
    (/ rate (:fundingIntervalHours payload))))

(defn- reference-values
  [{:keys [hl bin bybit open-interest]} coin]
  (let [hl-rate (numeric-rate hl)
        bin-rate (hourly bin)
        bybit-rate (hourly bybit)]
    {:coin coin
     :open-interest open-interest
     :hyperliquid hl-rate
     :binance bin-rate
     :bybit bybit-rate
     :binance-hl-arb (when (and bin-rate hl-rate) (- bin-rate hl-rate))
     :bybit-hl-arb (when (and bybit-rate hl-rate) (- bybit-rate hl-rate))}))

(defn- sort-key
  [reference column]
  (if (= column :coin)
    (.toLowerCase (:coin reference))
    (or (get reference column) js/Number.NEGATIVE_INFINITY)))

(defn- ordered?
  [keys direction]
  (every? (fn [[a b]]
            (if (= direction :desc) (>= (compare a b) 0) (<= (compare a b) 0)))
          (partition 2 1 keys)))

(defn- has-cex?
  [{:keys [bin bybit]}]
  (boolean (or (numeric-rate bin) (numeric-rate bybit))))

(def ^:private tone-classes
  #{"text-[#36e1d3]" "text-ho-sell-hi" "text-trading-text-secondary"})

(defn- expected-arb-tone
  [raw-diff]
  (cond
    (not (number? raw-diff)) "text-trading-text-secondary"
    (pos? raw-diff) "text-[#36e1d3]"
    (neg? raw-diff) "text-ho-sell-hi"
    :else "text-trading-text-secondary"))

(defn- tone-matches?
  [node raw-diff]
  (= #{(expected-arb-tone raw-diff)}
     (set (filter tone-classes (hiccup/node-class-set node)))))

(defn- table-arb-spans
  [tr]
  (let [cells (vec (filter vector? (hiccup/node-children tr)))]
    [(first (filter vector? (hiccup/node-children (nth cells 4))))
     (first (filter vector? (hiccup/node-children (nth cells 6))))]))

(defn- card-arb-spans
  [card]
  (hiccup/find-all-nodes card #(and (= :span (first %))
                                    (contains? (hiccup/node-attrs %) :title))))

(defn- data-role-nodes
  [tree role]
  (hiccup/find-all-nodes tree #(= role (:data-role (hiccup/node-attrs %)))))

(deftest arb-columns-sort-by-signed-difference-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [coin-specs specs-gen
                               column arb-column-gen
                               direction direction-gen]
                  (let [rows (run-vm (build-state coin-specs #{} column direction))
                        spec-by-coin (into {} coin-specs)
                        references (map #(reference-values (spec-by-coin (:coin %)) (:coin %))
                                        rows)]
                    (and (ordered? (map #(sort-key % column) references) direction)
                         (every? (fn [[row ref]]
                                   (let [diff (get ref column)
                                         arb (get row column)]
                                     (if diff
                                       (and (= diff (:raw-diff arb))
                                            (= (js/Math.abs diff) (:value arb)))
                                       (and (nil? (:raw-diff arb)) (nil? (:value arb))))))
                                 (map vector rows references))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest rows-without-any-cex-funding-rate-are-dropped-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [coin-specs specs-gen
                               column column-gen
                               direction direction-gen]
                  (let [rows (run-vm (build-state coin-specs #{} column direction))
                        expected (set (keep (fn [[coin spec]] (when (has-cex? spec) coin))
                                            coin-specs))]
                    (and (= expected (set (map :coin rows)))
                         (= (count expected) (count rows))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest sorted-order-follows-column-and-direction-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [coin-specs specs-gen
                               favorites favorites-gen
                               column column-gen
                               direction direction-gen]
                  (let [rows (run-vm (build-state coin-specs favorites column direction))
                        spec-by-coin (into {} coin-specs)
                        keys (map #(sort-key (reference-values (spec-by-coin (:coin %)) (:coin %))
                                             column)
                                  rows)]
                    (ordered? keys direction))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest favorites-never-change-row-order-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [coin-specs specs-gen
                               favorites favorites-gen
                               column column-gen
                               direction direction-gen]
                  (let [with-favorites (run-vm (build-state coin-specs favorites column direction))
                        without-favorites (run-vm (build-state coin-specs #{} column direction))]
                    (and (= (map :coin without-favorites) (map :coin with-favorites))
                         (every? (fn [row]
                                   (= (contains? favorites (str "perp:" (:coin row)))
                                      (:favorite? row)))
                                 with-favorites)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest arb-cell-tone-follows-sign-of-raw-diff-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [raw-diff (gen/one-of [(gen/return 0)
                                                     (gen/return -0.0)
                                                     (gen/double* {:infinite? false :NaN? false})])
                               direction (gen/elements [nil "Long" "Short"])]
                  (let [cell (#'view/arb-cell {:value (js/Math.abs raw-diff)
                                               :direction direction
                                               :raw-diff raw-diff})]
                    (tone-matches? cell raw-diff))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest rendered-arb-cells-and-cards-tone-follows-sign-of-raw-diff-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [coin-specs specs-gen
                               column column-gen
                               direction direction-gen]
                  (let [state (build-state coin-specs #{} column direction)
                        _ (vm/reset-funding-comparison-vm-cache!)
                        tree (view/funding-comparison-view state)
                        spec-by-coin (into {} coin-specs)
                        coins (map :coin (run-vm state))
                        expected (map (fn [coin]
                                        (let [ref (reference-values (spec-by-coin coin) coin)]
                                          [(:binance-hl-arb ref) (:bybit-hl-arb ref)]))
                                      coins)
                        table-rows (data-role-nodes tree "funding-comparison-row")
                        cards (data-role-nodes tree "funding-comparison-mobile-row")
                        spans-match? (fn [spans diffs]
                                       (and (= 2 (count spans))
                                            (every? true? (map tone-matches? spans diffs))))]
                    (and (= (count coins) (count table-rows) (count cards))
                         (every? true? (map spans-match? (map table-arb-spans table-rows) expected))
                         (every? true? (map spans-match? (map card-arb-spans cards) expected))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
