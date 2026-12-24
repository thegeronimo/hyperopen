(ns hyperopen.strategies.live-run-actions-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.schema.contracts.assertions :as assertions]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.cycle :as cycle]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]
            [hyperopen.strategies.fixtures :as fx]
            [hyperopen.strategies.infrastructure.journal :as journal]
            [hyperopen.strategies.live-run-actions :as live-run-actions]
            [hyperopen.strategies.application.inbox-model :as inbox-model]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.registry :as registry]
            [hyperopen.strategies.run-actions :as run-actions]))

(def sleeve-id "sleeve-weekend-reversal-live")

(def sleeve
  {:id sleeve-id :strategy-id :weekend-reversal :strategy-version 1
   :account {:address "0xowner" :kind :main :vault-address nil}
   :mode :live :armed? true :allocated-usd 5000 :parameters {} :created-at-ms 1})

(def anchor (- (:friday-16-00 fx/january) (* 4 86400000) (* 16 3600000)))

(defn- base-state
  [{:keys [runs busy] :or {runs {} busy #{}}}]
  {:wallet {:address "0xowner"}
   :strategies {:registry {:documents (registry/registry-index (registry/shipped-documents))}
                :sleeves {sleeve-id sleeve}
                :runs runs :busy busy :replay {} :watcher {:last-tick-ms nil}
                :ui {:selected-strategy-id nil :selected-sleeve-id nil :settings-open? false
                     :parameter-drafts {} :parameter-errors {} :persisted? true :load-error nil}
                :dev {:clock-ms nil}}})

(defn- apply-effects [state effects]
  (reduce (fn [acc [effect-id & args]]
            (case effect-id
              :effects/save (assoc-in acc (first args) (second args))
              :effects/save-many (reduce (fn [a [path value]] (assoc-in a path value)) acc (first args))
              acc))
          state effects))

(defn- run-action [state f & args]
  (let [effects (apply f state args)]
    (assertions/assert-emitted-effects! effects {:phase :test :action f})
    {:effects effects :state (apply-effects state effects)}))

(defn- io [effects] (filterv #(= :effects/strategies-io (first %)) effects))

(defn- committed-run
  "Apply a commit-run effect as the adapter and run-committed would."
  [state effects]
  (let [[_ op {:keys [run]}] (first (io effects))]
    (is (= :commit-run op))
    (:state (run-action state run-actions/run-committed run))))

(def coins (vec (take 10 (:universe-coins fx/default-parameters))))
(def markets (into {} (map-indexed (fn [i coin] [coin {:coin coin :dex "xyz" :idx i :sz-decimals 3 :max-leverage 10
                                                       :only-isolated? false :delisted? false}])) coins))
(defn- snapshot [f]
  (into {} (map-indexed (fn [i coin] [coin {:mid (f i) :last-trade-age-ms 1 :ask-depth-within-bps 1e9 :bid-depth-within-bps 1e9}])) coins))
(def signal-books (snapshot (fn [i] (* (+ 100 i) (if (even? i) 1.01 0.99)))))

(defn- signal-taken-run []
  (let [timed (into {} (map (juxt :id identity)) (cycle/timed-steps (:schedule fx/document) anchor))]
    (-> (cycle/new-run fx/document sleeve anchor :live)
        (as-> r (cycle/apply-step fx/document sleeve r (:reference timed)
                                  {:markets markets :snapshots (snapshot (fn [i] (+ 100 i)))} (:friday-16-00 fx/january)))
        (as-> r (cycle/apply-step fx/document sleeve r (:signal timed)
                                  {:markets markets :snapshots signal-books} (:saturday-11-00 fx/january))))))

(defn- filled [intents px-of]
  (mapv (fn [{:keys [cloid size coin]}] {:cloid cloid :status :filled :filled-size size :avg-px (px-of coin) :oid 1}) intents))

(deftest live-weekend-through-the-actions-test
  (let [{:keys [saturday-12-00 sunday-20-00 sunday-20-30]} fx/january
        run (signal-taken-run)
        state (base-state {:runs {(:id run) run}})
        {:keys [effects]} (run-action state run-actions/tick saturday-12-00)
        state (committed-run state effects)
        pending (get-in state (conj contracts/runs-path (:id run)))]
    (is (= :live (:provenance pending)))
    (is (= :entry-pending (:state pending)) "a live run never paper-fills: it waits for approval")
    (testing "nothing moves while approval is pending"
      (is (empty? (io (:effects (run-action state run-actions/tick (+ saturday-12-00 1000)))))))
    (let [{:keys [effects]} (run-action state live-run-actions/approve-entry sleeve-id)
          state (committed-run state effects)
          {:keys [effects] ticked :state} (run-action state run-actions/tick (+ saturday-12-00 2000))
          [[_ op params]] (io effects)]
      (is (= :execute-entry op))
      (is (= [:entry false "xyz" 10 10] [(:kind params) (:reduce-only? params) (:dex params) (:cap-bps params) (:depth-window-bps params)]))
      (is (= {:address "0xowner" :kind :main :vault-address nil} (:account params)))
      (is (= 10 (count (:intents params))))
      (is (contains? (get-in ticked run-actions/busy-path) sleeve-id))
      (testing "a refused send releases the sleeve and says why"
        (let [{:keys [state]} (run-action ticked live-run-actions/placement-applied sleeve-id :entry
                                          {:refused :gate/off :outcomes []})]
          (is (empty? (get-in state run-actions/busy-path)))
          (is (= :send-refused (get-in state (conj contracts/runs-path (:id run) :runner-health))))
          (is (= "entry: refused (off)" (get-in state (conj contracts/runs-path (:id run) :runner-note))))))
      (let [outcomes (filled (:intents params) #(get-in signal-books [% :mid]))
            {:keys [effects]} (run-action state live-run-actions/placement-applied sleeve-id :entry
                                          {:outcomes outcomes :books signal-books :delivery :response})
            state (committed-run state effects)
            entering (get-in state (conj contracts/runs-path (:id run)))]
        (is (= :entering (:state entering)))
        (is (= 10 (count (:orders entering))))
        (let [{:keys [effects]} (run-action state run-actions/tick (+ saturday-12-00 3000))
              state (committed-run state effects)
              held (get-in state (conj contracts/runs-path (:id run)))]
          (is (= :holding (:state held)) "all children answered, so the entry finishes before the window ends")
          (let [{:keys [effects]} (run-action state run-actions/tick (+ saturday-12-00 600000))
                state (committed-run state effects)]
            (is (contains? (get-in state (conj contracts/runs-path (:id run) :steps-done)) :hold))
            (let [{:keys [effects]} (run-action state run-actions/tick sunday-20-00)
                  state (committed-run state effects)
                  {:keys [effects]} (run-action state run-actions/tick (+ sunday-20-00 1000))
                  [[_ op params]] (io effects)]
              (is (= :exit-submitted (get-in state (conj contracts/runs-path (:id run) :state))))
              (is (= :execute-exit op))
              (is (= (:id run) (get-in params [:run :id])))
              (is (= :weekend-reversal (get-in params [:document :id])))
              (let [state (apply-effects state effects)
                    run* (get-in state (conj contracts/runs-path (:id run)))
                    intents (live-cycle/exit-intents fx/document run* (:positions run*) signal-books (+ sunday-20-00 1000))
                    {:keys [effects]} (run-action state live-run-actions/exit-pass-applied sleeve-id
                                                  {:intents intents :outcomes (filled intents #(get-in signal-books [% :mid]))
                                                   :read {:positions {} :open-orders [] :books signal-books}})
                    state (committed-run state effects)]
                (is (= :flat (get-in state (conj contracts/runs-path (:id run) :state))))
                (let [{:keys [effects]} (run-action state run-actions/tick sunday-20-30)
                      [[_ op params]] (io effects)]
                  (is (= :read-fills op))
                  (is (= ["0xowner" anchor sunday-20-30] [(:address params) (:start-ms params) (:end-ms params)]))
                  (let [state (apply-effects state effects)
                        orders (vals (get-in state (conj contracts/runs-path (:id run) :orders)))
                        fills (mapv (fn [{:keys [cloid coin filled-size avg-px kind]}]
                                      {:cloid cloid :coin coin :size filled-size :px avg-px :usd (* filled-size avg-px)
                                       :closed-pnl (if (= :exit kind) 1.0 0) :fee 0.1 :time-ms sunday-20-00})
                                    orders)
                        {:keys [effects]} (run-action state live-run-actions/fills-read sleeve-id fills)
                        state (committed-run state effects)
                        final (get-in state (conj contracts/runs-path (:id run)))]
                    (is (= :reconciled (:state final)))
                    (is (= 10.0 (get-in final [:result :pnl-usd])))
                    (is (= 20 (count (get-in final [:result :venue-fills]))))
                    (is (empty? (get-in state run-actions/busy-path)))))))))))))

(deftest exit-pass-without-a-read-keeps-its-closes-test
  (let [{:keys [sunday-20-00]} fx/january
        run (-> (signal-taken-run)
                (assoc :state :exit-submitted :exit-attempt 0 :positions {(first coins) 1.0}
                       :orders {"0xe" {:cloid "0xe" :coin (first coins) :side :buy :size 1.0 :kind :entry :status :filled :filled-size 1.0}}
                       :intents {}))
        state (base-state {:runs {(:id run) run} :busy #{sleeve-id}})
        intents (live-cycle/exit-intents fx/document run (:positions run) signal-books sunday-20-00)
        {:keys [effects]} (run-action state live-run-actions/exit-pass-applied sleeve-id
                                      {:intents intents :outcomes (filled intents #(get-in signal-books [% :mid]))
                                       :read nil :read-error "info unavailable"})
        state (committed-run state effects)
        after (get-in state (conj contracts/runs-path (:id run)))]
    (is (seq intents))
    (is (= :exit-submitted (:state after)))
    (is (= (inc (count intents)) (count (:orders after))) "the sent closes are recorded next to the entry")
    (is (= 1 (:exit-attempt after)) "the next pass takes fresh cloids")
    (is (= :read-error (:runner-health after)))
    (is (re-find #"info unavailable" (:runner-note after)))
    (testing "closes that were stopped before they left need the user, also after a good read"
      (let [stopped (mapv (fn [{:keys [cloid]}] {:cloid cloid :status :not-sent :filled-size 0 :error "Timed out before sending."}) intents)
            {:keys [effects]} (run-action (base-state {:runs {(:id run) run} :busy #{sleeve-id}})
                                          live-run-actions/exit-pass-applied sleeve-id
                                          {:intents intents :outcomes stopped :delivery :not-sent :error "Timed out before sending."
                                           :read {:positions (:positions run) :open-orders [] :books signal-books}})
            after (get-in (committed-run state effects) (conj contracts/runs-path (:id run)))]
        (is (= [:send-refused "exit: Timed out before sending."] ((juxt :runner-health :runner-note) after)))
        (is (= :closes-refused (:kind (inbox-model/pending-action after))))))
    (testing "nothing sent and nothing read is a plain refusal"
      (let [{:keys [state]} (run-action (base-state {:runs {(:id run) run} :busy #{sleeve-id}})
                                        live-run-actions/exit-pass-applied sleeve-id {:refused :gate/off :intents [] :outcomes []})]
        (is (empty? (get-in state run-actions/busy-path)))
        (is (= :send-refused (get-in state (conj contracts/runs-path (:id run) :runner-health))))))))

(deftest an-exit-that-waits-for-an-answer-raises-no-alarm-test
  (let [run (assoc (signal-taken-run) :state :exit-submitted :runner-health :send-refused)
        {:keys [state effects]} (run-action (base-state {:runs {(:id run) run} :busy #{sleeve-id}})
                                            live-run-actions/exit-pass-applied sleeve-id
                                            {:refused :run/awaiting-answers :intents [] :outcomes []})
        after (get-in state (conj contracts/runs-path (:id run)))]
    (is (= [] (io effects)))
    (is (empty? (get-in state run-actions/busy-path)) "the next tick looks again")
    (is (= [:exit-submitted :ok "Some orders were sent without an answer. Waiting until it is certain what they did."]
           ((juxt :state :runner-health :runner-note) after)))
    (is (nil? (inbox-model/pending-action after)))))

(deftest unapproved-entry-skips-at-window-end-test
  (let [{:keys [saturday-12-00]} fx/january
        run (signal-taken-run)
        state (base-state {:runs {(:id run) run}})
        state (committed-run state (:effects (run-action state run-actions/tick saturday-12-00)))
        {:keys [effects]} (run-action state run-actions/tick (+ saturday-12-00 (* 11 60000)))
        state (committed-run state effects)]
    (is (= :skipped (get-in state (conj contracts/runs-path (:id run) :state))))))

(defn- flatten-ticked
  "Press Flatten on the sleeve's live run and tick once: the latched run and
  the tick's effects."
  [state at-ms]
  (let [effects (:effects (run-action state live-run-actions/flatten-sleeve sleeve-id))
        _ (is (= [:commit-run] (mapv second (io effects))) "the request is a journal commit and nothing else")
        _ (is (true? (get-in (first (io effects)) [2 :press?])) "marked as a press so the journal re-arms an exhausted request")
        state (committed-run state effects)
        {:keys [effects] ticked :state} (run-action state run-actions/tick at-ms)]
    {:state ticked :effects effects :run (sleeves/current-run state sleeve-id)}))

(deftest flatten-test
  (let [{:keys [saturday-12-00]} fx/january
        run (signal-taken-run)
        state (assoc-in (base-state {:runs {(:id run) run}}) contracts/dev-clock-path saturday-12-00)
        {:keys [effects] :as pressed} (flatten-ticked state saturday-12-00)
        [[_ op params]] (io effects)]
    (is (true? (:flatten-requested? (:run pressed))) "the request is journaled before anything is sent")
    (is (number? (:flatten-requested-at-ms (:run pressed))))
    (is (= :flatten op))
    (is (= 50 (:cap-bps params)))
    (is (= (:id run) (get-in params [:run :id])))
    (let [state (:state pressed)
          {:keys [effects]} (run-action state live-run-actions/flattened sleeve-id
                                        {:intents [] :outcomes [] :read {:positions {} :open-orders []}})
          state (committed-run state effects)]
      (is (= :aborted (get-in state (conj contracts/runs-path (:id run) :state))))
      (is (empty? (get-in state run-actions/busy-path))))
    (testing "a refused flatten counts a pass, leaves the run as it was and still sends no entries"
      (let [busy (:state pressed)
            {:keys [effects]} (run-action busy live-run-actions/flattened sleeve-id {:refused :signer/agent-not-ready :intents [] :outcomes []})
            state (committed-run busy effects)]
        (is (empty? (get-in state run-actions/busy-path)))
        (is (= :signal-taken (get-in state (conj contracts/runs-path (:id run) :state))))
        (is (= 1 (get-in state (conj contracts/runs-path (:id run) :flatten-passes))))
        (is (= "flatten: refused (agent-not-ready)" (get-in state (conj contracts/runs-path (:id run) :runner-note))))
        (let [approved (assoc (get-in state (conj contracts/runs-path (:id run))) :state :entry-approved)
              state (assoc-in state (conj contracts/runs-path (:id run)) approved)
              {:keys [effects]} (run-action state run-actions/tick (+ saturday-12-00 1000))]
          (is (= [:flatten] (mapv second (io effects))) "the next tick flattens again rather than entering"))))
    (testing "a residual keeps the run open and the next tick sends another pass, armed or not"
      (let [busy (:state pressed)
            {:keys [effects]} (run-action busy live-run-actions/flattened sleeve-id
                                          {:intents [] :outcomes [] :read {:positions {(first coins) 1.0} :open-orders []}})
            state (committed-run busy effects)
            open (get-in state (conj contracts/runs-path (:id run)))]
        (is (= :signal-taken (:state open)))
        (is (true? (:flatten-requested? open)))
        (let [{:keys [effects]} (run-action (assoc-in state [:strategies :sleeves sleeve-id :armed?] false) run-actions/tick (+ saturday-12-00 5000))
              [[_ op params]] (io effects)]
          (is (= :flatten op))
          (is (= (:id run) (get-in params [:run :id]))))
        (testing "after the pass limit the passes stop but the entry latch holds"
          (let [spent (assoc open :flatten-passes (dec live-cycle/flatten-pass-limit) :state :entry-approved)
                state (assoc-in state (conj contracts/runs-path (:id run)) spent)
                {:keys [effects]} (run-action (assoc-in state run-actions/busy-path #{sleeve-id}) live-run-actions/flattened sleeve-id
                                              {:intents [] :outcomes [] :read {:positions {(first coins) 1.0} :open-orders []}})
                state (committed-run state effects)
                done (get-in state (conj contracts/runs-path (:id run)))]
            (is (false? (:flatten-requested? done)))
            (is (not-any? #(contains? #{:execute-entry :flatten} (second %))
                          (io (:effects (run-action state run-actions/tick (+ saturday-12-00 6000)))))
                "no automatic pass and no entry child")))))
    (testing "a paper run is aborted without the executor"
      (let [paper (assoc run :provenance :paper)
            state (base-state {:runs {(:id paper) paper}})
            {:keys [effects]} (run-action state live-run-actions/flatten-sleeve sleeve-id)]
        (is (= :commit-run (second (first (io effects)))))
        (is (= :aborted (get-in (first (io effects)) [2 :run :state])))))
    (is (= [] (live-run-actions/flatten-sleeve (base-state {}) sleeve-id)) "nothing to flatten without a run")
    (is (= [] (live-run-actions/flatten-sleeve (base-state {:runs {(:id run) (assoc run :state :flat)}}) sleeve-id))
        "a flat run only needs its reconcile")
    (is (= [] (live-run-actions/flatten-sleeve (base-state {:runs {(:id run) (:run pressed)}}) sleeve-id))
        "pressing again while passes are pending changes nothing")))

(deftest a-flatten-pressed-on-a-behind-copy-still-flattens-test
  (let [{:keys [saturday-12-00]} fx/january
        run (signal-taken-run)
        ahead (assoc run :state :entry-pending :revision 3)
        behind (live-cycle/request-flatten (assoc run :revision 2) saturday-12-00)
        [_ run-row] (journal/run-row ahead 1)
        [_ request] (journal/flatten-request-row (:id run) saturday-12-00)
        journaled (journal/journaled-run [run-row request] (:id run))
        result (live-cycle/reconcile-commit journaled behind saturday-12-00)
        shown (or (:run result) journaled)
        state (base-state {:runs {(:id run) shown}})
        {:keys [effects]} (run-action state run-actions/tick (+ saturday-12-00 1000))]
    (is (= :run/stale (:refused result)) "the behind copy is refused and the tab takes the journal's run")
    (is (= :entry-pending (:state shown)))
    (is (true? (:flatten-requested? shown)))
    (is (= [:flatten] (mapv second (io effects))) "the next tick flattens rather than waiting for approval")
    (testing "a press after an exhausted request starts the passes again"
      (let [spent (assoc (live-cycle/request-flatten ahead 1) :flatten-requested? false :flatten-passes 5)
            again (live-cycle/request-flatten (assoc spent :flatten-requested? false) 9)
            {:keys [run]} (live-cycle/reconcile-commit spent again 9 true)]
        (is (= 0 (:flatten-passes run)))
        (is (true? (:flatten-requested? run)))))))

(deftest trims-are-sent-by-the-tick-test
  (let [{:keys [saturday-12-00]} fx/january
        run (signal-taken-run)
        state (base-state {:runs {(:id run) run}})
        state (committed-run state (:effects (run-action state run-actions/tick saturday-12-00)))
        state (committed-run state (:effects (run-action state live-run-actions/approve-entry sleeve-id)))
        {:keys [effects]} (run-action state run-actions/tick (+ saturday-12-00 2000))
        [[_ _ params]] (io effects)
        state (apply-effects state effects)
        outcomes (mapv (fn [{:keys [cloid size coin side]}]
                         (if (= :buy side)
                           {:cloid cloid :status :filled :filled-size size :avg-px (get-in signal-books [coin :mid]) :oid 1}
                           {:cloid cloid :status :rejected :filled-size 0 :error "Post only"}))
                       (:intents params))
        state (committed-run state (:effects (run-action state live-run-actions/placement-applied sleeve-id :entry
                                                         {:outcomes outcomes :books signal-books :delivery :response})))
        after-window (+ (get-in state (conj contracts/runs-path (:id run) :entry-window-end-ms)) 1)
        state (committed-run state (:effects (run-action state run-actions/tick after-window)))
        trimming (get-in state (conj contracts/runs-path (:id run)))
        {:keys [effects]} (run-action state run-actions/tick (+ after-window 1000))
        [[_ op trim-params]] (io effects)]
    (is (seq (get-in trimming [:intents :trim])) "only the longs filled, so trims were built")
    (is (= :execute-entry op))
    (is (= :trim (:kind trim-params)))
    (is (true? (:reduce-only? trim-params)))
    (is (= (count (get-in trimming [:intents :trim])) (count (:intents trim-params))))
    (testing "past the trim deadline nothing is sent and the basket is held"
      (let [late (+ after-window live-cycle/trim-deadline-ms 2000)
            {:keys [effects]} (run-action state run-actions/tick late)
            state (committed-run state effects)]
        (is (= :holding (get-in state (conj contracts/runs-path (:id run) :state))))))))

(deftest a-run-without-an-entry-order-is-ended-by-the-actions-test
  (let [{:keys [saturday-12-00 sunday-20-00]} fx/january
        run (signal-taken-run)
        step (fn [id] (some #(when (= id (:id %)) %) (cycle/timed-steps (:schedule fx/document) anchor)))
        pending (live-cycle/begin-entry fx/document sleeve run (step :entry) saturday-12-00)
        state-of (fn [run] (base-state {:runs {(:id run) run}}))
        ended? (fn [effects step-id]
                 (let [[[_ op params]] (io effects)]
                   (= [:commit-run step-id :skipped] [op (:step-id params) (get-in params [:run :state])])))]
    (testing "the approval is marked, so that the adapter can refuse it"
      (let [[[_ op params]] (io (:effects (run-action (state-of pending) live-run-actions/approve-entry sleeve-id)))]
        (is (= [:commit-run true :entry-approved] [op (:approval? params) (get-in params [:run :state])]))))
    (let [held (-> pending (live-cycle/approve-entry saturday-12-00) (assoc :state :holding) (update :steps-done conj :entry :hold))
          closing (live-cycle/begin-exit held (step :exit) sunday-20-00)]
      (testing "the tick ends it instead of closing"
        (doseq [run [held closing (assoc held :held-step {:step-id :exit :since-ms 1 :overdue-ms 1})]]
          (is (ended? (:effects (run-action (state-of run) run-actions/tick (+ sunday-20-00 1000))) :exit))))
      (testing "a pass the journal refused for that reason ends it too"
        (is (ended? (:effects (run-action (state-of closing) live-run-actions/exit-pass-applied sleeve-id
                                          {:delivery :not-sent :refused :run/nothing-entered :intents [] :outcomes []}))
                    :exit)))
      (testing "with attempts that cannot be read the closing pass runs"
        (is (= :execute-exit (second (first (io (:effects (run-action (state-of (assoc closing :unreadable-attempts 1))
                                                                      run-actions/tick (+ sunday-20-00 1000))))))))))))
