(ns hyperopen.strategies.domain.live-cycle
  "Live-mode transitions of a run (HO-SPEC-015 sections 6 and 8, Milestone
  4). Everything here is pure: the executor reads the venue and sends, then
  hands the outcomes back to these functions.

  A live run leaves the paper path at the entry step:

    signal-taken -> entry-pending (basket built, waits for the user's
    approval) -> entry-approved -> entering (children sent as they fall due,
    an imbalance trim after the window) -> holding -> exit-submitted
    (reduce-only closes of what the run opened, cap widened each pass)
    -> flat (a fresh read shows nothing of the run) -> reconciled (venue
    fills priced the result).

  A run that never sent an entry order has nothing to close and ends skipped.

  `:orders` holds one record per intent cloid with the send outcome; `:fills`
  holds filled sizes at their average price."
  (:require [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.attention :as attention]
            [hyperopen.strategies.domain.cycle :as cycle]
            [hyperopen.strategies.domain.holdings :as holdings]
            [hyperopen.strategies.domain.order-records :as records]
            [hyperopen.strategies.domain.orders :as orders]
            [hyperopen.strategies.domain.settlement :as settlement]
            [hyperopen.strategies.domain.unentered :as unentered]))

(def oracle-handover-offset-ms
  "External pricing is reported to resume about five minutes after the Sunday
  exit instant (spec section 11); fills before and after are told apart."
  300000)

(def entry-states #{:entry-pending :entry-approved :entering})
(def exit-states #{:exit-submitted})

(defn live-run? [run] (= :live (:provenance run)))

(defn- finite? [x] (and (number? x) (js/isFinite x)))

(defn- executable-rows [run]
  (into []
        (comp (filter :eligible?)
              (filter #(not (zero? (or (:executable-size %) 0))))
              (map #(assoc % :size (:executable-size %))))
        (:signal-table run)))

(defn begin-entry
  "At the entry step a live run builds its basket from the signal table and
  waits for approval. The paper basket (fills at the signal mid) is kept for
  the run report's comparison."
  [document _sleeve run step now-ms]
  (if (not= :signal-taken (:state run))
    (cycle/skip-run run step now-ms "Entry reached without a signal table.")
    (let [policy (cycle/resolved-policy document (:parameters run))
          books (cycle/signal-books document run)
          intents (orders/entry-intents (executable-rows run) books policy {:now-ms now-ms :run-id (:id run)})
          paper-fills (mapv #(cycle/fill-at-mid % (get-in books [(:coin %) :mid])) intents)]
      (-> run
          (assoc-in [:intents :entry] intents)
          (assoc :paper-basket {:fills paper-fills :entry-px (into {} (map (juxt :coin :px)) paper-fills)}
                 :approval {:state :pending :requested-at-ms now-ms}
                 :entry-window-end-ms (:window-end-ms step)
                 :orders (or (:orders run) {})
                 :positions (or (:positions run) {})
                 :state :entry-pending)
          (cycle/log-step (:id step) :awaiting-approval now-ms
                          (str (count intents) " orders wait for approval"))))))

(defn approve-entry
  "The user approved the basket. With `account` the run keeps it, and every
  later send and read of the run uses that one."
  ([run now-ms] (approve-entry run now-ms nil))
  ([run now-ms account]
   (if (= :entry-pending (:state run))
     (-> run
         (assoc :approval {:state :approved :approved-at-ms now-ms} :state :entry-approved)
         (cond-> account (assoc :account (select-keys account [:address :kind :vault-address])))
         (cycle/log-step :entry :approved now-ms nil))
     run)))

(defn- attempted? [run intent]
  (contains? (:orders run) (:cloid intent)))

(defn flatten-latched?
  "True once the user has asked to flatten this run. The latch is never
  cleared: no entry child is sent for a run after that."
  [run]
  (some? (:flatten-requested-at-ms run)))

(def trim-deadline-ms
  "A trim child not sent this long after its scheduled instant is dropped and
  the basket is held as it filled."
  600000)

(defn- entry-window-open? [run now-ms]
  (<= now-ms (or (:entry-window-end-ms run) 0)))

(defn- trim-expired? [intent now-ms]
  (> now-ms (+ (or (:scheduled-at-ms intent) 0) trim-deadline-ms)))

(defn- still-due? [run kind intent now-ms]
  (and (<= (or (:scheduled-at-ms intent) 0) now-ms)
       (case kind
         :entry (entry-window-open? run now-ms)
         :trim (not (trim-expired? intent now-ms))
         true)))

(defn sendable?
  "True while every one of `intents` may still leave at `now-ms`: an entry
  child inside the entry window, a trim before its deadline."
  [run kind intents now-ms]
  (every? #(still-due? run kind % now-ms) intents))

(defn due-intents
  "Entry (or trim) children whose scheduled instant has passed and that have
  no send outcome yet. Nothing is due until the entry is approved, no entry
  child is due once the entry window has closed, no trim after its deadline,
  and nothing at all once a flatten has ever been requested or while attempts
  of the run cannot be read."
  [run kind now-ms]
  (if (or (not (contains? #{:entry-approved :entering} (:state run)))
          (flatten-latched? run)
          (holdings/unreadable? run))
    []
    (filterv #(and (not (attempted? run %))
                   (still-due? run kind % now-ms))
             (get-in run [:intents kind]))))

(defn apply-placement
  "Record the executor's `outcomes` (`{:cloid :status :filled-size :avg-px
  :oid :error :mid-at-send}`) for intents of `kind`. The state becomes
  `:entering` for entry and trim sends and stays `:exit-submitted` for
  closes."
  [run kind outcomes now-ms]
  (let [by-cloid (into {} (map (juxt :cloid identity)) (get-in run [:intents kind]))]
    (cond-> (records/with-records run (keep (fn [o] (when-let [intent (get by-cloid (:cloid o))]
                                                      (records/order-record intent o now-ms)))
                                            outcomes))
      (contains? #{:entry :trim} kind) (assoc :state :entering))))

(defn record-closes
  "Record the `intents` and `outcomes` of one closing pass."
  [run intents outcomes now-ms]
  (-> run
      (update-in [:intents :exit] (fnil into []) intents)
      (apply-placement :exit outcomes now-ms)))

(defn entry-complete?
  "Every entry child has an outcome, or the entry window has closed."
  [run now-ms]
  (or (every? #(attempted? run %) (get-in run [:intents :entry]))
      (> now-ms (or (:entry-window-end-ms run) 0))))

(defn- filled-rows
  "What the entry orders filled, one row per position."
  [run]
  (->> (vals (:orders run))
       (filter #(= :entry (:kind %)))
       (group-by (juxt :coin :side))
       (mapv (fn [[[coin side] records]]
               {:coin coin :side side :market (get-in run [:markets coin])
                :filled-size (transduce (map #(or (:filled-size %) 0)) + 0 records)
                :filled-usd (transduce (map #(* (or (:filled-size %) 0) (or (:avg-px %) 0))) + 0 records)}))))

(defn- unknown-entry-count [run]
  (count (filter #(and (= :entry (:kind %)) (= :unknown (:status %))) (vals (:orders run)))))

(defn- hold-untrimmed [run step now-ms status message]
  (-> run
      (assoc-in [:intents :trim] (or (get-in run [:intents :trim]) []))
      (assoc :imbalance (orders/imbalance (filled-rows run)) :state :holding)
      (cycle/done step)
      (cycle/log-step (:id step) status now-ms message)))

(defn finish-entry
  "After the entry window: trim the larger side when the imbalance exceeds the
  tolerance (reduce-only intents under `:trim`, sent at once), else hold.
  Called again once the trim has an outcome. A trim nobody sent before its
  deadline is dropped; an entry child without a venue answer, or an attempt
  that cannot be read, means the fills are not known, so the basket is held
  untrimmed and the exit's venue read decides. A run that sent no entry order
  ends here."
  [document run step books now-ms]
  (let [policy (cycle/resolved-policy document (:parameters run))
        trims (get-in run [:intents :trim])
        unsent-trims (remove #(attempted? run %) trims)]
    (cond
      (and (seq unsent-trims) (not (every? #(trim-expired? % now-ms) unsent-trims)))
      run

      (seq unsent-trims)
      (hold-untrimmed run step now-ms :trim-expired
                      (str (count unsent-trims) " trim orders missed their deadline; held as filled"))

      (not (holdings/entry-sent? run))
      (unentered/end-run run now-ms)

      (and (nil? trims) (pos? (unknown-entry-count run)))
      (hold-untrimmed run step now-ms :unknown-fills
                      (str (unknown-entry-count run) " entry orders have no venue answer; held without a trim, the exit reads the venue"))

      (and (nil? trims) (holdings/unreadable? run))
      (hold-untrimmed run step now-ms :unknown-fills "Some records of this run cannot be read; held without a trim")

      (nil? trims)
      (let [intents (orders/imbalance-trim (filled-rows run) policy (:gross-usd run) books
                                           {:now-ms now-ms :run-id (:id run)})
            intents (filterv #(pos? (or (:size %) 0)) intents)]
        (if (seq intents)
          (-> run
              (assoc-in [:intents :trim] intents)
              (assoc :imbalance (orders/imbalance (filled-rows run)))
              (cycle/log-step (:id step) :trimming now-ms
                              (str (count intents) " reduce-only trims for the long-short gap")))
          (-> run
              (assoc-in [:intents :trim] [])
              (assoc :imbalance (orders/imbalance (filled-rows run)) :state :holding)
              (cycle/done step)
              (cycle/log-step (:id step) :filled now-ms
                              (str (count (filter #(pos? (:filled-size %)) (vals (:orders run)))) " of "
                                   (count (get-in run [:intents :entry])) " entry orders filled")))))

      :else
      (-> run
          (assoc :state :holding)
          (cycle/done step)
          (cycle/log-step (:id step) :filled now-ms "Entry trimmed and held")))))

(defn expire-unapproved
  "An entry still waiting for approval when its window closes skips the run."
  [run step now-ms]
  (if (and (= :entry-pending (:state run)) (> now-ms (or (:entry-window-end-ms run) 0)))
    (cycle/skip-run run step now-ms "The entry window closed without approval.")
    run))

(defn begin-exit
  [run step now-ms]
  (-> run
      (assoc :state :exit-submitted :exit-attempt 0 :exit-started-at-ms now-ms)
      (cycle/log-step (:id step) :closing now-ms "Reduce-only closes of what the run opened")))

(defn universe-positions
  "`[{:coin :size :market}]` of the venue's non-zero positions in the run's
  markets."
  [run venue-positions]
  (into []
        (keep (fn [[coin size]]
                (when (and (contains? (:markets run) coin) (finite? size) (not (zero? size)))
                  {:coin coin :size size :market (get-in run [:markets coin])})))
        venue-positions))

(defn exit-intents
  "Closes for this pass at the widened cap: what the run opened, as far as
  `venue-positions` still show it."
  [document run venue-positions books now-ms]
  (let [policy (cycle/resolved-policy document (:parameters run))]
    (orders/exit-intents (holdings/to-close run venue-positions books) books policy
                         (or (:exit-attempt run) 0) {:now-ms now-ms :run-id (:id run)})))

(defn universe-open-orders
  "The venue's working orders in the run's markets."
  [run open-orders]
  (filterv #(contains? (:markets run) (:coin %)) open-orders))

(defn- flat-message
  [run positions]
  (let [others (count (universe-positions run positions))]
    (str "Nothing is left to close"
         (when (pos? others) (str "; positions left open in these markets: " others)))))

(defn apply-exit-read
  "A fresh account read after a closing pass: flat once nothing the run
  opened is held and none of its orders is working. What else the account
  has in these markets stays. Books from the pass become the paper exit
  prices for the report."
  [run step {:keys [positions books] :as read} now-ms]
  (let [held (holdings/to-close run positions books)
        open-orders (holdings/own-orders run (:open-orders read))
        run* (cond-> (assoc run :venue-positions positions :open-orders open-orders)
               (seq books) (assoc :paper-exit-px (into {} (keep (fn [[coin b]] (when (finite? (:mid b)) [coin (:mid b)]))) books)))]
    (if (and (empty? held) (empty? open-orders))
      (-> run*
          (assoc :state :flat :positions {} :unpriced [])
          (attention/note-unrecorded (holdings/unrecorded run positions) now-ms)
          (cycle/done step)
          (cycle/log-step (:id step) :flat now-ms (flat-message run positions)))
      (-> run*
          (update :exit-attempt (fnil inc 0))
          (assoc :unpriced (into [] (comp (map :coin) (remove #(finite? (get-in books [% :mid])))) held))
          (cycle/log-step (:id step) :residual now-ms
                          (str (count held) " positions still open"
                               (when (seq open-orders) (str ", " (count open-orders) " working orders"))))))))

(defn oracle-session
  "Which oracle session a fill at `at-ms` fell in relative to the exit step."
  [exit-at-ms at-ms]
  (cond
    (not (and (finite? exit-at-ms) (finite? at-ms))) nil
    (< at-ms (+ exit-at-ms oracle-handover-offset-ms)) :before-handover
    :else :after-handover))

(defn- sum [f xs] (reduce + 0 (keep f xs)))

(defn own-fills
  "The venue fills that belong to the run's orders, matched by cloid or, when
  the venue reports none, by the order id the send came back with. Each is
  returned with the run's cloid."
  [run venue-fills]
  (let [orders (:orders run)
        by-oid (into {} (keep (fn [[cloid o]] (when (some? (:oid o)) [(str (:oid o)) cloid]))) orders)
        own-cloid (fn [{:keys [cloid oid]}]
                    (cond (contains? orders cloid) cloid
                          (some? oid) (get by-oid (str oid))))]
    (into [] (keep (fn [f] (when-let [cloid (own-cloid f)] (assoc f :cloid cloid)))) venue-fills)))

(defn live-result
  "Result from the venue's fills for the run's cloids: realised profit is the
  venue's closed P&L on the closes, fees are summed over every fill. The paper
  basket is priced from the signal mid to the exit pass's mid for comparison."
  [run venue-fills exit-at-ms]
  (let [own (mapv #(assoc % :oracle-session (oracle-session exit-at-ms (:time-ms %))) (own-fills run venue-fills))
        allocated (:allocated-usd run)
        pnl (sum :closed-pnl own)
        fees (sum :fee own)
        entry-notional (sum (fn [f] (when (= :entry (:kind (get (:orders run) (:cloid f)))) (:usd f))) own)
        paper-fills (get-in run [:paper-basket :fills])
        paper-pnl (sum (fn [{:keys [coin side size px]}]
                         (when-let [exit-px (get (:paper-exit-px run) coin)]
                           (* (if (= :buy side) size (- size)) (- exit-px px))))
                       paper-fills)
        paper-notional (sum :usd paper-fills)
        to-bps (fn [usd] (if (and (finite? allocated) (pos? allocated)) (* 10000 (/ usd allocated)) 0))
        net (- pnl fees)]
    {:pnl-usd pnl
     :fees-usd fees
     :gross-notional-usd entry-notional
     :gross-return-bps (to-bps pnl)
     :cost-bps (to-bps fees)
     :realised-cost-bps (if (pos? entry-notional) (* 10000 (/ fees entry-notional)) 0)
     :funding-bps 0
     :net-return-bps (to-bps net)
     :risk-intervention-bps (to-bps (sum (fn [f] (when (= :trim (:kind (get (:orders run) (:cloid f)))) (:closed-pnl f))) own))
     :result-usd net
     :allocated-usd allocated
     :paper {:pnl-usd paper-pnl :gross-notional-usd paper-notional
             :missed-notional-usd (- paper-notional entry-notional)}
     :venue-fills own}))

(defn apply-reconcile
  [run step venue-fills exit-at-ms now-ms]
  (if (not= :flat (:state run))
    (cycle/skip-run run step now-ms "Reconcile reached before the run was flat.")
    (let [result (live-result run venue-fills exit-at-ms)]
      (-> run
          (assoc :result result :result-usd (:result-usd result) :state :reconciled)
          (cycle/done step)
          (cycle/log-step (:id step) :reconciled now-ms
                          (str "net " (.toFixed (:net-return-bps result) 1) " bps after $"
                               (.toFixed (:fees-usd result) 2) " fees"))))))

(defn abort
  "The kill switch: the run ends `:aborted` whatever its state."
  [run now-ms note]
  (if (contracts/terminal-run-state? (:state run))
    run
    (-> run
        (dissoc :held-step)
        (assoc :state :aborted :abort-reason note)
        (cycle/log-step :flatten :aborted now-ms note))))

(defn request-flatten
  "The kill switch pressed: latch the request on the run before anything is
  sent, so the journal copy refuses entries from now on, and start the pass
  count again. A run already flat only needs its reconcile and is left
  alone."
  [run now-ms]
  (if (or (contracts/terminal-run-state? (:state run)) (= :flat (:state run)))
    run
    (-> run
        (assoc :flatten-requested? true
               :flatten-requested-at-ms (or (:flatten-requested-at-ms run) now-ms)
               :flatten-active-at-ms now-ms
               :flatten-passes 0)
        (cycle/log-step :flatten :requested now-ms "Flatten requested; cancelling and closing"))))

(def flatten-pass-limit
  "Flatten passes sent on the run's own initiative before it stops and waits
  for the user to press Flatten again."
  5)

(def ^:private nothing-held-text
  "Ended by the user. The run held nothing, so nothing was closed or cancelled.")

(defn apply-flatten
  "A flatten pass came back: record its cancels and closes, or why nothing
  was sent. The run ends `:aborted` only once the fresh read shows no position
  and no working order in the universe while no entry order was under way any
  more (`:entry-under-way?`), or when the pass was refused because the run
  holds nothing; otherwise it stays open and asks for another pass (up to
  `flatten-pass-limit`, refused passes counted), and no entry child is sent
  meanwhile."
  [run {:keys [intents outcomes read refused error entry-under-way?]} now-ms note]
  (let [passes (inc (or (:flatten-passes run) 0))
        open-orders (universe-open-orders run (:open-orders read))
        run* (-> run
                 (update-in [:intents :flatten] (fnil into []) intents)
                 (apply-placement :flatten outcomes now-ms)
                 (assoc :flatten-passes passes)
                 (cond-> (not (attention/flatten-lapsed? run now-ms)) (assoc :flatten-active-at-ms now-ms))
                 (cond-> read (assoc :venue-positions (:positions read) :open-orders open-orders)))
        held (universe-positions run* (:positions read))
        nothing-open? (and (some? read) (empty? held) (empty? open-orders))]
    (cond
      (and nothing-open? entry-under-way?)
      (-> run*
          (assoc :flatten-passes (dec passes) :flatten-requested? true
                 :runner-health :ok :runner-note settlement/awaiting-answers-text)
          (cycle/log-step :flatten :awaiting-answers now-ms settlement/awaiting-answers-text))

      (or nothing-open? (= :run/nothing-held refused))
      (-> run*
          (assoc :positions {} :flatten-requested? false :runner-health :ok :runner-note nil)
          (abort now-ms (if nothing-open? note nothing-held-text)))

      :else
      (-> run*
          (cond-> (>= passes flatten-pass-limit) (attention/note-flatten-exhausted now-ms flatten-pass-limit))
          (assoc :flatten-requested? (< passes flatten-pass-limit)
                 :runner-health (cond refused :send-refused error :send-error read :ok :else :read-error)
                 :runner-note (cond refused (str "flatten: refused (" (name refused) ")")
                                    error (str "flatten: " error)
                                    (nil? read) "flatten: the account could not be read after the sends"
                                    :else nil))
          (cycle/log-step :flatten :residual now-ms
                          (str (cond refused (str "flatten refused (" (name refused) ")")
                                     error (str "flatten failed: " error)
                                     read (str (count held) " positions still open")
                                     :else "the account could not be read")
                               " after flatten pass " passes
                               (if (< passes flatten-pass-limit) "; another pass follows" "; press Flatten again")))))))

(defn reconcile-commit
  "What the journal should hold after a commit of `incoming`, given the run
  the journal holds now: `{:run run}` or `{:refused reason}`. A tab
  commits from its own projection, which may be behind another tab's, so a
  run that has ended is never written again, a run is never moved backwards
  in state or in `:revision` (a behind commit that carries order records the
  journal lacks gives them to the journal's run instead), a Flatten press
  (`press?`) is applied to the journal's run whenever no request is pending
  there, the flatten latch and the pass count of a pending request are
  carried forward, and order records the journal has are kept. Every
  accepted commit takes the next revision."
  ([journaled incoming now-ms] (reconcile-commit journaled incoming now-ms false))
  ([journaled incoming now-ms press?]
  (let [revision (fn [run] (or (:revision run) 0))
        behind? (or (contracts/run-state-after? (:state journaled) (:state incoming))
                    (< (revision incoming) (revision journaled)))
        new-request? (and press? (not (true? (:flatten-requested? journaled))))
        missing-orders (apply dissoc (:orders incoming) (keys (:orders journaled)))]
    (cond
      (nil? journaled)
      {:run (assoc incoming :revision 1)}

      (contracts/terminal-run-state? (:state journaled))
      {:refused :run/ended}

      new-request?
      {:run (assoc (request-flatten journaled now-ms) :revision (inc (revision journaled)))}

      (and behind? (seq missing-orders))
      {:run (-> journaled
                (update :orders merge missing-orders)
                (assoc :revision (inc (revision journaled))))}

      behind?
      {:refused :run/stale}

      :else
      {:run (cond-> (-> incoming
                        (update :orders #(merge % (:orders journaled)))
                        (assoc :revision (inc (revision journaled))
                               :flatten-passes (if (and (true? (:flatten-requested? incoming))
                                                        (false? (:flatten-requested? journaled)))
                                                 (or (:flatten-passes incoming) 0)
                                                 (max (or (:flatten-passes incoming) 0) (or (:flatten-passes journaled) 0)))))
              (and (flatten-latched? journaled) (not (flatten-latched? incoming)))
              (assoc :flatten-requested-at-ms (:flatten-requested-at-ms journaled)
                     :flatten-active-at-ms (:flatten-active-at-ms journaled)
                     :flatten-requested? (and (not (contracts/terminal-run-state? (:state incoming)))
                                              (true? (:flatten-requested? journaled)))))}))))
