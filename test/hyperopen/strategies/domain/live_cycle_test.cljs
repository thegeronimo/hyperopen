(ns hyperopen.strategies.domain.live-cycle-test
  (:require [cljs.spec.alpha :as s]
            [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.cycle :as cycle]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]
            [hyperopen.strategies.domain.unentered :as unentered]
            [hyperopen.strategies.fixtures :as fx]))

(def coins ["xyz:A" "xyz:B" "xyz:C" "xyz:D"])

(def sleeve
  {:id "sleeve-1" :strategy-id :weekend-reversal :strategy-version 1
   :account {:address "0xowner" :kind :main :vault-address nil}
   :mode :live :armed? true :allocated-usd 100000
   :parameters (assoc fx/worked-example-parameters :margin-ceiling-fraction 1 :assumed-cost-bps 4)
   :created-at-ms 1})

(def markets
  (into {} (map-indexed (fn [i coin] [coin {:coin coin :dex "xyz" :idx i :sz-decimals 3 :max-leverage 10
                                            :only-isolated? false :delisted? false}])) coins))

(defn- snapshots [mids]
  (into {} (map (fn [[coin mid]] [coin {:mid mid :bid (- mid 0.01) :ask (+ mid 0.01)
                                        :ask-depth-within-bps 1000000 :bid-depth-within-bps 1000000
                                        :last-trade-age-ms 1000}])) mids))

(def reference-mids (zipmap coins [100.0 100.0 100.0 100.0]))
(def signal-mids (zipmap coins [102.0 100.5 99.5 98.0]))
(def exit-mids (zipmap coins [101.0 100.5 100.0 99.0]))

(def anchor (- (:friday-16-00 fx/january) (* 4 86400000) (* 16 3600000)))
(def steps (into {} (map (juxt :id identity)) (cycle/timed-steps (:schedule fx/document) anchor)))

(defn- signal-taken-run []
  (let [{:keys [friday-16-00 saturday-11-00]} fx/january]
    (-> (cycle/new-run fx/document sleeve anchor :live)
        (as-> run (cycle/apply-step fx/document sleeve run (:reference steps)
                                    {:markets markets :snapshots (snapshots reference-mids) :provenance :live}
                                    friday-16-00))
        (as-> run (cycle/apply-step fx/document sleeve run (:signal steps)
                                    {:markets markets :snapshots (snapshots signal-mids) :provenance :live}
                                    saturday-11-00)))))

(defn- filled-outcomes [intents at-ms]
  (mapv (fn [{:keys [cloid size coin]}]
          {:cloid cloid :status :filled :filled-size size :avg-px (get signal-mids coin)
           :oid (str "1" cloid) :mid-at-send (get signal-mids coin) :sent-at-ms at-ms})
        intents))

(deftest live-entry-waits-for-approval-then-fills-test
  (let [{:keys [saturday-12-00]} fx/january
        run (signal-taken-run)
        pending (live-cycle/begin-entry fx/document sleeve run (:entry steps) saturday-12-00)]
    (is (= :entry-pending (:state pending)))
    (is (= 4 (count (get-in pending [:intents :entry]))))
    (is (= 4 (count (get-in pending [:paper-basket :fills]))) "the paper basket is kept for the report")
    (is (not (contains? (:steps-done pending) :entry)) "the entry step stays open until held")
    (testing "nothing is due before approval"
      (is (empty? (live-cycle/due-intents pending :entry saturday-12-00))))
    (testing "the window closing without approval skips the run"
      (is (= :skipped (:state (live-cycle/expire-unapproved pending (:entry steps) (+ saturday-12-00 (* 11 60000)))))))
    (let [approved (live-cycle/approve-entry pending (+ saturday-12-00 1000))
          due (live-cycle/due-intents approved :entry (+ saturday-12-00 1000))]
      (is (= :entry-approved (:state approved)))
      (is (= 4 (count due)) "single-child intents are all due at once")
      (let [entering (live-cycle/apply-placement approved :entry (filled-outcomes due (+ saturday-12-00 2000)) (+ saturday-12-00 2000))]
        (is (= :entering (:state entering)))
        (is (= 4 (count (:orders entering))))
        (is (every? #(= :filled (:status %)) (vals (:orders entering))))
        (is (< (get-in entering [:positions "xyz:A"]) 0) "A is sold short")
        (is (live-cycle/entry-complete? entering (+ saturday-12-00 2000)))
        (let [held (live-cycle/finish-entry fx/document entering (:entry steps) (snapshots signal-mids) (+ saturday-12-00 3000))]
          (is (= :holding (:state held)))
          (is (contains? (:steps-done held) :entry))
          (is (= [] (get-in held [:intents :trim])) "a balanced basket needs no trim")
          (is (s/valid? ::contracts/run held) (s/explain-str ::contracts/run held)))))))

(deftest an-approval-fixes-the-account-of-the-run-test
  (let [{:keys [saturday-12-00]} fx/january
        account {:address "0xowner" :kind :main :vault-address nil}
        pending (live-cycle/begin-entry fx/document sleeve (signal-taken-run) (:entry steps) saturday-12-00)
        approved (live-cycle/approve-entry pending (+ saturday-12-00 1000) (assoc account :label "Main account"))]
    (is (nil? (:account pending)) "a basket that waits follows the account of the sleeve")
    (is (= account (:account approved)))
    (is (= approved (live-cycle/approve-entry approved (+ saturday-12-00 2000) (assoc account :address "0xother")))
        "an approved run keeps its account")))

(deftest live-entry-trims-an-imbalanced-fill-test
  (let [{:keys [saturday-12-00]} fx/january
        run (signal-taken-run)
        approved (-> (live-cycle/begin-entry fx/document sleeve run (:entry steps) saturday-12-00)
                     (live-cycle/approve-entry saturday-12-00))
        intents (get-in approved [:intents :entry])
        outcomes (mapv (fn [{:keys [cloid size coin side]}]
                         (if (= :buy side)
                           {:cloid cloid :status :filled :filled-size size :avg-px (get signal-mids coin)}
                           {:cloid cloid :status :rejected :filled-size 0 :error "Post only"}))
                       intents)
        entering (live-cycle/apply-placement approved :entry outcomes saturday-12-00)
        trimming (live-cycle/finish-entry fx/document entering (:entry steps) (snapshots signal-mids) (+ saturday-12-00 600000))]
    (is (= :entering (:state trimming)))
    (is (seq (get-in trimming [:intents :trim])) "only longs filled, so the longs are trimmed")
    (is (every? :reduce-only? (get-in trimming [:intents :trim])))
    (is (every? #(= :sell (:side %)) (get-in trimming [:intents :trim])))
    (let [trim-outcomes (mapv (fn [{:keys [cloid size coin]}] {:cloid cloid :status :filled :filled-size size :avg-px (get signal-mids coin)})
                              (get-in trimming [:intents :trim]))
          held (as-> trimming r
                 (live-cycle/apply-placement r :trim trim-outcomes (+ saturday-12-00 601000))
                 (live-cycle/finish-entry fx/document r (:entry steps) (snapshots signal-mids) (+ saturday-12-00 602000)))]
      (is (= :holding (:state held))))))

(deftest a-position-opened-by-two-orders-is-trimmed-once-test
  (let [{:keys [saturday-12-00]} fx/january
        approved (-> (live-cycle/begin-entry fx/document sleeve (signal-taken-run) (:entry steps) saturday-12-00)
                     (live-cycle/approve-entry saturday-12-00))
        halves (fn [intent]
                 (let [half (update intent :size / 2)]
                   [half (assoc half :child-index 1 :cloid (str (:cloid intent) "b"))]))
        trims (fn [run]
                (let [outcomes (mapv #(if (= :buy (:side %))
                                        {:cloid (:cloid %) :status :filled :filled-size (:size %) :avg-px (get signal-mids (:coin %))}
                                        {:cloid (:cloid %) :status :rejected :filled-size 0})
                                     (get-in run [:intents :entry]))]
                  (-> (live-cycle/apply-placement run :entry outcomes saturday-12-00)
                      (as-> r (live-cycle/finish-entry fx/document r (:entry steps) (snapshots signal-mids) (+ saturday-12-00 600000)))
                      (get-in [:intents :trim]))))
        whole (trims approved)]
    (is (seq whole))
    (is (= (sort-by :cloid whole)
           (sort-by :cloid (trims (update-in approved [:intents :entry] #(into [] (mapcat halves) %))))))))

(defn- holding-run []
  (let [{:keys [saturday-12-00]} fx/january
        run (signal-taken-run)
        approved (-> (live-cycle/begin-entry fx/document sleeve run (:entry steps) saturday-12-00)
                     (live-cycle/approve-entry saturday-12-00))
        due (live-cycle/due-intents approved :entry saturday-12-00)]
    (as-> approved r
      (live-cycle/apply-placement r :entry (filled-outcomes due saturday-12-00) saturday-12-00)
      (live-cycle/finish-entry fx/document r (:entry steps) (snapshots signal-mids) (+ saturday-12-00 1000))
      (cycle/apply-step fx/document sleeve r (:hold steps) nil (+ saturday-12-00 600000)))))

(deftest live-exit-closes-from-venue-positions-until-flat-test
  (let [{:keys [sunday-20-00]} fx/january
        run (holding-run)
        submitted (live-cycle/begin-exit run (:exit steps) sunday-20-00)
        venue-positions (:positions run)
        intents (live-cycle/exit-intents fx/document submitted venue-positions (snapshots exit-mids) sunday-20-00)]
    (is (= :exit-submitted (:state submitted)))
    (is (= 4 (count intents)))
    (is (every? :reduce-only? intents))
    (is (every? (fn [{:keys [coin side]}] (= side (if (pos? (get venue-positions coin)) :sell :buy))) intents))
    (testing "a residual keeps the run submitted and widens the next cap"
      (let [partial (-> submitted
                        (assoc-in [:intents :exit] intents)
                        (live-cycle/apply-placement :exit (filled-outcomes (take 3 intents) sunday-20-00) sunday-20-00)
                        (live-cycle/apply-exit-read (:exit steps) {:positions {"xyz:D" 400.0} :open-orders [] :books (snapshots exit-mids)} (+ sunday-20-00 20000)))]
        (is (= :exit-submitted (:state partial)))
        (is (= 1 (:exit-attempt partial)))
        (is (> (count (live-cycle/exit-intents fx/document partial {"xyz:D" 400.0} (snapshots exit-mids) sunday-20-00)) 0))))
    (testing "a fresh read with nothing held and nothing working is flat"
      (let [flat (-> submitted
                     (assoc-in [:intents :exit] intents)
                     (live-cycle/apply-placement :exit (filled-outcomes intents sunday-20-00) sunday-20-00)
                     (live-cycle/apply-exit-read (:exit steps) {:positions {} :open-orders [] :books (snapshots exit-mids)} (+ sunday-20-00 20000)))]
        (is (= :flat (:state flat)))
        (is (contains? (:steps-done flat) :exit))
        (is (= (get exit-mids "xyz:A") (get-in flat [:paper-exit-px "xyz:A"])))
        (testing "a working order of the run alone keeps it open, one of the user does not"
          (let [read-with (fn [open-order]
                            (:state (live-cycle/apply-exit-read (assoc flat :state :exit-submitted) (:exit steps)
                                                                {:positions {} :open-orders [open-order]} sunday-20-00)))]
            (is (= :exit-submitted (read-with {:coin "xyz:A" :cloid (:cloid (first intents))})))
            (is (= :exit-submitted (read-with {:coin "xyz:A" :oid (str "1" (:cloid (first intents)))})))
            (is (= :flat (read-with {:coin "xyz:A" :oid 7})))))
        (testing "reconcile prices the result from the venue's fills"
          (let [orders (vals (:orders flat))
                fills (mapv (fn [{:keys [cloid coin filled-size avg-px kind]}]
                              {:cloid cloid :coin coin :size filled-size :px avg-px :usd (* filled-size avg-px)
                               :closed-pnl (if (= :exit kind) 10.0 0) :fee 0.5 :time-ms (if (= :exit kind) sunday-20-00 0)})
                            orders)
                done (live-cycle/apply-reconcile flat (:reconcile steps) fills (:at-ms (:exit steps)) (+ sunday-20-00 1800000))
                result (:result done)]
            (is (= :reconciled (:state done)))
            (is (= 40.0 (:pnl-usd result)))
            (is (= 4.0 (:fees-usd result)))
            (is (= 36.0 (:result-usd result)))
            (is (= 8 (count (:venue-fills result))))
            (is (= :before-handover (:oracle-session (first (filter #(pos? (:closed-pnl %)) (:venue-fills result))))))
            (is (number? (get-in result [:paper :pnl-usd])))
            (is (s/valid? ::contracts/run done) (s/explain-str ::contracts/run done))))))))

(deftest entry-children-stop-at-the-window-and-trims-have-a-deadline-test
  (let [{:keys [saturday-12-00]} fx/january
        run (signal-taken-run)
        approved (-> (live-cycle/begin-entry fx/document sleeve run (:entry steps) saturday-12-00)
                     (live-cycle/approve-entry saturday-12-00))
        after-window (+ (:entry-window-end-ms approved) 1)]
    (is (= 4 (count (live-cycle/due-intents approved :entry saturday-12-00))))
    (is (empty? (live-cycle/due-intents approved :entry after-window)) "no entry child is sent once the window has closed")
    (is (live-cycle/entry-complete? approved after-window))
    (is (empty? (live-cycle/due-intents (live-cycle/request-flatten approved saturday-12-00) :entry saturday-12-00))
        "a requested flatten stops every entry send")
    (is (empty? (live-cycle/due-intents (assoc (live-cycle/request-flatten approved saturday-12-00) :flatten-requested? false)
                                        :entry saturday-12-00))
        "the latch outlives the automatic passes")
    (testing "an unsent trim is dropped after its deadline and the basket is held as filled"
      (let [intents (get-in approved [:intents :entry])
            outcomes (mapv (fn [{:keys [cloid size coin side]}]
                             (if (= :buy side)
                               {:cloid cloid :status :filled :filled-size size :avg-px (get signal-mids coin)}
                               {:cloid cloid :status :rejected :filled-size 0 :error "Post only"}))
                           intents)
            entering (live-cycle/apply-placement approved :entry outcomes saturday-12-00)
            trimming (live-cycle/finish-entry fx/document entering (:entry steps) (snapshots signal-mids) after-window)
            trims (get-in trimming [:intents :trim])
            deadline (+ (:scheduled-at-ms (first trims)) live-cycle/trim-deadline-ms)]
        (is (seq trims))
        (is (= after-window (:scheduled-at-ms (first trims))) "trims are scheduled at the instant they were built")
        (is (seq (live-cycle/due-intents trimming :trim deadline)))
        (is (empty? (live-cycle/due-intents trimming :trim (inc deadline))))
        (is (= trimming (live-cycle/finish-entry fx/document trimming (:entry steps) (snapshots signal-mids) deadline))
            "the run waits while the trim may still be sent")
        (let [held (live-cycle/finish-entry fx/document trimming (:entry steps) (snapshots signal-mids) (inc deadline))]
          (is (= :holding (:state held)))
          (is (= :trim-expired (:outcome (last (:step-log held))))))))
    (testing "an entry child without a venue answer holds the basket without a trim"
      (let [intents (get-in approved [:intents :entry])
            outcomes (mapv (fn [{:keys [cloid size coin side]}]
                             (if (= :buy side)
                               {:cloid cloid :status :filled :filled-size size :avg-px (get signal-mids coin)}
                               {:cloid cloid :status :unknown :filled-size 0 :error "timeout"}))
                           intents)
            entering (live-cycle/apply-placement approved :entry outcomes saturday-12-00)
            held (live-cycle/finish-entry fx/document entering (:entry steps) (snapshots signal-mids) after-window)]
        (is (= :holding (:state held)))
        (is (= [] (get-in held [:intents :trim])))
        (is (= :unknown-fills (:outcome (last (:step-log held)))))))))

(deftest own-fills-match-by-cloid-or-oid-test
  (let [run {:orders {"0xa" {:cloid "0xa" :oid 11 :kind :entry} "0xb" {:cloid "0xb" :oid 12 :kind :exit}}}
        fills [{:cloid "0xa" :oid 11 :usd 1}
               {:cloid nil :oid 12 :usd 2}
               {:cloid nil :oid "12" :usd 3}
               {:cloid "0xzzz" :oid 99 :usd 4}]]
    (is (= [["0xa" 1] ["0xb" 2] ["0xb" 3]]
           (mapv (juxt :cloid :usd) (live-cycle/own-fills run fills))))))

(deftest flatten-ends-the-run-only-when-the-venue-is-flat-test
  (let [run (live-cycle/request-flatten (holding-run) 1)
        residual (live-cycle/apply-flatten run {:intents [] :outcomes []
                                                :read {:positions {"xyz:A" 1.0} :open-orders []}}
                                           1 "Flattened by the user")]
    (is (= :holding (:state residual)) "a residual keeps the run open")
    (is (true? (:flatten-requested? residual)))
    (is (= 1 (:flatten-passes residual)))
    (is (= 1 (:flatten-requested-at-ms residual)))
    (is (empty? (live-cycle/due-intents (assoc residual :state :entering) :entry 0)))
    (is (= (assoc residual :state :aborted) (live-cycle/request-flatten (assoc residual :state :aborted) 9)) "a terminal run takes no request")
    (is (= [0 1 9] ((juxt :flatten-passes :flatten-requested-at-ms :flatten-active-at-ms) (live-cycle/request-flatten residual 9)))
        "pressing Flatten again restarts the passes and keeps the first latch")
    (is (= 4 (:flatten-active-at-ms (live-cycle/apply-flatten residual {:intents [] :outcomes []} 4 "Flattened by the user"))))
    (testing "a failed read after the sends never ends the run"
      (let [unread (live-cycle/apply-flatten run {:intents [] :outcomes [] :read nil} 1 "Flattened by the user")]
        (is (= :holding (:state unread)))
        (is (true? (:flatten-requested? unread)))))
    (testing "the pass limit stops the automatic passes"
      (let [limit (live-cycle/apply-flatten (assoc run :flatten-passes (dec live-cycle/flatten-pass-limit))
                                            {:intents [] :outcomes [] :read {:positions {"xyz:A" 1.0} :open-orders []}}
                                            1 "Flattened by the user")]
        (is (false? (:flatten-requested? limit)))
        (is (= :holding (:state limit)))))
    (testing "a flat read does not end it while an entry order can still be carried out"
      (let [early (live-cycle/apply-flatten residual {:intents [] :outcomes [] :entry-under-way? true
                                                      :read {:positions {} :open-orders []}} 2 "Flattened by the user")
            busy (live-cycle/apply-flatten residual {:intents [] :outcomes [] :entry-under-way? true
                                                     :read {:positions {"xyz:A" 1.0} :open-orders []}} 2 "Flattened by the user")]
        (is (= [:holding true 1] ((juxt :state :flatten-requested? :flatten-passes) early)) "waiting is not a pass")
        (is (= [:ok "Some orders were sent without an answer. Waiting until it is certain what they did."]
               ((juxt :runner-health :runner-note) early)))
        (is (= 2 (:flatten-passes busy)) "one that closed something is")))
    (testing "a flat read aborts the run"
      (let [flat (live-cycle/apply-flatten residual {:intents [] :outcomes [] :read {:positions {} :open-orders []}} 2 "Flattened by the user")]
        (is (= :aborted (:state flat)))
        (is (false? (:flatten-requested? flat)))
        (is (= {} (:positions flat)))))))

(deftest abort-ends-any-open-run-test
  (let [run (holding-run)
        aborted (live-cycle/abort run 1 "Flattened by the user")]
    (is (= :aborted (:state aborted)))
    (is (= aborted (live-cycle/abort aborted 2 "again")) "a terminal run is left alone")))

(deftest oracle-session-test
  (is (= :before-handover (live-cycle/oracle-session 1000000 1200000)))
  (is (= :after-handover (live-cycle/oracle-session 1000000 1300001)))
  (is (nil? (live-cycle/oracle-session nil 5))))

(deftest reconcile-commit-test
  (let [run (holding-run)
        now 7]
    (is (= {:run (assoc run :revision 1)} (live-cycle/reconcile-commit nil run now)) "an empty journal takes the run at revision 1")
    (is (= {:refused :run/ended} (live-cycle/reconcile-commit (assoc run :state :aborted) run now))
        "an ended run is never revived")
    (is (= {:refused :run/ended} (live-cycle/reconcile-commit (assoc run :state :aborted) (assoc run :state :skipped) now))
        "nor overwritten by another ending")
    (is (= {:refused :run/stale} (live-cycle/reconcile-commit run (assoc run :state :entry-approved) now))
        "a stale copy never moves the run backwards")
    (is (= {:refused :run/stale} (live-cycle/reconcile-commit (assoc run :revision 4 :exit-attempt 2) (assoc run :revision 3 :exit-attempt 0) now))
        "a same-state commit from an older revision is refused")
    (is (= 5 (get-in (live-cycle/reconcile-commit (assoc run :revision 4) (assoc run :revision 4) now) [:run :revision]))
        "an accepted commit takes the next revision")
    (is (= 2 (get-in (live-cycle/reconcile-commit (assoc run :flatten-passes 2) (assoc run :flatten-passes 0) now) [:run :flatten-passes]))
        "the pass count never goes backwards")
    (testing "a flatten pressed on a stale copy is applied to the journal's run"
      (let [stale (live-cycle/request-flatten (assoc run :state :entry-approved) now)
            {:keys [run] :as result} (live-cycle/reconcile-commit run stale now true)]
        (is (nil? (:refused result)))
        (is (= :holding (:state run)))
        (is (= now (:flatten-requested-at-ms run)))))
    (testing "a press re-arms an exhausted request even from a behind copy, but a stale pass commit does not"
      (let [spent (assoc (live-cycle/request-flatten run 3) :flatten-requested? false :flatten-passes 5 :revision 10)
            behind-press (live-cycle/request-flatten (assoc run :revision 7) 9)
            {:keys [run] :as result} (live-cycle/reconcile-commit spent behind-press 9 true)]
        (is (nil? (:refused result)))
        (is (true? (:flatten-requested? run)))
        (is (= 0 (:flatten-passes run)))
        (is (= [3 9] ((juxt :flatten-requested-at-ms :flatten-active-at-ms) run)) "the first latch stays")
        (is (= 11 (:revision run)))
        (is (= {:refused :run/stale} (live-cycle/reconcile-commit spent behind-press 9)) "without the press mark it is just a stale commit")))
    (testing "a behind commit that carries order records the journal lacks gives them to the journal's run"
      (let [ahead (assoc run :revision 5 :state :exit-submitted)
            behind (-> run (assoc :revision 4 :state :entering) (assoc-in [:orders "0xlate"] {:cloid "0xlate" :status :filled}))
            {:keys [run] :as result} (live-cycle/reconcile-commit ahead behind now)]
        (is (nil? (:refused result)))
        (is (= :exit-submitted (:state run)))
        (is (contains? (:orders run) "0xlate"))
        (is (= 6 (:revision run)))))
    (testing "the latch and the journal's order records are carried forward"
      (let [journaled (-> run (live-cycle/request-flatten 3) (assoc-in [:orders "0xnew"] {:cloid "0xnew" :status :unknown}))
            {:keys [run]} (live-cycle/reconcile-commit journaled (assoc run :state :exit-submitted) now)]
        (is (= [3 3] ((juxt :flatten-requested-at-ms :flatten-active-at-ms) run)))
        (is (true? (:flatten-requested? run)))
        (is (contains? (:orders run) "0xnew"))
        (is (= :exit-submitted (:state run)))))
    (testing "a terminal incoming run does not get the request flag back"
      (let [{:keys [run]} (live-cycle/reconcile-commit (live-cycle/request-flatten run 3) (assoc run :state :reconciled) now)]
        (is (false? (:flatten-requested? run)))
        (is (= 3 (:flatten-requested-at-ms run)))))
    (testing "an exhausted request is carried as exhausted"
      (let [spent (assoc (live-cycle/request-flatten run 3) :flatten-requested? false :flatten-passes 5)
            {:keys [run]} (live-cycle/reconcile-commit spent run now)]
        (is (false? (:flatten-requested? run)))
        (is (= 5 (:flatten-passes run)))
        (is (= 3 (:flatten-requested-at-ms run)))))
    (is (= (assoc run :state :flat) (live-cycle/request-flatten (assoc run :state :flat) 9)) "a flat run takes no request")))

(deftest flatness-counts-only-what-the-run-opened-test
  (let [run (holding-run)
        foreign [{:coin "xyz:ZZZ" :oid 1}]
        own [{:coin "xyz:A" :oid 2 :cloid (first (keys (:orders run)))}]]
    (is (= :flat (:state (live-cycle/apply-exit-read (live-cycle/begin-exit run (:exit steps) 1) (:exit steps)
                                                      {:positions {"xyz:ZZZ" 5.0} :open-orders foreign} 2)))
        "positions and orders outside the universe do not keep the run open")
    (is (= :exit-submitted (:state (live-cycle/apply-exit-read (live-cycle/begin-exit run (:exit steps) 1) (:exit steps)
                                                                {:positions {} :open-orders own} 2))))
    (is (= :aborted (:state (live-cycle/apply-flatten (live-cycle/request-flatten run 1) {:read {:positions {} :open-orders foreign}} 2 "x"))))
    (testing "a refused pass counts and carries its reason"
      (let [refused (live-cycle/apply-flatten (live-cycle/request-flatten run 1) {:refused :signer/agent-not-ready :intents [] :outcomes []} 2 "x")]
        (is (= 1 (:flatten-passes refused)))
        (is (= :send-refused (:runner-health refused)))
        (is (= "flatten: refused (agent-not-ready)" (:runner-note refused)))
        (is (true? (:flatten-requested? refused)))))))

(deftest abort-drops-the-hold-test
  (is (nil? (:held-step (live-cycle/abort {:id "r" :state :holding :held-step {:step-id :exit}} 1 "Flattened by the user")))))

(deftest a-run-that-sent-no-entry-order-ends-without-closing-test
  (let [{:keys [saturday-12-00]} fx/january
        approved (-> (live-cycle/begin-entry fx/document sleeve (signal-taken-run) (:entry steps) saturday-12-00)
                     (live-cycle/approve-entry saturday-12-00))
        finish (fn [run] (live-cycle/finish-entry fx/document run (:entry steps) (snapshots signal-mids) (+ saturday-12-00 600001)))
        held (assoc approved :state :holding)]
    (testing "after the window"
      (let [ended (finish approved)]
        (is (= [:skipped "No entry order was sent, so there is nothing to close."] ((juxt :state :skip-reason) ended)))
        (is (= [:missed-entry] (mapv :kind (:attention ended))))
        (is (s/valid? ::contracts/run ended) (s/explain-str ::contracts/run ended))))
    (testing "orders that were all refused leave a run that holds nothing"
      (let [refused (live-cycle/apply-placement approved :entry (mapv #(hash-map :cloid (:cloid %) :status :rejected :filled-size 0)
                                                                      (get-in approved [:intents :entry])) saturday-12-00)]
        (is (= [:holding []] ((juxt :state (comp :trim :intents)) (finish refused))))))
    (testing "attempts that cannot be read are no proof"
      (let [unreadable (assoc approved :unreadable-attempts 1)]
        (is (= [] (live-cycle/due-intents unreadable :entry saturday-12-00)) "nothing more is sent")
        (is (= [:holding []] ((juxt :state (comp :trim :intents)) (finish unreadable))))
        (is (false? (unentered/unentered? (assoc held :unreadable-attempts 1))))))
    (testing "a stored run that is held or closing"
      (is (true? (unentered/unentered? held)))
      (is (true? (unentered/unentered? (assoc held :state :exit-submitted))))
      (is (false? (unentered/unentered? (holding-run))))
      (is (false? (unentered/unentered? (assoc held :provenance :paper))))
      (is (false? (unentered/unentered? approved)) "its orders may still go out")
      (is (nil? (:held-step (unentered/end-run (assoc held :held-step {:step-id :exit}) 1)))))
    (testing "Flatten ends it without a read"
      (let [ended (live-cycle/apply-flatten (live-cycle/request-flatten held 1) {:refused :run/nothing-held :intents [] :outcomes []} 2 "Flattened by the user")]
        (is (= [:aborted false :ok nil] ((juxt :state :flatten-requested? :runner-health :runner-note) ended)))
        (is (= "Ended by the user. The run held nothing, so nothing was closed or cancelled." (:abort-reason ended)))))))

(deftest the-log-says-what-stays-open-test
  (let [run (live-cycle/begin-exit (holding-run) (:exit steps) 1)
        closed (live-cycle/record-closes run
                                         (mapv (fn [[coin size]] {:cloid (str "x" coin) :coin coin :kind :exit :size (js/Math.abs size) :side (if (pos? size) :sell :buy)}) (:positions run))
                                         (mapv (fn [[coin size]] {:cloid (str "x" coin) :status :filled :filled-size (js/Math.abs size) :avg-px 100}) (:positions run)) 2)
        note-after (fn [positions] (:note (last (:step-log (live-cycle/apply-exit-read closed (:exit steps) {:positions positions :open-orders []} 3)))))]
    (is (= 4 (count (get-in closed [:intents :exit]))))
    (is (= "Nothing is left to close" (note-after {})))
    (is (= "Nothing is left to close; positions left open in these markets: 1" (note-after {"xyz:A" 1.0 "xyz:ZZZ" 5.0})))))
