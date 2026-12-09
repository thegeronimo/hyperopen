(ns hyperopen.strategies.domain.expressions-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.domain.expressions :as expressions]
            [hyperopen.strategies.fixtures :as fixtures]))

(defn- near?
  [expected actual tolerance]
  (and (number? actual) (<= (js/Math.abs (- expected actual)) tolerance)))

(defn- ev
  ([expr] (ev expr {}))
  ([expr {:keys [row params]}]
   (expressions/evaluate expr {:row row :params params})))

(defn- excluded?
  [value]
  (= expressions/excluded value))

(defn- with-targets
  [targets]
  (assoc fixtures/document :targets (merge (:targets fixtures/document) targets)))

(defn- lcg-rows
  [seed n]
  (loop [state seed
         i 0
         rows []]
    (if (= i n)
      rows
      (let [next-state (mod (+ (* state 1664525) 1013904223) 4294967296)
            ratio (+ 0.9 (* 0.2 (/ next-state 4294967296)))]
        (recur next-state
               (inc i)
               (conj rows {:coin (str "xyz:R" i)
                           :snapshots {:reference {:mid 100.0}
                                       :signal {:mid (* 100.0 ratio)}}}))))))

(deftest literals-and-arithmetic-test
  (is (= 3 (ev 3)))
  (is (= "a" (ev "a")))
  (is (= :k (ev :k)))
  (is (nil? (ev nil)))
  (is (true? (ev true)))
  (is (= 6 (ev [:+ 1 2 3])))
  (is (= -4 (ev [:- 4])))
  (is (= 1 (ev [:- 4 2 1])))
  (is (= 24 (ev [:* 2 3 4])))
  (is (= 0.25 (ev [:/ 4])))
  (is (= 2 (ev [:/ 8 2 2])))
  (is (near? (js/Math.log 2) (ev [:ln 2]) 1e-12))
  (is (= 3 (ev [:abs -3])))
  (is (= 5 (ev [:max 1 5 3])))
  (is (= 1 (ev [:min 1 5 3])))
  (is (= 2 (ev [:clamp 5 0 2])))
  (is (= 0 (ev [:clamp -5 0 2])))
  (is (= 1 (ev [:clamp 1 0 2]))))

(deftest excluded-sentinel-test
  (testing "division by zero"
    (is (excluded? (ev [:/ 1 0])))
    (is (excluded? (ev [:/ 0]))))
  (testing "ln of non-positive"
    (is (excluded? (ev [:ln 0])))
    (is (excluded? (ev [:ln -1]))))
  (testing "nil operands"
    (is (excluded? (ev [:+ 1 nil])))
    (is (excluded? (ev [:* [:snapshot :signal :mid] 2] {:row {}}))))
  (testing "unknown fields, params and operators"
    (is (excluded? (ev [:snapshot :signal :volume] {:row {:snapshots {:signal {:volume 1}}}})))
    (is (excluded? (ev [:market :colour] {:row {:market {:colour 1}}})))
    (is (excluded? (ev [:param :missing] {:params {}})))
    (is (excluded? (ev [:eval 1])))
    (is (excluded? (ev [:ln 1 2]))))
  (testing "comparisons propagate"
    (is (excluded? (ev [:< [:/ 1 0] 2])))
    (is (excluded? (ev [:= [:/ 1 0] 2])))
    (is (excluded? (ev [:< nil 2])))
    (is (excluded? (ev [:not [:/ 1 0]]))))
  (testing "and/or are falsy-but-propagating"
    (is (false? (ev [:and [:/ 1 0] false])))
    (is (excluded? (ev [:and [:/ 1 0] true])))
    (is (true? (ev [:or [:/ 1 0] true])))
    (is (excluded? (ev [:or [:/ 1 0] false])))
    (is (true? (ev [:and true 1])))
    (is (false? (ev [:or false nil])))))

(deftest reads-test
  (let [row {:market {:coin "xyz:A" :delisted? false}
             :snapshots {:signal {:mid 10.0}}}
        context {:row row :params {:n 4 :flag false}}]
    (is (= 10.0 (ev [:snapshot :signal :mid] context)))
    (is (nil? (ev [:snapshot :reference :mid] context)))
    (is (= "xyz:A" (ev [:market :coin] context)))
    (is (false? (ev [:market :delisted?] context)))
    (is (= 4 (ev [:param :n] context)))
    (is (false? (ev [:param :flag] context)))))

(deftest comparisons-in-and-some-test
  (is (true? (ev [:< 1 2])))
  (is (false? (ev [:>= 1 2])))
  (is (true? (ev [:= "a" "a"])))
  (is (true? (ev [:not false])))
  (let [context {:params {:coins ["xyz:A" "xyz:B"]}
                 :row {:market {:coin "xyz:B"} :snapshots {:signal {:mid 1.0}}}}]
    (is (true? (ev [:in [:market :coin] [:param :coins]] context)))
    (is (false? (ev [:in "xyz:C" [:param :coins]] context)))
    (is (excluded? (ev [:in "xyz:A" 5] context)))
    (is (excluded? (ev [:in [:/ 1 0] [:param :coins]] context)))
    (is (true? (ev [:some? [:snapshot :signal :mid]] context)))
    (is (false? (ev [:some? [:snapshot :signal :bid]] context)))
    (is (false? (ev [:some? [:/ 1 0]] context)))))

(deftest universe-filter-test
  (let [coins (fn [params]
                (mapv :coin (expressions/evaluate-universe fixtures/document fixtures/venue-markets params)))]
    (is (= ["xyz:NVDA" "xyz:TSLA" "xyz:CRWV" "xyz:MSTR"]
           (coins (assoc fixtures/default-parameters :include-isolated? true))))
    (is (= ["xyz:NVDA" "xyz:TSLA"]
           (coins (assoc fixtures/default-parameters :include-isolated? false))))
    (is (= [] (coins (dissoc fixtures/default-parameters :universe-coins))))))

(deftest eligibility-test
  (let [stale-row (assoc-in (nth fixtures/worked-example-rows 1)
                            [:snapshots :signal :last-trade-age-ms] (* 120 60000))
        missing-row (update (nth fixtures/worked-example-rows 2) :snapshots dissoc :reference)
        rows [(first fixtures/worked-example-rows) stale-row missing-row (nth fixtures/worked-example-rows 3)]
        result (expressions/evaluate-eligibility fixtures/document rows fixtures/worked-example-parameters)]
    (is (= ["xyz:A" "xyz:D"] (mapv :coin (:eligible result))))
    (is (= [{:coin "xyz:B" :reason :signal-fresh}
            {:coin "xyz:C" :reason :has-reference-price}]
           (:excluded result)))
    (is (= 4 (:minimum-count result)))
    (is (false? (:enough? result))))
  (let [result (expressions/evaluate-eligibility fixtures/document fixtures/worked-example-rows
                                                 fixtures/worked-example-parameters)]
    (is (= 4 (count (:eligible result))))
    (is (true? (:enough? result)))))

(deftest worked-example-targets-test
  (let [targets (expressions/evaluate-targets fixtures/document fixtures/worked-example-rows
                                              fixtures/worked-example-gross-usd
                                              fixtures/worked-example-parameters)
        by-coin (into {} (map (juxt :coin :target-usd)) targets)]
    (testing "the published figures, within 1% of gross"
      (is (near? -40000 (by-coin "xyz:A") 1000))
      (is (near? -10000 (by-coin "xyz:B") 1000))
      (is (near? 10000 (by-coin "xyz:C") 1000))
      (is (near? 40000 (by-coin "xyz:D") 1000)))
    (testing "the exact log-return figures"
      (is (near? -39813.48 (by-coin "xyz:A") 0.05))
      (is (near? -10186.52 (by-coin "xyz:B") 0.05))
      (is (near? 9811.48 (by-coin "xyz:C") 0.05))
      (is (near? 40188.52 (by-coin "xyz:D") 0.05)))
    (is (near? 1 (reduce + (map :share targets)) 1e-12))
    (is (near? 0 (reduce + (map :target-usd targets)) 1e-6))
    (is (near? 0.0199089 (:transformed (first targets)) 1e-6))))

(deftest random-set-is-neutral-and-fully-grossed-test
  (let [rows (lcg-rows 42 12)
        targets (expressions/evaluate-targets fixtures/document rows 250000 {})]
    (is (= 12 (count targets)))
    (is (near? 0 (reduce + (map :target-usd targets)) 1e-6))
    (is (near? 250000 (reduce + (map #(js/Math.abs (:target-usd %)) targets)) 1e-6))
    (is (near? 1 (reduce + (map :share targets)) 1e-12))))

(deftest rank-weighting-test
  (let [document (with-targets {:weighting :rank})
        targets (expressions/evaluate-targets document fixtures/worked-example-rows 100000
                                              fixtures/worked-example-parameters)]
    (is (= [-37500 -12500 12500 37500] (mapv #(js/Math.round (:target-usd %)) targets))))
  (testing "direction follows the rank when a transformed value disagrees in sign"
    (let [document (with-targets {:score [:snapshot :signal :mid] :transform :none :weighting :rank :sign :follow})
          rows (mapv (fn [i mid] {:coin (str "xyz:" i) :snapshots {:signal {:mid mid}}})
                     (range) [-5 1 1.5 2.5])
          targets (expressions/evaluate-targets document rows 100 {})]
      (is (= [-37.5 -12.5 12.5 37.5] (mapv :target-usd targets))))))

(deftest equal-weighting-test
  (let [document (with-targets {:weighting :equal})
        targets (expressions/evaluate-targets document fixtures/worked-example-rows 100000
                                              fixtures/worked-example-parameters)]
    (is (= [-25000 -25000 25000 25000] (mapv #(js/Math.round (:target-usd %)) targets)))
    (is (every? #(near? 0.25 (:share %) 1e-12) targets))))

(deftest follow-sign-test
  (let [targets (expressions/evaluate-targets (with-targets {:sign :follow}) fixtures/worked-example-rows
                                              100000 fixtures/worked-example-parameters)]
    (is (pos? (:target-usd (first targets))))
    (is (neg? (:target-usd (last targets))))))

(deftest transforms-test
  (is (= [-1.5 -0.5 0.5 1.5] (expressions/transform-scores :rank [10 20 30 40])))
  (is (= [-1 0.5 0.5] (expressions/transform-scores :rank [1 5 5])))
  (is (= [0 0 0] (expressions/transform-scores :zscore [2 2 2])))
  (is (= [-1 1] (expressions/transform-scores :zscore [1 3])))
  (is (= [-1 1] (expressions/transform-scores :demean [1 3])))
  (is (= [1 3] (expressions/transform-scores :none [1 3])))
  (let [winsorized (expressions/transform-scores :winsorize (vec (concat (range 1 20) [1000])))]
    (is (near? 0 (reduce + winsorized) 1e-9))
    (is (< (apply max winsorized) 100))))

(deftest excluded-score-and-zero-weights-test
  (let [rows (conj fixtures/worked-example-rows
                   {:coin "xyz:Z" :snapshots {:reference {:mid 0} :signal {:mid 1.0}}}
                   {:coin "xyz:N" :snapshots {:reference {:mid 100.0}}})
        targets (expressions/evaluate-targets fixtures/document rows 100000 fixtures/worked-example-parameters)]
    (is (= {:coin "xyz:Z" :excluded :score-undefined} (nth targets 4)))
    (is (= {:coin "xyz:N" :excluded :score-undefined} (nth targets 5)))
    (is (near? -39813.48 (:target-usd (first targets)) 0.05)))
  (let [flat-rows (mapv #(assoc-in % [:snapshots :signal :mid] 100.0) fixtures/worked-example-rows)
        targets (expressions/evaluate-targets fixtures/document flat-rows 100000 fixtures/worked-example-parameters)]
    (is (every? #(zero? (:target-usd %)) targets))
    (is (every? #(zero? (:share %)) targets))))
