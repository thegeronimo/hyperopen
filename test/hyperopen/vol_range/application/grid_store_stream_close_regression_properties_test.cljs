(ns hyperopen.vol-range.application.grid-store-stream-close-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.set :as set]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.platform :as platform]
            [hyperopen.runtime.effect-adapters.vol-range-execution :as vre]
            [hyperopen.vol-range.application.grid-store :as grid-store]
            [hyperopen.vol-range.application.lifecycle :as lifecycle]
            [hyperopen.vol-range.application.lifecycle-evidence :as evidence]
            [hyperopen.vol-range.application.monitoring-copy :as monitoring-copy]
            [hyperopen.vol-range.application.repair-model :as repair-model]
            [hyperopen.vol-range.application.snapshots :as snapshots]
            [hyperopen.vol-range.execution-actions :as execution-actions]
            [hyperopen.vol-range.infrastructure.executor :as ex]
            [hyperopen.vol-range.infrastructure.executor-place :as place]
            [hyperopen.vol-range.infrastructure.live-ingress :as ingress]
            [hyperopen.vol-range.infrastructure.reads :as reads]
            [hyperopen.vol-range.live-fixtures :as fx]))

(def ^:private leg-sizes [5 5 4])
(def ^:private leg-sides ["B" "B" "A"])

(defn- fill-row [leg-idx sz tid]
  (assoc fx/partial-fill :oid (+ 9000 leg-idx) :side (nth leg-sides leg-idx) :sz (str sz)
         :tid tid :hash (str "0x" tid)))

(defn- with-fills [grid rows]
  (evidence/ingest-fills grid {:account-address fx/account :rows rows :received-at-ms fx/received-at-ms}))

(defn- build [fills tid0]
  (with-fills (fx/grid) (map-indexed (fn [i [leg n]] (fill-row leg n (+ tid0 i))) fills)))

(defn- closing-rows [tid0]
  (map-indexed (fn [i sz] (fill-row i sz (+ tid0 i))) leg-sizes))

(def ^:private fill-gen (gen/tuple (gen/choose 0 2) (gen/choose 1 3)))

(defn- state-with [& grids]
  {:vol-range {:execution {:busy {} :grids (into {} (map (juxt :grid-id identity)) grids)}}})

(defn- grid-of [state gid] (get-in state [:vol-range :execution :grids gid]))

(defn- raw-unpersisted [state] (get-in state [:vol-range :execution :unpersisted-closes]))

(def ^:private ladder-gen
  (gen/let [kind (gen/elements [:open :stream-closes :closed-before])
            prefix (gen/vector fill-gen 0 3)
            extra (gen/vector fill-gen 0 2)
            persisted? gen/boolean]
    (let [before (cond-> (build prefix 5000) (= :closed-before kind) (with-fills (closing-rows 5100)))
          incoming (cond-> (with-fills before (map-indexed (fn [i [leg n]] (fill-row leg n (+ 5200 i))) extra))
                     (= :stream-closes kind) (with-fills (closing-rows 5300)))]
      {:before before :incoming incoming :persisted? persisted?})))

(def ^:private store-gen
  (gen/let [ladders (gen/vector ladder-gen 1 3)
            busy? (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])]
    (let [ladders (vec (map-indexed (fn [i l] (-> l
                                                  (update :before assoc :grid-id (str "g" i))
                                                  (update :incoming assoc :grid-id (str "g" i))))
                                    ladders))
          before (apply state-with (map :before ladders))
          state (reduce (fn [s l] (grid-store/merge-stream-grid s (:incoming l))) before ladders)
          newly (set (keep (fn [l] (let [gid (:grid-id (:before l))]
                                     (when (and (not (lifecycle/closed? (:before l)))
                                                (lifecycle/closed? (grid-of state gid)))
                                       gid)))
                           ladders))
          open (set (keep (fn [l] (let [gid (:grid-id (:before l))]
                                    (when-not (lifecycle/closed? (grid-of state gid)) gid)))
                          ladders))]
      {:state (cond-> state busy? (assoc-in [:vol-range :execution :busy [:reconcile-open]] true))
       :ladders ladders :newly-closed newly :targets (set/union open newly) :busy? busy?})))

(deftest stream-merge-that-closes-an-open-ladder-is-remembered-and-targeted-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state newly-closed targets]} store-gen]
                  (and (= newly-closed (grid-store/unpersisted-closes state))
                       (= targets (set (map :grid-id (grid-store/reconcile-targets state)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest background-tick-reconciles-a-ladder-the-stream-closed-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [state targets busy?]} store-gen]
                  (= (if (and (seq targets) (not busy?)) [[:effects/vol-range-execute :reconcile-open {}]] [])
                     (execution-actions/reconcile-open-vol-ladders state))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unpersisted-closes-only-name-grids-in-the-store-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [ids (gen/vector (gen/elements ["grid-live" "gone-1" "gone-2"]) 0 4)]
                  (let [s (assoc-in (state-with (fx/grid)) [:vol-range :execution :unpersisted-closes] (set ids))]
                    (= (set/intersection (set ids) #{"grid-live"}) (grid-store/unpersisted-closes s)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest journal-sync-forgets-closes-of-ladders-it-drops-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [state ladders newly-closed]} store-gen
                               keep-pick (gen/vector gen/boolean 3)]
                  (let [kept (keep-indexed (fn [i l] (when (nth keep-pick i) (:incoming l))) ladders)
                        kept-ids (set (map :grid-id kept))
                        synced (grid-store/merge-account-grids state fx/account kept)
                        resynced (grid-store/merge-account-grids synced fx/account (map :incoming ladders))]
                    (and (set/subset? (set (raw-unpersisted synced)) kept-ids)
                         (= (set/intersection newly-closed kept-ids) (set (raw-unpersisted synced)))
                         (= (set/intersection newly-closed kept-ids) (grid-store/unpersisted-closes resynced))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest note-persisted-forgets-exactly-a-persisted-closed-copy-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [persisted? gen/boolean
                               close? gen/boolean
                               tracked? gen/boolean
                               other-id (gen/elements ["grid-live" "grid-other"])]
                  (let [open (fx/grid)
                        closed (with-fills open (closing-rows 5100))
                        grid (assoc (if close? closed open) :grid-id other-id)
                        s (cond-> (state-with open)
                            tracked? (assoc-in [:vol-range :execution :unpersisted-closes] #{"grid-live"}))
                        s* (grid-store/note-persisted s {:persisted? persisted? :grid grid})
                        forgotten? (and tracked? persisted? close? (= "grid-live" other-id))]
                    (if forgotten?
                      (= #{} (raw-unpersisted s*))
                      (= s s*)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest adapter-finish-forgets-a-close-only-once-a-closed-copy-is-persisted-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [state ladders]} store-gen
                               pick (gen/choose 0 2)
                               persisted? gen/boolean
                               closed-result? gen/boolean]
                  (let [{:keys [incoming]} (nth ladders (mod pick (count ladders)))
                        gid (:grid-id incoming)
                        result-grid (if closed-result? (with-fills incoming (closing-rows 5400)) incoming)
                        store (atom state)
                        tracked? (contains? (grid-store/unpersisted-closes state) gid)]
                    (#'vre/finish! store [:refresh gid] {:status :live :persisted? persisted? :grid result-grid}
                                   :refresh)
                    (= (contains? (grid-store/unpersisted-closes @store) gid)
                       (and tracked? (not (and persisted? (lifecycle/closed? result-grid))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- observe-frame [grid rows]
  (let [store (atom (state-with grid))
        dispatched (atom [])
        orig platform/queue-microtask!]
    (ingress/reset-for-tests!)
    (ingress/install! {:dispatch! (fn [_ _ actions] (swap! dispatched conj actions))})
    (swap! @#'ingress/ingress assoc :account nil :last-hint-at-ms fx/received-at-ms)
    (set! platform/queue-microtask! (fn [g] (g)))
    (try
      (ingress/observe-user-fills! store {:channel "userFills" :data {:user fx/account :fills (vec rows)}}
                                   (+ fx/received-at-ms 100))
      {:state @store :dispatched @dispatched}
      (finally
        (set! platform/queue-microtask! orig)
        (ingress/reset-for-tests!)))))

(deftest a-fills-frame-that-closes-a-ladder-asks-for-a-reconcile-at-once-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [prefix (gen/vector fill-gen 0 4)
                               frame (gen/vector fill-gen 0 3)
                               closes? gen/boolean]
                  (let [before (build prefix 5000)
                        rows (concat (map-indexed (fn [i [leg n]] (fill-row leg n (+ 6000 i))) frame)
                                     (when closes? (closing-rows 6100)))
                        {:keys [state dispatched]} (observe-frame before rows)
                        newly? (and (not (lifecycle/closed? before))
                                    (lifecycle/closed? (grid-of state "grid-live")))]
                    (and (= (if newly? #{"grid-live"} #{}) (grid-store/unpersisted-closes state))
                         (= (if newly? [[[:actions/reconcile-open-vol-ladders]]] []) dispatched)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- run-cases [done cases check]
  (-> (reduce (fn [p c]
                (.then p (fn [bad] (or bad (.then (check c) (fn [ok?] (when-not ok? c)))))))
              (js/Promise.resolve nil)
              cases)
      (.then (fn [bad] (is (nil? (some-> bad (:summary [:failing-case]))))))
      (.catch (fn [e] (is false (str e))))
      (.finally done)))

(defn- reconcile-open-case [{:keys [state ladders newly-closed targets]}]
  (let [store (atom state)
        persisted (into {} (map (fn [l] [(:grid-id (:incoming l)) (:persisted? l)])) ladders)
        reconciled (atom [])
        orig ex/reconcile!]
    (set! ex/reconcile! (fn [_ g]
                          (swap! reconciled conj (:grid-id g))
                          (js/Promise.resolve {:status (lifecycle/status g) :grid g
                                               :persisted? (get persisted (:grid-id g))})))
    (-> (#'vre/reconcile-open! store)
        (.then (fn [_]
                 (and (= targets (set @reconciled))
                      (= (count targets) (count @reconciled))
                      (= (set (remove persisted newly-closed)) (grid-store/unpersisted-closes @store)))))
        (.finally (fn [] (set! ex/reconcile! orig))))))

(deftest adapter-reconcile-open-persists-ladders-the-stream-closed-property-test
  (async done
    (run-cases done
               (map #(assoc % :summary (select-keys % [:newly-closed :targets])) (gen/sample store-gen 40))
               reconcile-open-case)))

(defn- mark-others-and-persist-their-closes [state first-id targets]
  (-> (reduce (fn [s gid] (assoc-in s [:vol-range :execution :grids gid :probe-mark] true))
              state
              (disj targets first-id))
      (update-in [:vol-range :execution :unpersisted-closes] #(set (filter #{first-id} %)))))

(defn- reconcile-open-rereads-case [{:keys [state ladders newly-closed targets]}]
  (let [store (atom state)
        persisted (into {} (map (fn [l] [(:grid-id (:incoming l)) (:persisted? l)])) ladders)
        calls (atom [])
        orig ex/reconcile!]
    (set! ex/reconcile! (fn [_ g]
                          (when (empty? @calls)
                            (swap! store mark-others-and-persist-their-closes (:grid-id g) targets))
                          (swap! calls conj g)
                          (js/Promise.resolve {:status (lifecycle/status g) :grid g
                                               :persisted? (get persisted (:grid-id g))})))
    (-> (#'vre/reconcile-open! store)
        (.then (fn [_]
                 (let [[first-call & later] @calls
                       first-id (:grid-id first-call)
                       open (set (remove #(lifecycle/closed? (grid-of state %)) targets))]
                   (if (empty? targets)
                     (empty? @calls)
                     (and (= (conj open first-id) (set (map :grid-id @calls)))
                          (= (count (conj open first-id)) (count @calls))
                          (every? :probe-mark later)
                          (= (if (and (contains? newly-closed first-id) (not (persisted first-id))) #{first-id} #{})
                             (grid-store/unpersisted-closes @store)))))))
        (.finally (fn [] (set! ex/reconcile! orig))))))

(deftest adapter-reconcile-open-reads-each-ladder-from-the-store-at-its-turn-property-test
  (async done
    (run-cases done
               (map #(assoc % :summary (select-keys % [:newly-closed :targets])) (gen/sample store-gen 40))
               reconcile-open-rereads-case)))

(def ^:private code-gen
  (gen/elements [:monitoring/stale :monitoring/resyncing :guard/scope-changed :plan/insufficient-usdc
                 :journal/unavailable "Refused" "text"]))

(defn- monitoring-kw? [x] (and (keyword? x) (= "monitoring" (namespace x))))

(deftest only-result-error-codes-count-as-a-monitoring-refusal-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [errors (gen/vector code-gen 0 3)
                               error (gen/one-of [(gen/return nil) (gen/return "Refused")
                                                  (gen/vector code-gen 1 3)])]
                  (let [r (cond-> {:error error} (seq errors) (assoc :errors errors))]
                    (and (= (boolean (some monitoring-kw? errors)) (monitoring-copy/monitoring-refusal? r))
                         (= (filterv keyword? errors) (#'repair-model/result-codes r))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private clean-live {:execution-enabled? true :read-only? false :agent-ready? true :input {:scope fx/scope}})

(def ^:private guard-case-gen
  (gen/let [first-live (gen/frequency [[3 (gen/return clean-live)]
                                       [1 (gen/return (assoc clean-live :execution-enabled? false))]
                                       [1 (gen/return (assoc clean-live :monitoring-blocker :monitoring/stale))]])
            second-live (gen/elements [clean-live (assoc clean-live :monitoring-blocker :monitoring/resyncing)])
            journal-ok? (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])
            cancel? (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])
            check (gen/frequency [[3 (gen/return {:ok? true})]
                                  [1 (gen/return {:ok? false :errors [:plan/insufficient-usdc :guard/book-stale]})]])]
    {:first-live first-live :second-live second-live :journal-ok? journal-ok? :cancel? cancel? :check check
     :summary [(:monitoring-blocker first-live) (:execution-enabled? first-live) (:monitoring-blocker second-live)
               journal-ok? cancel? (:ok? check)]}))

(defn- stub-guard-reads! [{:keys [journal-ok? cancel?]}]
  (let [orig [ex/load! ex/stored-grid ex/persist-grid! reads/read-account-snapshot! reads/read-book!
              reads/with-book-mid snapshots/account-snapshot-from-read]]
    (set! ex/load! (fn [_] (js/Promise.resolve {:ok? journal-ok? :records []})))
    (set! ex/stored-grid (fn [_ _] (when cancel? {:cancel-requested-at-ms 1})))
    (set! ex/persist-grid! (fn [_ g _] (js/Promise.resolve {:ok? true :grid g})))
    (set! reads/read-account-snapshot! (fn [_ _] (js/Promise.resolve {:complete? true})))
    (set! reads/read-book! (fn [_ _] (js/Promise.resolve {:complete? false})))
    (set! reads/with-book-mid (fn [r _] r))
    (set! snapshots/account-snapshot-from-read (fn [& _] {:status :ready}))
    (fn []
      (let [[load stored persist account book mid snapshot] orig]
        (set! ex/load! load)
        (set! ex/stored-grid stored)
        (set! ex/persist-grid! persist)
        (set! reads/read-account-snapshot! account)
        (set! reads/read-book! book)
        (set! reads/with-book-mid mid)
        (set! snapshots/account-snapshot-from-read snapshot)))))

(defn- guarded-send-case [{:keys [first-live second-live journal-ok? cancel? check] :as c}]
  (let [lives (atom [first-live])
        verdict (atom ::none)
        restore! (stub-guard-reads! c)
        deps {:live! (fn [] (let [l (first @lives)] (reset! lives [second-live]) l))
              :random-id! (fn [p] (str p "-1"))
              :now-ms! (constantly 1700000010000)
              :post-info! (fn [& _] (js/Promise.resolve nil))
              :send! (fn [_ {:keys [before-send!]}]
                       (.then (js/Promise.resolve (before-send! nil))
                              (fn [v]
                                (reset! verdict v)
                                (if (true? v)
                                  {:delivery :unknown :phase :http :error "timeout"}
                                  {:delivery :not-sent :phase :final-guard :error (str "Refused: " (pr-str v))}))))}
        refused? (or (not= clean-live first-live) (not journal-ok?) cancel? (not (:ok? check))
                     (not= clean-live second-live))]
    (-> (#'place/send-and-record! deps {:grid (fx/grid :pending) :operation-id "op" :legs []
                                        :action {:type "order" :orders []} :scope fx/scope :expires-after 1
                                        :check (fn [_] check)})
        (.then (fn [result]
                 (let [v @verdict]
                   (and (= refused? (not (true? v)))
                        (if refused?
                          (and (= (vec v) (:errors result))
                               (= (boolean (some monitoring-kw? v)) (monitoring-copy/monitoring-refusal? result)))
                          (not (contains? result :errors)))))))
        (.finally restore!))))

(deftest a-final-guard-refusal-carries-its-codes-in-the-result-errors-property-test
  (async done
    (run-cases done (gen/sample guard-case-gen 60) guarded-send-case)))
