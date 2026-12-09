(ns hyperopen.strategies.domain.cycle-test
  (:require [cljs.spec.alpha :as s]
            [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.cycle :as cycle]
            [hyperopen.strategies.fixtures :as fx]))

(def coins ["xyz:A" "xyz:B" "xyz:C" "xyz:D"])

(def sleeve
  {:id "sleeve-1"
   :strategy-id :weekend-reversal
   :strategy-version 1
   :account {:address "" :kind :main :vault-address nil}
   :mode :paper
   :armed? true
   :allocated-usd 100000
   :parameters (assoc fx/worked-example-parameters :margin-ceiling-fraction 1 :assumed-cost-bps 4)
   :created-at-ms 1})

(def markets
  (into {} (map (fn [coin] [coin {:coin coin :dex "xyz" :sz-decimals 3 :max-leverage 10
                                  :only-isolated? false :delisted? false}])) coins))

(defn- snapshots [mids]
  (into {} (map (fn [[coin mid]] [coin {:mid mid :bid (- mid 0.01) :ask (+ mid 0.01)
                                        :ask-depth-within-bps 1000000 :bid-depth-within-bps 1000000
                                        :last-trade-age-ms 1000}])) mids))

(def reference-mids (zipmap coins [100.0 100.0 100.0 100.0]))
(def signal-mids (zipmap coins [102.0 100.5 99.5 98.0]))
(def exit-mids (zipmap coins [101.0 100.5 100.0 99.0]))

(def anchor (- (:friday-16-00 fx/january) (* 4 86400000) (* 16 3600000)))

(defn- step [id] {:id id})

(deftest new-run-is-deterministic-and-valid-test
  (let [run (cycle/new-run fx/document sleeve anchor :paper)]
    (is (= "run-sleeve-1-2027-W02" (:id run)))
    (is (= "run-sleeve-1-2027-W02" (:id (cycle/new-run fx/document sleeve anchor :live))))
    (is (= "replay-sleeve-1-2027-W02" (:id (cycle/new-run fx/document sleeve anchor :replay)))
        "a replay never shares the week's paper or live run id")
    (is (= :scheduled (:state run)))
    (is (= anchor (:cycle-start-ms run)))
    (is (s/valid? ::contracts/run run) (s/explain-str ::contracts/run run))
    (is (= 4 (get-in run [:parameters :minimum-eligible])))))

(deftest due-step-walks-the-schedule-test
  (let [run (cycle/new-run fx/document sleeve anchor :paper)
        {:keys [friday-16-00 saturday-11-00 saturday-12-00 sunday-20-00]} fx/january]
    (is (nil? (cycle/due-step fx/document run (- friday-16-00 1))))
    (is (= [:live :reference] ((juxt :status (comp :id :step)) (cycle/due-step fx/document run friday-16-00))))
    (is (= [:missed :reference] ((juxt :status (comp :id :step)) (cycle/due-step fx/document run saturday-11-00))))
    (testing "once reference is done the signal step is next"
      (let [run* (update run :steps-done conj :reference)]
        (is (= [:live :signal] ((juxt :status (comp :id :step)) (cycle/due-step fx/document run* saturday-11-00))))
        (is (= [:missed :signal] ((juxt :status (comp :id :step)) (cycle/due-step fx/document run* saturday-12-00))))))
    (testing "the exit step is due Sunday 20:00 and missed after its window"
      (let [run* (update run :steps-done into [:reference :signal :entry :hold])]
        (is (= [:live :exit] ((juxt :status (comp :id :step)) (cycle/due-step fx/document run* sunday-20-00))))
        (is (= [:missed :exit] ((juxt :status (comp :id :step)) (cycle/due-step fx/document run* (+ sunday-20-00 (* 11 60000))))))))))

(deftest missed-resolution-test
  (is (= :reconstruct (cycle/missed-resolution {:kind :snapshot :missed :reconstruct})))
  (is (= :skip (cycle/missed-resolution {:kind :enter :missed :skip-run})))
  (is (= :resume (cycle/missed-resolution {:kind :exit :missed :skip-run})))
  (is (= :resume (cycle/missed-resolution {:kind :hold :missed :resume}))))

(defn- run-weekend []
  (let [{:keys [friday-16-00 saturday-11-00 saturday-12-00 sunday-20-00 sunday-20-30]} fx/january
        steps (into {} (map (juxt :id identity)) (cycle/timed-steps (:schedule fx/document) anchor))
        run (cycle/new-run fx/document sleeve anchor :paper)
        run (cycle/apply-step fx/document sleeve run (:reference steps)
                              {:markets markets :snapshots (snapshots reference-mids) :provenance :live}
                              friday-16-00)
        after-reference run
        run (cycle/apply-step fx/document sleeve run (:signal steps)
                              {:markets markets :snapshots (snapshots signal-mids) :provenance :live}
                              saturday-11-00)
        after-signal run
        run (cycle/apply-step fx/document sleeve run (:entry steps) nil saturday-12-00)
        after-entry run
        run (cycle/apply-step fx/document sleeve run (:hold steps) nil (+ saturday-12-00 600000))
        run (cycle/apply-step fx/document sleeve run (:exit steps)
                              {:markets markets :snapshots (snapshots exit-mids) :provenance :live}
                              sunday-20-00)
        after-exit run
        run (cycle/apply-step fx/document sleeve run (:reconcile steps) nil sunday-20-30)]
    {:after-reference after-reference :after-signal after-signal :after-entry after-entry
     :after-exit after-exit :final run}))

(defn- near? [expected actual tolerance]
  (and (number? actual) (< (js/Math.abs (- expected actual)) tolerance)))

(deftest paper-weekend-test
  (let [{:keys [after-reference after-signal after-entry after-exit final]} (run-weekend)]
    (testing "states advance through the forward order"
      (is (= :reference-taken (:state after-reference)))
      (is (= :signal-taken (:state after-signal)))
      (is (= :holding (:state after-entry)))
      (is (= :flat (:state after-exit)))
      (is (= :reconciled (:state final))))
    (testing "the signal table carries the worked example's targets"
      (let [by-coin (into {} (map (juxt :coin identity)) (:signal-table after-signal))]
        (is (= 4 (count by-coin)))
        (is (every? :eligible? (vals by-coin)))
        (is (near? -39813 (get-in by-coin ["xyz:A" :target-usd]) 1))
        (is (near? 40189 (get-in by-coin ["xyz:D" :target-usd]) 1))
        (is (near? 198.03 (get-in by-coin ["xyz:A" :own-move-bps]) 0.01))
        (is (near? (/ (get-in by-coin ["xyz:A" :target-usd]) 102.0) (get-in by-coin ["xyz:A" :size]) 0.001)
            "size is the target at the signal mid, rounded toward zero at 3 decimals")
        (is (= (get-in by-coin ["xyz:A" :size]) (get-in by-coin ["xyz:A" :executable-size])))
        (is (near? 100000 (:gross-usd after-signal) 1))))
    (testing "paper entry fills every intent at the signal mid"
      (is (= 4 (count (get-in after-entry [:fills :entry]))))
      (is (near? -390.33 (get-in after-entry [:positions "xyz:A"]) 0.01))
      (is (= 102.0 (get-in after-entry [:entry-px "xyz:A"]))))
    (testing "paper exit closes every position"
      (is (every? zero? (vals (:positions after-exit))))
      (is (empty? (:unpriced after-exit)))
      (is (every? :reduce-only? (get-in after-exit [:intents :exit]))))
    (testing "the result nets the assumed cost"
      (let [{:keys [pnl-usd gross-notional-usd cost-bps net-return-bps gross-return-bps]} (:result final)
            positions (:positions after-entry)
            expected-pnl (reduce + 0 (map (fn [coin] (* (get positions coin) (- (get exit-mids coin) (get signal-mids coin)))) coins))]
        (is (near? expected-pnl pnl-usd 0.5))
        (is (near? 100000 gross-notional-usd 100))
        (is (near? 4 cost-bps 0.01))
        (is (near? (- gross-return-bps cost-bps) net-return-bps 1e-9))
        (is (= 6 (count (:steps-done final))))
        (is (s/valid? ::contracts/run final) (s/explain-str ::contracts/run final))))))

(deftest too-few-eligible-skips-the-run-test
  (let [{:keys [friday-16-00 saturday-11-00]} fx/january
        steps (into {} (map (juxt :id identity)) (cycle/timed-steps (:schedule fx/document) anchor))
        run (cycle/new-run fx/document sleeve anchor :paper)
        run (cycle/apply-step fx/document sleeve run (:reference steps)
                              {:markets markets :snapshots (snapshots (dissoc reference-mids "xyz:D"))}
                              friday-16-00)
        run (cycle/apply-step fx/document sleeve run (:signal steps)
                              {:markets markets :snapshots (snapshots signal-mids)}
                              saturday-11-00)]
    (is (= :skipped (:state run)))
    (is (re-find #"Only 3 of the required 4" (:skip-reason run)))
    (is (= :has-reference-price (:exclusion-reason (first (filter #(= "xyz:D" (:coin %)) (:signal-table run))))))))

(deftest margin-ceiling-scales-targets-test
  (let [{:keys [friday-16-00 saturday-11-00]} fx/january
        steps (into {} (map (juxt :id identity)) (cycle/timed-steps (:schedule fx/document) anchor))
        tight (assoc-in sleeve [:parameters :margin-ceiling-fraction] 0.05)
        run (cycle/new-run fx/document tight anchor :paper)
        run (cycle/apply-step fx/document tight run (:reference steps)
                              {:markets markets :snapshots (snapshots reference-mids)} friday-16-00)
        run (cycle/apply-step fx/document tight run (:signal steps)
                              {:markets markets :snapshots (snapshots signal-mids)} saturday-11-00)
        by-coin (into {} (map (juxt :coin identity)) (:signal-table run))]
    (is (true? (get-in run [:signal :margin-scaled?])))
    (is (near? 0.5 (get-in run [:signal :margin-factor]) 1e-9)
        "margin is each notional over the market's max leverage (10): $10,000 on $100,000 gross, capped at 5% of equity")
    (is (near? (* 0.5 -39813) (get-in by-coin ["xyz:A" :target-usd]) 1))
    (is (near? 5000 (:projected-margin-usd run) 1))))
