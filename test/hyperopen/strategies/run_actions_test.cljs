(ns hyperopen.strategies.run-actions-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.schema.contracts.assertions :as assertions]
            [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.attention :as attention]
            [hyperopen.strategies.domain.cycle :as cycle]
            [hyperopen.strategies.fixtures :as fx]
            [hyperopen.strategies.registry :as registry]
            [hyperopen.strategies.run-actions :as run-actions]))

(def sleeve-id "sleeve-weekend-reversal-1")

(def sleeve
  {:id sleeve-id
   :strategy-id :weekend-reversal
   :strategy-version 1
   :account {:address "" :kind :main :vault-address nil}
   :mode :paper
   :armed? true
   :allocated-usd 5000
   :parameters {}
   :created-at-ms 1})

(defn base-state
  ([] (base-state {}))
  ([{:keys [persisted? sleeves runs busy clock-ms]
     :or {persisted? true sleeves {sleeve-id sleeve} runs {} busy #{} clock-ms nil}}]
   {:wallet {:address nil}
    :strategies {:registry {:documents (registry/registry-index (registry/shipped-documents))}
                 :sleeves sleeves
                 :runs runs
                 :busy busy
                 :replay {}
                 :watcher {:last-tick-ms nil}
                 :ui {:selected-strategy-id nil :selected-sleeve-id nil :settings-open? false
                      :parameter-drafts {} :parameter-errors {} :persisted? persisted? :load-error nil}
                 :dev {:clock-ms clock-ms}}}))

(defn- apply-effects
  [state effects]
  (reduce (fn [acc [effect-id & args]]
            (case effect-id
              :effects/save (assoc-in acc (first args) (second args))
              :effects/save-many (reduce (fn [a [path value]] (assoc-in a path value)) acc (first args))
              acc))
          state
          effects))

(defn- run-action [state f & args]
  (let [effects (apply f state args)]
    (assertions/assert-emitted-effects! effects {:phase :test :action f})
    {:effects effects :state (apply-effects state effects)}))

(defn- io-effects [effects]
  (filterv #(= :effects/strategies-io (first %)) effects))

(defn- dispatchable
  "Assert the vector an adapter would dispatch satisfies the action payload spec."
  [[action-id & args]]
  (assertions/assert-action-args! action-id (vec args) {:phase :test})
  true)

(def anchor (- (:friday-16-00 fx/january) (* 4 86400000) (* 16 3600000)))

(deftest tick-waits-for-the-journal-test
  (is (= [] (run-actions/tick (base-state {:persisted? false}) (:friday-16-00 fx/january)))))

(deftest tick-ignores-idle-and-busy-sleeves-test
  (testing "nothing due on a Wednesday"
    (let [{:keys [effects]} (run-action (base-state) run-actions/tick (- (:friday-16-00 fx/january) (* 2 86400000)))]
      (is (empty? (io-effects effects)))
      (is (= [:effects/save] (mapv first effects)))))
  (testing "a paused sleeve never runs"
    (let [{:keys [effects]} (run-action (base-state {:sleeves {sleeve-id (assoc sleeve :armed? false)}})
                                        run-actions/tick (:friday-16-00 fx/january))]
      (is (empty? (io-effects effects)))))
  (testing "a busy sleeve is left alone"
    (let [{:keys [effects]} (run-action (base-state {:busy #{sleeve-id}}) run-actions/tick (:friday-16-00 fx/january))]
      (is (empty? (io-effects effects))))))

(deftest tick-reads-a-live-reference-snapshot-test
  (let [{:keys [effects state]} (run-action (base-state) run-actions/tick (:friday-16-00 fx/january))
        [[_ op params]] (io-effects effects)]
    (is (= :read-step op))
    (is (= {:sleeve-id sleeve-id :step-id :reference :kind :snapshot :mode :live :dex "xyz" :depth-window-bps 10}
           (select-keys params [:sleeve-id :step-id :kind :mode :dex :depth-window-bps])))
    (is (= (:friday-16-00 fx/january) (:at-ms params)))
    (is (= anchor (:cycle-start-ms params)))
    (is (= 34 (count (:coins params))))
    (is (contains? (get-in state run-actions/busy-path) sleeve-id))
    (is (= (:friday-16-00 fx/january) (get-in state (conj run-actions/watcher-path :last-tick-ms))))
    (is (empty? (get-in state contracts/runs-path)) "the projection changes only on commit")))

(deftest tick-uses-the-dev-clock-test
  (let [{:keys [effects]} (run-action (base-state {:clock-ms (:friday-16-00 fx/january)}) run-actions/tick)
        [[_ op params]] (io-effects effects)]
    (is (= :read-step op))
    (is (= :reference (:step-id params)))))

(deftest tick-reconstructs-a-missed-snapshot-test
  (let [{:keys [effects]} (run-action (base-state) run-actions/tick (:saturday-11-00 fx/january))
        [[_ op params]] (io-effects effects)]
    (is (= :read-step op))
    (is (= [:reference :reconstruct] [(:step-id params) (:mode params)]))))

(defn- run-at
  "A run of the fixture sleeve advanced through the steps named."
  [steps]
  (let [document fx/document
        timed (into {} (map (juxt :id identity)) (cycle/timed-steps (:schedule document) anchor))
        coins (take 10 (:universe-coins fx/default-parameters))
        markets (into {} (map (fn [coin] [coin {:coin coin :dex "xyz" :sz-decimals 3 :max-leverage 10
                                                :only-isolated? false :delisted? false}])) coins)
        snapshot (fn [scale] (into {} (map-indexed (fn [i coin] [coin {:mid (* scale (+ 100 i)) :last-trade-age-ms 1
                                                                        :ask-depth-within-bps 1e9 :bid-depth-within-bps 1e9}])) coins))
        payloads {:reference {:markets markets :snapshots (snapshot 1.0)}
                  :signal {:markets markets :snapshots (into {} (map-indexed (fn [i coin] [coin {:mid (* (+ 100 i) (if (even? i) 1.01 0.99))
                                                                                                 :last-trade-age-ms 1
                                                                                                 :ask-depth-within-bps 1e9 :bid-depth-within-bps 1e9}])) coins)}
                  :exit {:markets markets :snapshots (snapshot 1.0)}}]
    (reduce (fn [run step-id]
              (let [step (get timed step-id)]
                (cycle/apply-step document sleeve run step (get payloads step-id) (:at-ms step))))
            (cycle/new-run document sleeve anchor :paper)
            steps)))

(deftest tick-commits-a-pure-step-test
  (let [run (run-at [:reference :signal])
        state (base-state {:runs {(:id run) run}})
        {:keys [effects]} (run-action state run-actions/tick (:saturday-12-00 fx/january))
        [[_ op {:keys [run step-id]}]] (io-effects effects)]
    (is (= :signal-taken (:state (get (get-in state contracts/runs-path) (:id run)))))
    (is (= [:commit-run :entry :holding] [op step-id (:state run)]))
    (is (= 10 (count (get-in run [:fills :entry]))))))

(deftest tick-never-reruns-a-finished-cycle-test
  (let [run (run-at [:reference :signal :entry :hold :exit :reconcile])
        state (base-state {:runs {(:id run) run}})
        {:keys [effects]} (run-action state run-actions/tick (+ (:sunday-20-30 fx/january) 60000))]
    (is (= :reconciled (:state run)))
    (is (empty? (io-effects effects)) "a reconciled week is not reconstructed as a new run")
    (testing "a late read for that cycle is dropped and releases the sleeve"
      (let [busy (assoc-in state run-actions/busy-path #{sleeve-id})
            {:keys [effects state]} (run-action busy run-actions/apply-read sleeve-id :reference
                                                {:cycle-start-ms anchor :markets {} :snapshots {}})]
        (is (empty? (io-effects effects)))
        (is (empty? (get-in state run-actions/busy-path)))))))

(deftest tick-skips-a-missed-entry-test
  (let [run (run-at [:reference :signal])
        state (base-state {:runs {(:id run) run}})
        {:keys [effects]} (run-action state run-actions/tick (+ (:saturday-12-00 fx/january) (* 11 60000)))
        [[_ op {:keys [run]}]] (io-effects effects)]
    (is (= :commit-run op))
    (is (= :skipped (:state run)))
    (is (re-find #"entry window was missed" (:skip-reason run)))))

(deftest tick-exits-a-held-run-after-the-week-turns-test
  (testing "an open run keeps its own week even when the schedule's week has moved on"
    (let [run (run-at [:reference :signal :entry :hold])
          state (base-state {:runs {(:id run) run}})
          {:keys [effects]} (run-action state run-actions/tick (:monday-09-00 fx/january))
          [[_ op params]] (io-effects effects)]
      (is (= :read-step op))
      (is (= [:exit :live] [(:step-id params) (:mode params)]) "the exit step resumes rather than skipping"))))

(def ^:private exit-window-end (+ (:sunday-20-00 fx/january) (* 10 60000)))

(deftest tick-holds-an-exit-past-the-resume-window-test
  (let [run (run-at [:reference :signal :entry :hold])
        state (base-state {:runs {(:id run) run}})
        late (+ exit-window-end (* 2 3600000))
        too-late (+ exit-window-end attention/resume-ttl-ms 60000)
        week-later (+ too-late (* 7 86400000))
        [[_ late-op late-params]] (io-effects (:effects (run-action state run-actions/tick late)))
        [[_ hold-op {held :run hold-step :step-id}]] (io-effects (:effects (run-action state run-actions/tick too-late)))
        held-state (base-state {:runs {(:id held) held}})
        [[_ confirm-op {confirmed :run confirm-step :step-id}]] (io-effects (:effects (run-action held-state run-actions/confirm-resume sleeve-id)))
        after (base-state {:runs {(:id confirmed) confirmed}})
        [[_ after-op after-params]] (io-effects (:effects (run-action after run-actions/tick week-later)))]
    (is (= [:read-step :exit] [late-op (:step-id late-params)]) "two hours late still resumes")
    (is (= [:commit-run :exit :holding] [hold-op hold-step (:state held)]) "past 24 hours the run holds and nothing is read")
    (is (attention/held? held))
    (is (= [:held-exit] (mapv :kind (:attention held))))
    (is (empty? (io-effects (:effects (run-action held-state run-actions/tick too-late)))) "a held run is left alone")
    (is (empty? (io-effects (:effects (run-action held-state run-actions/tick week-later)))) "a week later too")
    (is (dispatchable [:actions/strategies-confirm-resume sleeve-id]))
    (is (= [:commit-run :exit] [confirm-op confirm-step]) "confirming commits the lifted hold")
    (is (not (attention/held? confirmed)))
    (is (= #{:exit} (:confirmed-steps confirmed)))
    (is (= [:read-step :exit] [after-op (:step-id after-params)]) "the next tick reads the exit")
    (is (empty? (io-effects (:effects (run-action (base-state) run-actions/confirm-resume sleeve-id)))) "nothing to confirm without a run")))

(deftest tick-notes-a-missed-entry-for-the-mailbox-test
  (let [run (run-at [:reference :signal])
        state (base-state {:runs {(:id run) run}})
        [[_ _ {:keys [run]}]] (io-effects (:effects (run-action state run-actions/tick (+ (:saturday-12-00 fx/january) (* 11 60000)))))]
    (is (= [:missed-entry] (mapv :kind (:attention run))))
    (is (re-find #"nothing was entered" (:message (first (:attention run)))))))

(deftest a-sleeve-armed-after-the-entry-window-skips-without-a-note-test
  (let [late (+ (:saturday-12-00 fx/january) (* 11 60000))
        run (assoc (run-at [:reference :signal]) :created-at-ms late)
        [[_ op {:keys [run]}]] (io-effects (:effects (run-action (base-state {:runs {(:id run) run}}) run-actions/tick late)))]
    (is (= :commit-run op))
    (is (= :skipped (:state run)))
    (is (nil? (:attention run)) "the run was created after the window closed, so nothing was missed while away")))

(deftest confirm-resume-marks-the-sleeve-busy-test
  (let [run (-> (run-at [:reference :signal :entry :hold]) (assoc :held-step {:step-id :exit}))
        state (base-state {:runs {(:id run) run}})
        {:keys [effects]} (run-action state run-actions/confirm-resume sleeve-id)]
    (is (= #{sleeve-id} (-> effects first second first second)))
    (is (empty? (run-actions/confirm-resume (base-state {:runs {(:id run) run} :busy #{sleeve-id}}) sleeve-id)) "a second press while the commit is in flight does nothing")))

(deftest apply-read-notes-a-late-exit-test
  (let [run (run-at [:reference :signal :entry :hold])
        late (+ exit-window-end (* 3 3600000))
        coins (keys (:markets run))
        payload {:cycle-start-ms anchor
                 :markets (:markets run)
                 :snapshots (into {} (map (fn [coin] [coin {:mid 100 :last-trade-age-ms 5}])) coins)
                 :provenance :live
                 :read-at-ms late}
        state (-> (base-state {:runs {(:id run) run}}) (assoc-in run-actions/busy-path #{sleeve-id}))
        [[_ op {committed :run}]] (io-effects (:effects (run-action state run-actions/apply-read sleeve-id :exit payload)))]
    (is (= :commit-run op))
    (is (= :flat (:state committed)))
    (is (= [:late-exit] (mapv :kind (:attention committed))))
    (is (re-find #"ran 3h 0m late" (:message (first (:attention committed)))))))

(deftest apply-read-advances-and-commits-test
  (let [payload {:cycle-start-ms anchor
                 :markets {"xyz:NVDA" {:coin "xyz:NVDA" :dex "xyz" :sz-decimals 3 :max-leverage 10 :only-isolated? false :delisted? false}}
                 :snapshots {"xyz:NVDA" {:mid 100 :last-trade-age-ms 5}}
                 :provenance :live
                 :read-at-ms (:friday-16-00 fx/january)}
        state (assoc-in (base-state) run-actions/busy-path #{sleeve-id})]
    (is (dispatchable [:actions/strategies-apply-read sleeve-id :reference payload]))
    (let [{:keys [effects]} (run-action state run-actions/apply-read sleeve-id :reference payload)
          [[_ op {:keys [run step-id]}]] (io-effects effects)]
      (is (= [:commit-run :reference] [op step-id]))
      (is (= :reference-taken (:state run)))
      (is (= (cycle/run-id sleeve-id "2027-W02") (:id run)))
      (is (= #{:reference} (:steps-done run))))
    (testing "a read for a step already done only releases the sleeve"
      (let [run (run-at [:reference])
            state (-> (base-state {:runs {(:id run) run}}) (assoc-in run-actions/busy-path #{sleeve-id}))
            {:keys [effects state]} (run-action state run-actions/apply-read sleeve-id :reference payload)]
        (is (empty? (io-effects effects)))
        (is (not (contains? (get-in state run-actions/busy-path) sleeve-id)))))))

(deftest commit-and-failure-handlers-test
  (let [run (run-at [:reference])
        busy-state (assoc-in (base-state) run-actions/busy-path #{sleeve-id})]
    (testing "run-committed publishes the run and releases the sleeve"
      (is (dispatchable [:actions/strategies-run-committed run]))
      (let [{:keys [effects state]} (run-action busy-state run-actions/run-committed run)]
        (is (empty? (io-effects effects)))
        (is (= run (get-in state (conj contracts/runs-path (:id run)))))
        (is (empty? (get-in state run-actions/busy-path)))))
    (testing "read-failed releases the sleeve and marks the open run"
      (is (dispatchable [:actions/strategies-read-failed sleeve-id :signal "429"]))
      (let [state (assoc-in busy-state contracts/runs-path {(:id run) run})
            {:keys [state]} (run-action state run-actions/read-failed sleeve-id :signal "429")]
        (is (empty? (get-in state run-actions/busy-path)))
        (is (= :read-error (get-in state (conj contracts/runs-path (:id run) :runner-health))))
        (is (= "signal: 429" (get-in state (conj contracts/runs-path (:id run) :runner-note))))))
    (testing "commit-failed releases the sleeve without advancing the projection"
      (is (dispatchable [:actions/strategies-commit-failed sleeve-id "quota"]))
      (let [state (assoc-in busy-state contracts/runs-path {(:id run) run})
            {:keys [state]} (run-action state run-actions/commit-failed sleeve-id "quota")]
        (is (empty? (get-in state run-actions/busy-path)))
        (is (= :reference-taken (get-in state (conj contracts/runs-path (:id run) :state))))
        (is (= :journal-error (get-in state (conj contracts/runs-path (:id run) :runner-health))))))))

(deftest replay-handlers-test
  (testing "start-replay marks the sleeve running and asks for candles"
    (is (dispatchable [:actions/strategies-start-replay sleeve-id 8]))
    (let [{:keys [effects state]} (run-action (base-state) run-actions/start-replay sleeve-id 8)
          [[_ op params]] (io-effects effects)]
      (is (= :replay op))
      (is (= {:sleeve-id sleeve-id :weeks 8 :dex "xyz"} (select-keys params [:sleeve-id :weeks :dex])))
      (is (= 34 (count (:coins params))))
      (is (= :running (get-in state (conj run-actions/replay-path sleeve-id :status))))
      (testing "a second start while running is ignored"
        (is (= [] (run-actions/start-replay state sleeve-id 8))))))
  (testing "replayed runs are committed, then published"
    (let [run (assoc (run-at [:reference :signal :entry :hold :exit :reconcile]) :provenance :replay)
          state (base-state)]
      (is (dispatchable [:actions/strategies-apply-replay sleeve-id {:runs [run]}]))
      (let [{:keys [effects]} (run-action state run-actions/apply-replay sleeve-id {:runs [run]})
            [[_ op params]] (io-effects effects)]
        (is (= :commit-runs op))
        (is (= [run] (:runs params))))
      (is (dispatchable [:actions/strategies-runs-committed sleeve-id [run]]))
      (let [{:keys [state]} (run-action state run-actions/runs-committed sleeve-id [run])]
        (is (= run (get-in state (conj contracts/runs-path (:id run)))))
        (is (= {:status :done :count 1} (get-in state (conj run-actions/replay-path sleeve-id)))))))
  (testing "a failed replay records the message"
    (is (dispatchable [:actions/strategies-replay-failed sleeve-id "offline"]))
    (let [{:keys [state]} (run-action (base-state) run-actions/replay-failed sleeve-id "offline")]
      (is (= {:status :error :message "offline"} (get-in state (conj run-actions/replay-path sleeve-id)))))))

(deftest dev-clock-feeds-the-tick-test
  (let [{:keys [state]} (run-action (base-state) actions/set-dev-clock* true (:saturday-11-00 fx/january))
        {:keys [effects]} (run-action state run-actions/tick)]
    (is (= :reconstruct (:mode (nth (first (io-effects effects)) 2))))))
