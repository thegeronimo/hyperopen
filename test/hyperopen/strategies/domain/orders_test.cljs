(ns hyperopen.strategies.domain.orders-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.domain.orders :as orders]
            [hyperopen.strategies.fixtures :as fixtures]))

(def policy
  {:slippage-cap-bps 10
   :depth-cap-fraction 0.25
   :depth-window-bps 10
   :window-minutes 10
   :imbalance-tolerance-fraction 0.05
   :exit-cap-step-bps 10})

(def deep 1000000)

(defn- book [mid]
  {:bid (- mid 0.01) :ask (+ mid 0.01) :mid mid :bid-depth-within-bps deep :ask-depth-within-bps deep})

(def worked-targets
  {"xyz:A" -40000 "xyz:B" -10000 "xyz:C" 10000 "xyz:D" 40000})

(def worked-rows
  (mapv (fn [{:keys [coin market]}] {:coin coin :target-usd (get worked-targets coin) :market market})
        fixtures/worked-example-rows))

(def worked-books
  {"xyz:A" (book 102) "xyz:B" (book 100.5) "xyz:C" (book 99.5) "xyz:D" (book 98)})

(def opts {:now-ms 1800118800000 :run-id "sleeve-1/2027-W02"})

(defn- by-coin [intents]
  (into {} (map (juxt :coin identity)) intents))

(deftest cap-and-legal-price-test
  (is (= 102.102 (orders/cap-price 102 10 :buy)))
  (is (= 101.898 (orders/cap-price 102 10 :sell)))
  (is (= 102.1 (orders/legal-limit-price 102 10 :buy 3)) "a buy rounds toward the mid onto a 5-figure tick")
  (is (= 101.9 (orders/legal-limit-price 102 10 :sell 3)) "a sell rounds up toward the mid")
  (is (= 98.098 (orders/legal-limit-price 98 10 :buy 3)))
  (is (= 99.599 (orders/legal-limit-price 99.5 10 :buy 3)))
  (is (nil? (orders/cap-price nil 10 :buy))))

(deftest worked-example-entry-intents-test
  (let [intents (orders/entry-intents worked-rows worked-books policy opts)
        by (by-coin intents)]
    (is (= 4 (count intents)))
    (testing "fade: sells for the risers A and B, buys for the fallers C and D"
      (is (= {"xyz:A" :sell "xyz:B" :sell "xyz:C" :buy "xyz:D" :buy}
             (into {} (map (juxt :coin :side)) intents))))
    (testing "sizes are the target over the mid, rounded down to szDecimals"
      (is (= {"xyz:A" 392.156 "xyz:B" 99.502 "xyz:C" 100.502 "xyz:D" 408.163}
             (into {} (map (juxt :coin :size)) intents))))
    (testing "notional is within one lot of the target"
      (doseq [{:keys [coin size]} intents]
        (let [mid (get-in worked-books [coin :mid])]
          (is (<= (js/Math.abs (- (* size mid) (js/Math.abs (get worked-targets coin)))) (* mid 0.001))))))
    (testing "limits at the 10 bps cap on the aggressive side"
      (is (= 101.898 (get-in by ["xyz:A" :raw-limit-px])))
      (is (= 101.9 (get-in by ["xyz:A" :limit-px])))
      (is (= 100.4 (get-in by ["xyz:B" :limit-px])))
      (is (= 99.599 (get-in by ["xyz:C" :limit-px])))
      (is (= 98.098 (get-in by ["xyz:D" :limit-px]))))
    (testing "one child each, sent at once, not reduce-only"
      (is (every? #(and (= 0 (:child-index %)) (= 1 (:child-count %))
                        (= 0 (:scheduled-offset-ms %)) (= (:now-ms opts) (:scheduled-at-ms %))
                        (false? (:reduce-only? %)) (= :entry (:kind %)))
                  intents)))))

(deftest entry-skips-dropped-and-unpriced-rows-test
  (let [rows (conj worked-rows
                   {:coin "xyz:E" :target-usd 5 :market {:sz-decimals 3} :dropped :below-minimum}
                   {:coin "xyz:F" :target-usd 5000 :market {:sz-decimals 3}})]
    (is (= #{"xyz:A" "xyz:B" "xyz:C" "xyz:D"}
           (set (map :coin (orders/entry-intents rows worked-books policy opts)))))))

(deftest child-split-test
  (testing "ceil(size / (cap * depth)) children, equal lots, remainder on the last"
    (let [row {:coin "xyz:X" :target-usd 1000.1 :market {:sz-decimals 3}}
          books {"xyz:X" {:mid 100 :ask-depth-within-bps 8 :bid-depth-within-bps 100}}
          intents (orders/entry-intents [row] books policy opts)]
      (is (= [1.666 1.666 1.666 1.666 1.666 1.671] (mapv :size intents)))
      (is (= 10001 (js/Math.round (* 1000 (reduce + (map :size intents))))))
      (is (= [0 1 2 3 4 5] (mapv :child-index intents)))
      (is (every? #(= 6 (:child-count %)) intents))
      (is (= [0 100000 200000 300000 400000 500000] (mapv :scheduled-offset-ms intents)))
      (is (every? #(= :buy (:side %)) intents))))
  (testing "a sell is split against bid depth"
    (let [row {:coin "xyz:X" :target-usd -1000.1 :market {:sz-decimals 3}}
          books {"xyz:X" {:mid 100 :ask-depth-within-bps 8 :bid-depth-within-bps 100}}]
      (is (= 1 (count (orders/entry-intents [row] books policy opts))))))
  (testing "an exact multiple splits evenly"
    (is (= [2 2 2 2 2] (orders/child-sizes 10 3 8 0.25 100))))
  (testing "children are never planned below the venue minimum order value"
    (is (= [1] (orders/child-sizes 1 3 0.1 0.25 15))))
  (testing "no depth leaves one child"
    (is (= [5] (orders/child-sizes 5 2 nil 0.25 100)))
    (is (= [5] (orders/child-sizes 5 2 0 0.25 100))))
  (testing "unknown szDecimals keeps the order whole rather than rounding it"
    (is (= [200.5] (orders/child-sizes 200.5 nil 1 0.25 100)))))

(deftest cloid-determinism-test
  (let [a (orders/cloid "run-1" "xyz:A" :entry 0)
        children (orders/entry-intents [{:coin "xyz:X" :target-usd 1000.1 :market {:sz-decimals 3}}]
                                       {"xyz:X" {:mid 100 :ask-depth-within-bps 8}}
                                       policy opts)]
    (is (re-matches #"0x[0-9a-f]{32}" a))
    (is (= a (orders/cloid "run-1" "xyz:A" :entry 0)) "same inputs, same id")
    (is (= (mapv :cloid children)
           (mapv :cloid (orders/entry-intents [{:coin "xyz:X" :target-usd 1000.1 :market {:sz-decimals 3}}]
                                              {"xyz:X" {:mid 100 :ask-depth-within-bps 8}}
                                              policy opts)))
        "a rebuild yields the same ids")
    (is (= 6 (count (set (map :cloid children)))) "unique across children")
    (is (every? #(re-matches #"0x[0-9a-f]{32}" %) (map :cloid children)))
    (is (= 6 (count (set [a
                          (orders/cloid "run-2" "xyz:A" :entry 0)
                          (orders/cloid "run-1" "xyz:B" :entry 0)
                          (orders/cloid "run-1" "xyz:A" :exit 0)
                          (orders/cloid "run-1" "xyz:A" :exit 0 1)
                          (orders/cloid "run-1" "xyz:A" :entry 1)]))))))

(deftest imbalance-trim-test
  (let [markets (into {} (map (juxt :coin :market)) fixtures/worked-example-rows)
        filled [{:coin "xyz:A" :side :buy :filled-usd 40000 :market (get markets "xyz:A")}
                {:coin "xyz:B" :side :buy :filled-usd 10000 :market (get markets "xyz:B")}
                {:coin "xyz:C" :side :sell :filled-usd 10000 :market (get markets "xyz:C")}
                {:coin "xyz:D" :side :sell :filled-usd 20000 :market (get markets "xyz:D")}]]
    (testing "longs 50k against shorts 30k on 100k gross is over the 5k tolerance"
      (let [trims (orders/imbalance-trim filled policy 100000)]
        (is (= ["xyz:A" "xyz:B"] (mapv :coin trims)) "larger side only, largest first")
        (is (= [16000 4000] (mapv :trim-usd trims)) "proportional to each position")
        (is (every? #(and (:reduce-only? %) (= :sell (:side %)) (= :trim (:kind %))) trims))
        (let [after (map (fn [{:keys [coin filled-usd side] :as row}]
                           (let [trim (some #(when (= coin (:coin %)) (:trim-usd %)) trims)]
                             (assoc row :filled-usd (- filled-usd (or trim 0)) :side side)))
                         filled)]
          (is (<= (:gap-usd (orders/imbalance after)) 5000)))))
    (testing "with books the trims carry sizes, capped limits and cloids"
      (let [trims (orders/imbalance-trim filled policy 100000 worked-books opts)
            a (first trims)]
        (is (= 156.862 (:size a)))
        (is (= 101.9 (:limit-px a)))
        (is (re-matches #"0x[0-9a-f]{32}" (:cloid a)))))
    (testing "a trim takes at most what the entry bought"
      (let [size-of (fn [bought] (-> (assoc-in filled [0 :filled-size] bought)
                                     (orders/imbalance-trim policy 100000 worked-books opts)
                                     first :size))]
        (is (= 150 (size-of 150)))
        (is (= 156.862 (size-of 400)))))
    (testing "a gap within tolerance needs no trim"
      (is (= [] (orders/imbalance-trim (assoc-in filled [3 :filled-usd] 36000) policy 100000)))
      (is (= [] (orders/imbalance-trim (assoc-in filled [3 :filled-usd] 35000) policy 100000))
          "a gap exactly at the tolerance is left alone"))
    (testing "shorts larger trims shorts with buys"
      (let [trims (orders/imbalance-trim (assoc-in filled [3 :filled-usd] 60000) policy 100000)]
        (is (= ["xyz:D" "xyz:C"] (mapv :coin trims)))
        (is (every? #(= :buy (:side %)) trims))))))

(deftest exit-intents-test
  (let [markets (into {} (map (juxt :coin :market)) fixtures/worked-example-rows)
        positions [{:coin "xyz:A" :size -200.5 :market (get markets "xyz:A")}
                   {:coin "xyz:B" :size 99.502 :market (get markets "xyz:B")}
                   {:coin "xyz:C" :size 0 :market (get markets "xyz:C")}]]
    (testing "reduce-only, opposite side, sized from the positions held"
      (let [intents (orders/exit-intents positions worked-books policy 0 opts)
            by (by-coin intents)]
        (is (= #{"xyz:A" "xyz:B"} (set (keys by))))
        (is (every? #(and (true? (:reduce-only? %)) (= :exit (:kind %))) intents))
        (is (= :buy (get-in by ["xyz:A" :side])))
        (is (= 200.5 (get-in by ["xyz:A" :size])))
        (is (= :sell (get-in by ["xyz:B" :side])))
        (is (= 99.502 (get-in by ["xyz:B" :size])))
        (is (= 102.102 (get-in by ["xyz:A" :raw-limit-px])))))
    (testing "the cap widens by the step on each attempt"
      (is (= [10 20 30] (mapv #(orders/exit-cap-bps policy %) [0 1 2])))
      (is (= 102.306 (:raw-limit-px (first (orders/exit-intents positions worked-books policy 2 opts)))))
      (is (= 102.3 (:limit-px (first (orders/exit-intents positions worked-books policy 2 opts)))))
      (is (= 100.299 (:raw-limit-px (second (orders/exit-intents positions worked-books policy 1 opts)))))
      (is (= 100.3 (:limit-px (second (orders/exit-intents positions worked-books policy 1 opts))))))
    (testing "each attempt gets fresh cloids"
      (is (not= (:cloid (first (orders/exit-intents positions worked-books policy 0 opts)))
                (:cloid (first (orders/exit-intents positions worked-books policy 1 opts))))))))
