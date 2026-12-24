(ns hyperopen.runtime.effect-adapters.strategies-exit-test
  "What the end of a weekend may close: the positions the run opened, and
  nothing else on the account."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.strategies.application.inbox-model :as inbox-model]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]
            [hyperopen.strategies.simulator :as sim]))

(def short-coin "A market the run sells." (nth sim/coins 0))
(def long-coin "A market the run buys." (nth sim/coins 1))

(def own-positions
  "What the user holds on the account of the strategy, the same way round as
  the run trades these markets."
  {short-coin -3 long-coin 2})

(def own-order
  "An order the user has working in a market of the run."
  {:coin long-coin :oid 7 :side "B" :sz "1"})

(def shared-account {:positions {sim/owner own-positions} :open-orders {sim/owner [own-order]}})

(defn- untouched? [s]
  (and (empty? @(:posts s))
       (= own-positions (sim/positions s sim/owner))
       (= [own-order] (get-in @(:venue s) [sim/owner :open-orders]))))

(defn- mailbox [tab] (inbox-model/inbox-model @(:store tab)))

(defn- one-after-another!
  [f xs]
  (reduce (fn [promise x] (.then promise (fn [_] (f x)))) (js/Promise.resolve nil) xs))

(deftest an-entry-cannot-be-approved-while-placing-is-switched-off-test
  (async done
    (-> (sim/with-runtime {:gate-on? false}
          (fn [s]
            (-> (sim/approved-tab! s)
                (.then (fn [tab]
                         (is (= :entry-pending (:state (sim/run-of tab))))
                         (is (= :entry-pending (:state (sim/stored-run s))))
                         (is (= "Placing orders is switched off. The entry was not approved." (:runner-note (sim/run-of tab))))
                         (is (not (sim/busy? tab)))
                         (reset! (:gate-on? s) true)
                         (sim/dispatch! tab [:actions/strategies-approve-entry sim/sleeve-id])))
                (.then (fn [_]
                         (is (= :entry-approved (:state (sim/stored-run s))) "with placing switched on it is"))))))
        (.finally done))))

(deftest a-weekend-without-an-entry-order-closes-nothing-test
  (async done
    (-> (sim/with-runtime (assoc shared-account :gate-on? false)
          (fn [s]
            (-> (sim/tab-with-late-orders! s :sell)
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [tab]
                         (is (= "entry: refused (off)" (:runner-note (sim/run-of tab))))
                         (sim/tick! s tab (+ sim/window-end-ms 1000))))
                (.then (fn [tab]
                         (let [run (sim/run-of tab)]
                           (is (= [:skipped "No entry order was sent, so there is nothing to close."]
                                  ((juxt :state :skip-reason) run)))
                           (is (= [:missed-entry] (mapv :kind (:attention run))) "the mailbox says so"))
                         (sim/sunday-exit! s tab)))
                (.then (fn [tab]
                         (is (untouched? s))
                         (is (= :skipped (:state (sim/stored-run s))))
                         (is (not (:needs-action? (mailbox tab)))))))))
        (.finally done))))

(defn- held-without-entry
  "The run as an earlier version left it: nothing was sent, and it is held."
  []
  (-> (sim/approved-run :sell)
      (assoc :state :holding)
      (update :steps-done conj :entry :hold)))

(def runs-that-never-entered
  {"held" (held-without-entry)
   "closing" (live-cycle/begin-exit (held-without-entry) (:exit sim/steps) (+ sim/sunday-20-00 1000))
   "waiting for the user" (assoc (held-without-entry) :held-step {:step-id :exit :since-ms 1 :overdue-ms 1})})

(deftest a-stored-run-that-never-entered-ends-without-closing-test
  (async done
    (-> (one-after-another!
         (fn [[label run]]
           (sim/with-runtime shared-account
             (fn [s]
               (-> (sim/seed! s sim/sleeve run)
                   (.then (fn [_] (sim/open-tab! s)))
                   (.then (fn [tab] (sim/sunday-exit! s tab)))
                   (.then (fn [_]
                            (is (untouched? s) label)
                            (is (= :skipped (:state (sim/stored-run s))) label)))))))
         runs-that-never-entered)
        (.finally done))))

(deftest a-paused-run-that-never-entered-offers-nothing-to-flatten-test
  (async done
    (-> (one-after-another!
         (fn [[label run]]
           (sim/with-runtime shared-account
             (fn [s]
               (-> (sim/seed! s (assoc sim/sleeve :armed? false) run)
                   (.then (fn [_] (sim/open-tab! s)))
                   (.then (fn [tab]
                            (is (not-any? #(= :paused-open (:kind %)) (:entries (mailbox tab))) label)
                            (swap! (:store tab) assoc-in [:wallet :agent :status] :locked)
                            (sim/dispatch! tab [:actions/strategies-flatten sim/sleeve-id])))
                   (.then (fn [tab] (sim/tick! s tab (+ sim/sunday-20-00 1000))))
                   (.then (fn [tab]
                            (is (untouched? s) label)
                            (is (= :aborted (:state (sim/stored-run s))) (str label ": Flatten ends the run"))
                            (sim/dispatch! tab [:actions/strategies-remove-sleeve sim/sleeve-id])))
                   (.then (fn [tab]
                            (is (= {} (get-in @(:store tab) [:strategies :sleeves])) (str label ": the sleeve can be removed"))))))))
         runs-that-never-entered)
        (.finally done))))

(deftest a-flatten-asked-for-before-anything-was-sent-only-ends-the-run-test
  (async done
    (-> (sim/with-runtime shared-account
          (fn [s]
            (-> (sim/approved-tab! s)
                (.then (fn [tab] (sim/dispatch! tab [:actions/strategies-flatten sim/sleeve-id])))
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 21000))))
                (.then (fn [_]
                         (is (untouched? s))
                         (is (= :aborted (:state (sim/stored-run s)))))))))
        (.finally done))))

(deftest the-exit-leaves-what-the-user-holds-test
  (async done
    (-> (sim/with-runtime shared-account
          (fn [s]
            (-> (sim/entered-tab! s)
                (.then (fn [tab]
                         (is (= 10 (count (sim/positions s sim/owner))))
                         (is (< (get (sim/positions s sim/owner) short-coin) -3))
                         (is (> (get (sim/positions s sim/owner) long-coin) 2))
                         (sim/sunday-exit! s tab)))
                (.then (fn [tab]
                         (is (= own-positions (sim/positions s sim/owner)) "exactly what the run opened is closed")
                         (is (= [own-order] (get-in @(:venue s) [sim/owner :open-orders])))
                         (is (= :reconciled (:state (sim/run-of tab))) "neither the positions nor the order keep the run open")
                         (is (= 20 (count (get-in (sim/run-of tab) [:result :venue-fills])))))))))
        (.finally done))))

(defn- two-tabs!
  "The tab that entered, and one opened after that."
  [s]
  (-> (sim/entered-tab! s)
      (.then (fn [tab] (-> (sim/open-tab! s) (.then (fn [other] [tab other])))))))

(defn- both-tick! [s tabs instants]
  (one-after-another! (fn [at-ms] (js/Promise.all (into-array (map #(sim/tick! s % at-ms) tabs)))) instants))

(deftest two-tabs-that-close-at-the-same-time-leave-what-the-user-holds-test
  (async done
    (-> (sim/with-runtime shared-account
          (fn [s]
            (-> (two-tabs! s)
                (.then (fn [tabs]
                         (-> (both-tick! s tabs (concat (sim/every-20s sim/sunday-20-00 5) (sim/every-20s sim/sunday-20-30 3)))
                             (.then (fn [_] tabs)))))
                (.then (fn [tabs]
                         (is (= own-positions (sim/positions s sim/owner)))
                         (is (= [:reconciled :reconciled] (mapv (comp :state sim/run-of) tabs)))
                         (is (= 20 (count (get-in (sim/stored-run s) [:result :venue-fills])))))))))
        (.finally done))))

(deftest a-tab-that-comes-after-the-exit-shows-it-without-an-alarm-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (two-tabs! s)
                (.then (fn [tabs]
                         (-> (both-tick! s tabs (sim/every-20s sim/sunday-20-00 1))
                             (.then (fn [_] (sim/tick! s (first tabs) (+ sim/sunday-20-00 21000))))
                             (.then (fn [_] (sim/tick! s (second tabs) (+ sim/sunday-20-00 31000)))))))
                (.then (fn [other]
                         (is (= :flat (:state (sim/run-of other))))
                         (is (= [] (:entries (mailbox other)))))))))
        (.finally done))))

(def after-a-reload
  "The ticks of a tab that was opened two minutes into the exit."
  (concat (sim/every-20s (+ sim/sunday-20-00 120000) 6) (sim/every-20s sim/sunday-20-30 2)))

(defn- own-part [s] (select-keys (sim/positions s sim/owner) (keys own-positions)))

(deftest closes-without-an-answer-are-finished-test
  (async done
    (-> (one-after-another!
         (fn [answer]
           (sim/with-runtime {:answers [:ok answer :ok]}
             (fn [s]
               (-> (sim/entered-tab! s)
                   (.then (fn [tab]
                            (reset! (:fill s) (fn [{:keys [reduce-only? size]}] (if (and reduce-only? (> size 0.5)) 0.7 1)))
                            (sim/ticks! s tab (sim/every-20s sim/sunday-20-00 2))))
                   (.then (fn [_] (sim/open-tab! s)))
                   (.then (fn [tab]
                            (is (= 10 (count (sim/positions s sim/owner))) "a part of every position is left")
                            (sim/ticks! s tab after-a-reload)))
                   (.then (fn [tab]
                            (is (= {} (sim/positions s sim/owner)) (name answer))
                            (is (= :reconciled (:state (sim/run-of tab))) (name answer))))))))
         [:lost :closed])
        (.finally done))))

(deftest closes-without-an-answer-are-not-made-twice-test
  (async done
    (-> (one-after-another!
         (fn [answer]
           (sim/with-runtime (assoc shared-account :answers [:ok answer :ok])
             (fn [s]
               (-> (sim/entered-tab! s)
                   (.then (fn [tab] (sim/ticks! s tab (sim/every-20s sim/sunday-20-00 2))))
                   (.then (fn [tab]
                            (is (= own-positions (sim/positions s sim/owner)) "that pass closed what the run held")
                            (if (= :closed answer) (sim/open-tab! s) tab)))
                   (.then (fn [tab] (sim/tick! s tab (+ sim/sunday-20-00 41000))))
                   (.then (fn [tab]
                            (is (= [:ok "Some orders were sent without an answer. Waiting until it is certain what they did."]
                                   ((juxt :runner-health :runner-note) (sim/run-of tab))))
                            (is (= [] (:entries (mailbox tab))) "waiting is no alarm")
                            tab))
                   (.then (fn [tab] (sim/ticks! s tab after-a-reload)))
                   (.then (fn [tab]
                            (testing (name answer)
                              (is (= own-positions (sim/positions s sim/owner)) "what the user holds stays")
                              (is (= 20 (count (sim/orders-sent s))) "ten orders in, ten out")
                              (is (= :reconciled (:state (sim/run-of tab))))
                              (is (= 20 (count (get-in (sim/run-of tab) [:result :venue-fills])))
                                  "the result counts them too"))))))))
         [:lost :closed])
        (.finally done))))

(deftest closes-that-never-left-are-made-again-test
  (async done
    (-> (sim/with-runtime (assoc shared-account :answers [:ok :unsent :ok])
          (fn [s]
            (-> (sim/entered-tab! s)
                (.then (fn [tab] (sim/ticks! s tab (sim/every-20s sim/sunday-20-00 2))))
                (.then (fn [_] (sim/open-tab! s)))
                (.then (fn [tab] (sim/ticks! s tab after-a-reload)))
                (.then (fn [tab]
                         (is (= own-positions (sim/positions s sim/owner)))
                         (is (= :reconciled (:state (sim/run-of tab))))
                         (is (= {:rejected 10 :filled 10} (sim/statuses tab :exit)) "each close says what it did"))))))
        (.finally done))))

(deftest an-order-without-an-answer-that-did-nothing-closes-nothing-test
  (async done
    (-> (sim/with-runtime (assoc shared-account :answers [:unsent :ok])
          (fn [s]
            (-> (sim/approved-tab! s)
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [_] (sim/open-tab! s)))
                (.then (fn [tab] (sim/ticks! s tab [(+ sim/window-end-ms 1000)])))
                (.then (fn [tab]
                         (is (= {:unknown 10} (sim/statuses tab)))
                         (sim/sunday-exit! s tab)))
                (.then (fn [tab]
                         (is (untouched? s))
                         (is (= {:rejected 10} (sim/statuses tab)))
                         (is (= :reconciled (:state (sim/run-of tab)))))))))
        (.finally done))))

(deftest what-an-order-without-an-answer-did-is-stored-before-anything-is-closed-test
  (async done
    (-> (sim/with-runtime {:answers [:lost :ok]}
          (fn [s]
            (let [stored #(frequencies (map :status (vals (:orders (sim/stored-run s)))))
                  at-the-first-close (atom nil)]
              (-> (sim/entered-tab! s)
                  (.then (fn [tab]
                           (is (= {:unknown 10} (stored)))
                           (reset! (:on-attempt s) #(swap! at-the-first-close (fn [seen] (or seen (stored)))))
                           (sim/sunday-exit! s tab)))
                  (.then (fn [_]
                           (is (= {:filled 10} @at-the-first-close) "every tab can read it")))))))
        (.finally done))))

(deftest a-trim-without-an-answer-is-counted-test
  (async done
    (-> (sim/with-runtime {:positions {sim/owner {long-coin 2}} :answers [:ok :lost :ok]}
          (fn [s]
            (-> (sim/tab-with-late-orders! s :sell)
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [tab]
                         (reset! (:gate-on? s) false)
                         (sim/ticks! s tab [(+ sim/window-end-ms 1000) (+ sim/window-end-ms 21000) (+ sim/window-end-ms 41000)])))
                (.then (fn [tab]
                         (is (= {[:buy false] 5 [:sell true] 5} (sim/sent s)))
                         (is (= {long-coin 2} (sim/positions s sim/owner)) "the trim took back what the run had bought")
                         (sim/sunday-exit! s tab)))
                (.then (fn [tab]
                         (is (= {long-coin 2} (sim/positions s sim/owner)))
                         (is (= :reconciled (:state (sim/run-of tab)))))))))
        (.finally done))))

(deftest nothing-is-closed-while-it-is-not-known-what-an-order-did-test
  (async done
    (-> (one-after-another!
         (fn [[label answer-fills reason]]
           (sim/with-runtime (assoc shared-account :answers [:lost :ok])
             (fn [s]
               (reset! (:fill s) (constantly 0.5))
               (-> (sim/entered-tab! s)
                   (.then (fn [tab]
                            (reset! (:answer-fills s) answer-fills)
                            (reset! (:fill s) (constantly 1))
                            (sim/ticks! s tab (sim/every-20s sim/sunday-20-00 4))))
                   (.then (fn [tab]
                            (testing label
                              (is (= 10 (count (sim/orders-sent s))))
                              (is (= :exit-submitted (:state (sim/run-of tab))))
                              (is (= [(str "Closes could not be sent: It is not certain what the last orders did, their fills could not be read ("
                                           reason ").")]
                                     (mapv :message (:entries (mailbox tab)))))
                              (is (:needs-action? (mailbox tab))))
                            (reset! (:answer-fills s) identity)
                            (sim/ticks! s tab after-a-reload)))
                   (.then (fn [tab]
                            (testing label
                              (is (= own-positions (own-part s)) "once they can be read exactly the run is closed")
                              (is (= own-positions (sim/positions s sim/owner)))
                              (is (= :reconciled (:state (sim/run-of tab)))))))))))
         [["no answer" #(js/Promise.reject (js/Error. "HTTP 500")) "HTTP 500"]
          ["not a list" (constantly nil) "the answer is not a list of fills"]
          ["a list that never ends" #(vec (concat % (repeat 2000 {:coin "BTC" :px "1" :sz "1" :side "B" :time 1})))
           "the list of fills is not complete"]])
        (.finally done))))

(deftest closes-that-fill-in-parts-stop-at-what-the-user-holds-test
  (async done
    (-> (sim/with-runtime shared-account
          (fn [s]
            (-> (sim/entered-tab! s)
                (.then (fn [tab]
                         (reset! (:fill s) (fn [{:keys [reduce-only? size]}] (if (and reduce-only? (> size 0.5)) 0.7 1)))
                         (sim/ticks! s tab (sim/every-20s sim/sunday-20-00 12))))
                (.then (fn [tab]
                         (is (= (set (keys own-positions)) (set (keys (sim/positions s sim/owner)))))
                         (doseq [[coin own] own-positions
                                 :let [left (js/Math.abs (- (get (sim/positions s sim/owner) coin) own))]]
                           (is (<= 0 (* left 101) 10) (str coin ": at most what is too small for an order of its own")))
                         (is (= :flat (:state (sim/run-of tab)))))))))
        (.finally done))))

(deftest a-tab-that-slept-does-not-end-a-run-that-entered-test
  (async done
    (-> (sim/with-runtime {:answers [:closed :ok]}
          (fn [s]
            (let [second-tab (atom nil)]
              (-> (sim/tab-with-late-orders! s :none)
                  (.then (fn [tab] (-> (sim/open-tab! s) (.then (fn [other] (reset! second-tab other) tab)))))
                  (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                  (.then (fn [_] (sim/ticks! s @second-tab [(+ sim/window-end-ms 1000) (+ sim/window-end-ms 21000)])))
                  (.then (fn [tab]
                           (is (= :holding (:state (sim/run-of tab))))
                           (is (= {:unknown 10} (sim/statuses tab)))
                           (sim/sunday-exit! s tab)))
                  (.then (fn [tab]
                           (is (= {} (sim/positions s sim/owner)))
                           (is (= :reconciled (:state (sim/run-of tab))))))))))
        (.finally done))))

(deftest the-result-counts-every-fill-of-a-busy-account-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (swap! (:venue s) assoc-in [sim/owner :fills]
                   (mapv (fn [i] {:coin "xyz:OTHER" :px "1" :sz "1" :side "B" :closedPnl "0" :fee "0" :oid (+ 900000 i)
                                  :time (+ (- sim/saturday-12-00 (* 5 86400000)) (* 1000 i))})
                         (range 4500)))
            (reset! (:answer-fills s) #(vec (take 2000 (sort-by :time %))))
            (-> (sim/entered-tab! s)
                (.then (fn [tab] (sim/sunday-exit! s tab)))
                (.then (fn [tab]
                         (is (= {} (sim/positions s sim/owner)))
                         (is (= :reconciled (:state (sim/run-of tab))))
                         (is (= 20 (count (get-in (sim/run-of tab) [:result :venue-fills])))))))))
        (.finally done))))

(defn- unreadable-note [tab]
  (some #(when (= :unreadable-records (:kind %)) (:message %)) (:attention (sim/run-of tab))))

(deftest a-run-with-unreadable-records-says-what-it-leaves-open-test
  (async done
    (-> (sim/with-runtime {:answers [:closed :ok]}
          (fn [s]
            (-> (sim/approved-tab! s)
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [_] (sim/damage-attempts! s) (sim/open-tab! s)))
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 21000))))
                (.then (fn [tab]
                         (is (= 10 (count (sim/orders-sent s))) "nothing is sent again")
                         (sim/ticks! s tab [(+ sim/window-end-ms 1000) (+ sim/window-end-ms 21000)])))
                (.then (fn [tab]
                         (is (= :holding (:state (sim/run-of tab))) "it may have entered, so it is not ended as skipped")
                         (sim/sunday-exit! s tab)))
                (.then (fn [tab]
                         (is (= 10 (count (sim/orders-sent s))) "nothing is closed on a guess")
                         (is (= :reconciled (:state (sim/run-of tab))) "the run does not stay open for good")
                         (is (every? #(re-find (re-pattern (subs % 4)) (str (unreadable-note tab))) sim/coins)
                             "the mailbox names every position")
                         (is (:lit? (mailbox tab))))))))
        (.finally done))))

(deftest a-run-with-some-unreadable-records-closes-what-it-knows-test
  (async done
    (-> (sim/with-runtime {:answers [:ok :closed :ok]}
          (fn [s]
            (-> (sim/tab-with-late-orders! s :sell)
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 sim/five-minutes-ms 1000))))
                (.then (fn [_] (sim/damage-attempts! s) (sim/open-tab! s)))
                (.then (fn [tab] (sim/ticks! s tab [(+ sim/window-end-ms 1000) (+ sim/window-end-ms 21000)])))
                (.then (fn [tab] (sim/sunday-exit! s tab)))
                (.then (fn [tab]
                         (is (= {[:buy false] 5 [:sell false] 5 [:sell true] 5} (sim/sent s)) "the five longs are closed")
                         (is (every? neg? (vals (sim/positions s sim/owner))))
                         (is (= 5 (count (sim/positions s sim/owner))))
                         (is (every? #(re-find (re-pattern (subs % 4)) (str (unreadable-note tab))) (keys (sim/positions s sim/owner))))
                         (is (not-any? #(re-find (re-pattern (subs % 4)) (str (unreadable-note tab)))
                                       (remove (sim/positions s sim/owner) sim/coins))))))))
        (.finally done))))
