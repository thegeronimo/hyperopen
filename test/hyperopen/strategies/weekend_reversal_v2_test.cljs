(ns hyperopen.strategies.weekend-reversal-v2-test
  "Version 2 of the weekend rule (HO-SPEC-015 v0.4): category universe frozen
  on the run, previous-weekend volume floor, read failures, the 10% cap,
  per-market costs, the fee check, and moving sleeves from version 1."
  (:require [cljs.spec.alpha :as s]
            [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.application.snapshots :as snapshots]
            [hyperopen.strategies.catalog.weekend-reversal :as weekend]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.cycle :as cycle]
            [hyperopen.strategies.domain.expressions :as expressions]
            [hyperopen.strategies.domain.signal :as signal]
            [hyperopen.strategies.domain.validate :as validate]
            [hyperopen.strategies.registry :as registry]
            [hyperopen.strategies.run-actions :as run-actions]))

(def document weekend/document)

(defn- near?
  [expected actual tolerance]
  (and (number? actual) (<= (js/Math.abs (- expected actual)) tolerance)))

(def hour-ms 3600000)

(def january-anchor
  "Monday 11 January 2027 00:00 EST, the week of Friday 15 January."
  1799643600000)

(def friday-16-00 1800046800000)
(def saturday-11-00 1800115200000)

(defn- stock
  ([i] (stock i {}))
  ([i extra]
   (merge {:coin (str "xyz:S" (if (< i 10) (str "0" i) i)) :dex "xyz" :idx i :sz-decimals 2 :max-leverage 10
           :only-isolated? false :delisted? false :growth-mode? true :category :stocks :mark 100.0}
          extra)))

(def markets
  "Fifteen stocks plus a commodity the universe filter must leave out."
  (into {"xyz:GOLD" (stock 99 {:coin "xyz:GOLD" :category :commodities})}
        (map (fn [i] (let [m (stock i)] [(:coin m) m])))
        (range 15)))

(def uncategorised-markets
  "The same markets as a read after the universe is frozen returns them:
  categories are not fetched, so every row's `:category` is nil."
  (into {} (map (fn [[coin market]] [coin (assoc market :category nil)])) markets))

(def stock-coins (vec (sort (remove #{"xyz:GOLD"} (keys markets)))))

(defn- book
  [mid & {:keys [spread-bps age-ms] :or {spread-bps 4 age-ms 60000}}]
  (let [half (* mid (/ spread-bps 20000))]
    {:mid mid :bid (- mid half) :ask (+ mid half) :last-trade-age-ms age-ms
     :bid-depth-within-bps 1000 :ask-depth-within-bps 1000 :depth-within-bps 1000 :provenance :live}))

(defn- reference-snapshots
  "Every market at 100 with $1M previous-weekend volume, except S12 below the
  floor and S13 with no previous weekend."
  []
  (into {}
        (map (fn [coin]
               [coin (assoc (book 100.0) :prior-volume-usd
                            (case coin "xyz:S12" 100000 "xyz:S13" nil 1000000))]))
        (keys markets)))

(defn- signal-mid
  [coin]
  (if (= coin "xyz:S00")
    110.0
    (+ 100.0 (* 0.2 (- (js/parseInt (subs coin 5) 10) 7)))))

(defn- signal-snapshots
  "S00 jumps 10%; S14's read failed."
  [& {:keys [spread-bps]}]
  (into {}
        (map (fn [coin]
               [coin (if (= coin "xyz:S14")
                       {:mid nil :provenance :live :error "HTTP 429"}
                       (book (signal-mid coin) :spread-bps (or spread-bps 4)))]))
        (keys markets)))

(def sleeve
  {:id "sleeve-v2" :strategy-id :weekend-reversal :strategy-version 2 :allocated-usd 100000
   :parameters (sleeves/default-parameters document)})

(defn- steps []
  (into {} (map (juxt :id identity)) (cycle/timed-steps (:schedule document) january-anchor)))

(defn- signal-run
  ([] (signal-run {}))
  ([{:keys [sleeve* signal]}]
   (let [sleeve* (or sleeve* sleeve)
         run (cycle/new-run document sleeve* january-anchor :paper)
         run (cycle/apply-step document sleeve* run (:reference (steps))
                               {:markets markets :snapshots (reference-snapshots)} friday-16-00)]
     (cycle/apply-step document sleeve* run (:signal (steps))
                       {:markets uncategorised-markets :snapshots (or signal (signal-snapshots))} saturday-11-00))))

(defn- row [run coin]
  (first (filter #(= coin (:coin %)) (:signal-table run))))

(deftest shipped-versions-test
  (is (= [1 2] (mapv :version (registry/shipped-documents))))
  (is (nil? (validate/validate-document weekend/document-v1)))
  (is (nil? (validate/validate-document document)))
  (is (= 2 (:version (registry/document-by-id (registry/shipped-documents) :weekend-reversal)))))

(deftest prior-volume-validation-test
  (let [bad (assoc-in document [:schedule :steps 0 :prior-volume] {:from :exit :to :nowhere})
        messages (map :message (validate/validate-document bad))]
    (is (some #(re-find #"not a step in the schedule" %) messages))
    (is (some #(re-find #"listed before" %)
              (map :message (validate/validate-document
                             (assoc-in document [:schedule :steps 0 :prior-volume] {:from :exit :to :reference})))))))

(deftest prior-window-test
  (testing "January: the previous Friday 16:00 EST to Sunday 20:00 EST"
    (is (= {:from-ms 1799442000000 :to-ms 1799629200000}
           (cycle/prior-window document january-anchor (:reference (steps))))))
  (testing "across the March daylight-saving change: Friday 16:00 EST to Sunday 20:00 EDT"
    (let [anchor 1805083200000
          reference (first (cycle/timed-steps (:schedule document) anchor))]
      (is (= {:from-ms 1804885200000 :to-ms 1805068800000}
             (cycle/prior-window document anchor reference)))))
  (is (nil? (cycle/prior-window document january-anchor (:signal (steps))))))

(deftest candles-prior-volume-test
  (let [from 1000000000000
        to (+ from (* 3 hour-ms))
        candles [{:t (- from hour-ms) :v "5" :c "10"}
                 {:t from :v "10" :c "100"}
                 {:t (+ from hour-ms) :v "1" :c "200"}
                 {:t (+ from (* 2 hour-ms)) :v "2" :c "50"}
                 {:t to :v "1000" :c "1000"}]]
    (is (= 1300 (snapshots/candles->prior-volume candles from to)) "volume x close inside [from, to)")
    (is (nil? (snapshots/candles->prior-volume (drop 2 candles) from to)) "no candle at or before the window opens")
    (is (nil? (snapshots/candles->prior-volume nil from to)))))

(deftest annotation-categories-test
  (let [payload [["xyz:NVDA" {:category "stocks" :displayName "NVDA"}]
                 ["xyz:GOLD" {:category "commodities"}]
                 ["xyz:NONE" {:displayName "none"}]]
        categories (snapshots/annotation-categories payload)]
    (is (= {"xyz:NVDA" :stocks "xyz:GOLD" :commodities} categories))
    (is (= :stocks (get-in (snapshots/normalize-markets
                            [{:universe [{:name "xyz:NVDA" :szDecimals 3 :maxLeverage 10}]}
                             [{:markPx "100" :dayNtlVlm "1"}]]
                            "xyz" categories)
                           ["xyz:NVDA" :category])))))

(deftest universe-frozen-at-reference-test
  (let [run (cycle/new-run document sleeve january-anchor :paper)
        run (cycle/apply-step document sleeve run (:reference (steps))
                              {:markets markets :snapshots (reference-snapshots)} friday-16-00)]
    (is (= stock-coins (:universe-coins run)) "category :stocks only, sorted")
    (is (= stock-coins (run-actions/universe-coins run)))))

(deftest volume-floor-and-read-failures-test
  (let [run (signal-run)]
    (is (= :stocks (get-in run [:markets "xyz:S00" :category])) "a later read without categories keeps the frozen universe's")
    (is (= :signal-taken (:state run)))
    (is (= 12 (get-in run [:signal :eligible-count])))
    (is (= 15 (get-in run [:signal :universe-count])))
    (is (= 1 (get-in run [:signal :read-failed-count])))
    (is (= :prior-weekend-volume (:exclusion-reason (row run "xyz:S12"))) "below $250,000")
    (is (= :prior-weekend-volume (:exclusion-reason (row run "xyz:S13"))) "no previous weekend")
    (is (= :read-failed (:exclusion-reason (row run "xyz:S14"))) "a failed read is not ineligibility")
    (is (nil? (row run "xyz:GOLD")))
    (is (= 1000000 (:prior-volume-usd (row run "xyz:S01"))))))

(deftest too-many-read-failures-skip-test
  (let [failing #{"xyz:S01" "xyz:S02"}
        signal (into {} (map (fn [[coin snapshot]]
                               [coin (if (failing coin) {:mid nil :provenance :live :error "HTTP 429"} snapshot)]))
                     (signal-snapshots))
        run (signal-run {:signal signal})]
    (is (= :skipped (:state run)))
    (is (re-find #"Reads failed for 3 of 15" (:skip-reason run)))))

(deftest stale-and-tradeless-snapshots-test
  (let [signal (-> (signal-snapshots)
                   (assoc-in ["xyz:S01" :last-trade-age-ms] (* 61 60000))
                   (update "xyz:S02" dissoc :last-trade-age-ms))
        run (signal-run {:signal signal})]
    (is (= :signal-fresh (:exclusion-reason (row run "xyz:S01"))) "last trade over 60 minutes old")
    (is (= :signal-fresh (:exclusion-reason (row run "xyz:S02"))) "a live book with no trades is stale")))

(deftest cap-shares-converges-to-independent-fixed-point-test
  (testing "uncapped shares 6/22 and 1/22 per side: a 10% cap holds each large market at 0.10 and the five small ones share 0.40, 0.08 each"
    (let [shares (into [(/ 6 22)] (concat (repeat 5 (/ 1 22)) [(- (/ 6 22))] (repeat 5 (- (/ 1 22)))))
          {capped :shares :keys [met? passes]} (expressions/cap-shares shares 0.1 true)]
      (is met?)
      (is (< 1 passes expressions/max-cap-passes))
      (is (near? 0.1 (first capped) 1e-4))
      (is (near? 0.08 (second capped) 1e-4))
      (is (near? -0.08 (last capped) 1e-4))
      (is (near? 1 (reduce + (map #(js/Math.abs %) capped)) 1e-12))
      (is (near? 0 (reduce + capped) 1e-12))))
  (testing "one short against eleven longs cannot be capped and stays dollar-neutral"
    (let [shares (into [-0.5] (repeat 11 (/ 0.5 11)))
          {:keys [met? passes] capped :shares} (expressions/cap-shares shares 0.1 true)]
      (is (false? met?))
      (is (= expressions/max-cap-passes passes))
      (is (near? 0 (reduce + capped) 1e-9)))))

(deftest cap-applied-in-signal-test
  (let [run (signal-run)
        eligible (filter :eligible? (:signal-table run))
        s00 (row run "xyz:S00")]
    (is (> (:share-uncapped s00) 0.3) "S00's 10% jump dominates before the cap")
    (is (near? 0.1 (:share s00) 1e-4))
    (is (every? #(<= (:share %) (+ 0.1 1e-4)) eligible))
    (is (near? 1 (reduce + (map :share eligible)) 1e-6))
    (is (neg? (:target-usd s00)) "fade: the riser is shorted")
    (is (near? -10000 (:target-usd s00) 10) "1x on $100,000, uncut by the margin ceiling, within the cap's 1 bp tolerance")
    (is (false? (get-in run [:signal :margin-scaled?])) "margin is notional over each market's max leverage")
    (is (true? (get-in run [:signal :cap :met?])))
    (is (true? (get-in run [:signal :cap :binding?])))))

(deftest worked-example-uncapped-test
  (testing "the research note's four markets reproduce exactly with the cap off"
    (let [rows (mapv (fn [[coin mid]]
                       {:coin coin :market (stock 0 {:coin coin})
                        :snapshots {:reference {:mid 100.0} :signal {:mid mid}}})
                     [["xyz:A" 102.0] ["xyz:B" 100.5] ["xyz:C" 99.5] ["xyz:D" 98.0]])
          params (assoc (sleeves/default-parameters document) :per-market-cap-fraction 1)
          {:keys [targets cap]} (expressions/evaluate-target-set document rows 100000 params)]
      (is (= [-39813 -10187 9811 40189] (mapv #(js/Math.round (:target-usd %)) targets)))
      (is (false? (:binding? cap)))))
  (testing "with the 10% cap four markets cannot reach it"
    (let [rows (mapv (fn [[coin mid]]
                       {:coin coin :snapshots {:reference {:mid 100.0} :signal {:mid mid}}})
                     [["xyz:A" 102.0] ["xyz:B" 100.5] ["xyz:C" 99.5] ["xyz:D" 98.0]])
          {:keys [cap]} (expressions/evaluate-target-set document rows 100000 (sleeves/default-parameters document))]
      (is (false? (:met? cap)))
      (is (< 0.2 (:largest-share cap)) "the summary shows how far over the cap it stays"))))

(deftest expected-cost-and-fee-check-test
  (let [run (signal-run)]
    (is (near? 6 (get-in run [:signal :expected-cost-bps]) 1e-6) "4 bps spread + 2 bps fee on growth-mode markets")
    (is (= 20 (get-in run [:signal :cost-ceiling-bps]))))
  (testing "a market without growth mode costs the standard fee"
    (is (= 18 (signal/round-trip-fee-bps (sleeves/default-parameters document) {:growth-mode? false})))
    (is (= 2 (signal/round-trip-fee-bps (sleeves/default-parameters document) {:growth-mode? true}))))
  (testing "spreads wide enough to push the expected cost over 20 bps skip the weekend"
    (let [run (signal-run {:signal (signal-snapshots :spread-bps 30)})]
      (is (= :skipped (:state run)))
      (is (re-find #"Expected round-trip cost 32.0 bps is above the ceiling of 20.0 bps" (:skip-reason run))))))

(deftest paper-result-per-market-cost-test
  (let [run {:allocated-usd 10000
             :parameters (sleeves/default-parameters document)
             :markets {"xyz:A" {:growth-mode? true} "xyz:B" {:growth-mode? false}}
             :signal-table [{:coin "xyz:A" :spread-bps 6} {:coin "xyz:B" :spread-bps nil}]
             :exit-spread-bps {"xyz:A" 4}
             :exit-px {"xyz:A" 101.0 "xyz:B" 99.0}
             :fills {:entry [{:coin "xyz:A" :side :buy :size 50 :px 100.0 :usd 5000}
                             {:coin "xyz:B" :side :sell :size 50 :px 100.0 :usd 5000}]}}
        result (cycle/paper-result run)]
    (is (near? 15 (- (:pnl-usd result) (:result-usd result)) 1e-9)
        "A: 3 + 2 + 2 = 7 bps of 5,000 = 3.5; B: 2.5 + 2.5 (fallback 5) + 18 = 23 bps of 5,000 = 11.5")
    (is (near? 15 (:realised-cost-bps result) 1e-9) "15 USD on 10,000 of gross notional")
    (is (near? 100 (:pnl-usd result) 1e-9))))

(deftest paper-result-flat-cost-for-version-1-test
  (let [run {:allocated-usd 10000
             :parameters (sleeves/default-parameters weekend/document-v1)
             :exit-px {"xyz:A" 100.0}
             :fills {:entry [{:coin "xyz:A" :side :buy :size 100 :px 100.0 :usd 10000}]}}]
    (is (near? -4 (:result-usd (cycle/paper-result run)) 1e-9) "4 bps of 10,000")))

(defn- state-with
  [sleeve* runs]
  {:strategies {:registry {:documents (registry/registry-index (registry/shipped-documents))}
                :sleeves {(:id sleeve*) sleeve*}
                :runs (into {} (map (juxt :id identity)) runs)}})

(def v1-sleeve
  {:id "sleeve-old" :strategy-id :weekend-reversal :strategy-version 1
   :account {:address "0xabc" :kind :main :vault-address nil}
   :mode :live :armed? true :allocated-usd 5000 :created-at-ms 1
   :parameters (assoc (sleeves/default-parameters weekend/document-v1)
                      :leverage 2
                      :universe-coins ["xyz:NVDA"])})

(defn- s-valid? [sleeve*]
  (s/valid? ::contracts/sleeve sleeve*))

(deftest upgrade-sleeve-test
  (let [upgraded (sleeves/upgraded-sleeve (state-with v1-sleeve []) v1-sleeve)]
    (is (= 2 (:strategy-version upgraded)))
    (is (= 2 (get-in upgraded [:parameters :leverage])) "a value the user changed is kept")
    (is (= 12 (get-in upgraded [:parameters :minimum-eligible])) "an old default takes the new default")
    (is (= 20 (get-in upgraded [:parameters :cost-ceiling-bps])))
    (is (not (contains? (:parameters upgraded) :universe-coins)) "parameters version 2 no longer declares are dropped")
    (is (not (contains? (:parameters upgraded) :assumed-cost-bps)))
    (is (= (vec (remove #{"xyz:NVDA"} weekend/v1-universe-coins)) (get-in upgraded [:parameters :excluded-coins]))
        "coins trimmed from the version 1 universe stay out of version 2")
    (is (= 0.0162 (get-in upgraded [:parameters :loss-limit-fraction-at-1x])) "an untouched loss limit takes the new default")
    (is (nil? (validate/validate-parameters document (:parameters upgraded))))
    (is (= (select-keys v1-sleeve [:id :mode :armed? :allocated-usd :account])
           (select-keys upgraded [:id :mode :armed? :allocated-usd :account])))
    (is (true? (sleeves/live-eligible? (state-with upgraded []) upgraded)))
    (is (s-valid? upgraded)))
  (testing "a tightened version 1 loss limit keeps the same effective limit"
    (let [tight (assoc-in v1-sleeve [:parameters :run-loss-limit-fraction] 0.01)
          upgraded (sleeves/upgraded-sleeve (state-with tight []) tight)]
      (is (near? 0.005 (get-in upgraded [:parameters :loss-limit-fraction-at-1x]) 1e-12))
      (is (near? 0.01 (:run-loss-limit-fraction (cycle/resolved-risk-controls document (:parameters upgraded))) 1e-12)
          "0.005 per unit of leverage at 2x")))
  (testing "a very tight limit at high leverage stays tight"
    (let [tight (-> v1-sleeve
                    (assoc-in [:parameters :run-loss-limit-fraction] 0.005)
                    (assoc-in [:parameters :leverage] 8))
          upgraded (sleeves/upgraded-sleeve (state-with tight []) tight)]
      (is (near? 0.000625 (get-in upgraded [:parameters :loss-limit-fraction-at-1x]) 1e-12) "0.5% at 8x")))
  (testing "an untouched version 1 universe excludes nothing"
    (let [plain (assoc-in v1-sleeve [:parameters :universe-coins] weekend/v1-universe-coins)]
      (is (= [] (get-in (sleeves/upgraded-sleeve (state-with plain []) plain) [:parameters :excluded-coins])))))
  (testing "a run in progress keeps the sleeve on its version"
    (let [run {:id "run-1" :sleeve-id "sleeve-old" :state :reference-taken :steps-done #{:reference} :cycle-start-ms 1}]
      (is (nil? (sleeves/upgraded-sleeve (state-with v1-sleeve [run]) v1-sleeve)))))
  (testing "a scheduled run that has done nothing does not hold the sleeve back"
    (let [run {:id "run-1" :sleeve-id "sleeve-old" :state :scheduled :steps-done #{} :cycle-start-ms 1}]
      (is (= 2 (:strategy-version (sleeves/upgraded-sleeve (state-with v1-sleeve [run]) v1-sleeve))))))
  (testing "a sleeve already on the latest version is left alone"
    (is (nil? (sleeves/upgraded-sleeve (state-with sleeve []) sleeve)))))

(def armed-sleeve
  (assoc sleeve :account {:address "" :kind :main :vault-address nil}
                :mode :paper :armed? true :created-at-ms 1))

(defn- tick-state
  [sleeve* runs]
  {:wallet {:address nil}
   :strategies {:registry {:documents (registry/registry-index (registry/shipped-documents))}
                :sleeves {(:id sleeve*) sleeve*}
                :runs (into {} (map (juxt :id identity)) runs)
                :busy #{}
                :replay {}
                :watcher {:last-tick-ms nil}
                :ui {:selected-strategy-id nil :selected-sleeve-id nil :settings-open? false
                     :parameter-drafts {} :parameter-errors {} :persisted? true :load-error nil}
                :dev {:clock-ms nil}}})

(defn- read-params
  [effects]
  (some (fn [[effect-id op params]]
          (when (and (= :effects/strategies-io effect-id) (= :read-step op)) params))
        effects))

(deftest first-read-selects-the-universe-and-measures-volume-test
  (let [params (read-params (run-actions/tick (tick-state armed-sleeve []) friday-16-00))]
    (is (= :reference (:step-id params)))
    (is (nil? (:coins params)))
    (is (= (get-in document [:universe :filter]) (:universe-filter params)))
    (is (= 250000 (get-in params [:parameters :minimum-prior-volume-usd])))
    (is (= {:from-ms 1799442000000 :to-ms 1799629200000} (:prior-volume params)))
    (is (false? (:books-only? params)))))

(deftest later-reads-use-the-frozen-universe-test
  (let [run (cycle/apply-step document armed-sleeve (cycle/new-run document armed-sleeve january-anchor :paper)
                              (:reference (steps)) {:markets markets :snapshots (reference-snapshots)} friday-16-00)
        params (read-params (run-actions/tick (tick-state armed-sleeve [run]) saturday-11-00))]
    (is (= :signal (:step-id params)))
    (is (= stock-coins (:coins params)))
    (is (not (contains? params :universe-filter)))
    (is (not (contains? params :prior-volume)))))

(deftest paper-exit-reads-only-held-books-test
  (let [run (signal-run {:sleeve* armed-sleeve})
        timed (steps)
        run (cycle/apply-step document armed-sleeve run (:entry timed) nil (:at-ms (:entry timed)))
        run (cycle/apply-step document armed-sleeve run (:hold timed) nil (:at-ms (:hold timed)))
        params (read-params (run-actions/tick (tick-state armed-sleeve [run]) (:at-ms (:exit timed))))]
    (is (= :holding (:state run)))
    (is (= :exit (:step-id params)))
    (is (true? (:books-only? params)))
    (is (= (vec (sort (keys (:positions run)))) (:coins params)))
    (is (= 12 (count (:coins params))))))

(deftest untouched-run-takes-the-sleeve-version-test
  (let [stale {:id "run-sleeve-v2-2027-W02" :sleeve-id "sleeve-v2" :strategy-id :weekend-reversal
               :strategy-version 1 :provenance :paper :state :scheduled :cycle-start-ms january-anchor
               :allocated-usd 1 :parameters (sleeves/default-parameters weekend/document-v1)
               :steps-done #{} :step-log [] :markets {} :snapshots {}}
        run (run-actions/open-or-new-run (tick-state armed-sleeve [stale]) document armed-sleeve friday-16-00)]
    (is (= "run-sleeve-v2-2027-W02" (:id run)))
    (is (= 2 (:strategy-version run)))
    (is (= 100000 (:allocated-usd run)))
    (is (= 12 (get-in run [:parameters :minimum-eligible]))))
  (testing "a run that has done a step keeps what it started with"
    (let [started {:id "run-x" :sleeve-id "sleeve-v2" :strategy-version 1 :state :reference-taken
                   :cycle-start-ms january-anchor :steps-done #{:reference} :parameters {:minimum-eligible 8}}
          run (run-actions/open-or-new-run (tick-state armed-sleeve [started]) document armed-sleeve saturday-11-00)]
      (is (= [1 8] [(:strategy-version run) (get-in run [:parameters :minimum-eligible])])))))

(deftest load-moves-stored-sleeves-to-version-2-test
  (let [state (assoc-in (tick-state armed-sleeve []) [:strategies :sleeves] {})
        state (assoc-in state [:strategies :ui :persisted?] false)
        effects (actions/apply-persisted state {:sleeves {(:id v1-sleeve) v1-sleeve} :documents {} :runs {}})
        saved (some (fn [[effect-id pairs]]
                      (when (= :effects/save-many effect-id)
                        (some (fn [[path value]] (when (= contracts/sleeves-path path) value)) pairs)))
                    effects)
        persisted (some (fn [[effect-id op params]]
                          (when (and (= :effects/strategies-io effect-id) (= :persist-sleeves op)) params))
                        effects)]
    (is (= 2 (get-in saved [(:id v1-sleeve) :strategy-version])))
    (is (= 2 (get-in persisted [:sleeves (:id v1-sleeve) :strategy-version])) "the move is written to storage")))
