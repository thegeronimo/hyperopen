(ns hyperopen.vol-range.application.grid-store-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.set :as set]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account.context :as account-context]
            [hyperopen.runtime.effect-adapters.vol-range-execution :as vre]
            [hyperopen.vol-range.application.grid-store :as grid-store]
            [hyperopen.vol-range.application.journal-records :as jr]
            [hyperopen.vol-range.application.lifecycle :as lifecycle]
            [hyperopen.vol-range.application.lifecycle-evidence :as evidence]
            [hyperopen.vol-range.infrastructure.executor :as ex]
            [hyperopen.vol-range.live-fixtures :as fx]))

(def ^:private cloids [fx/cloid-buy-0 fx/cloid-buy-1 fx/cloid-sell-0])
(def ^:private leg-sizes [5 5 4])
(def ^:private leg-sides ["B" "B" "A"])
(def ^:private op-rank {:committed 0 :sending 1 :unresolved 2 :not-sent 3 :resolved 4})

(defn- fill-row [leg-idx sz tid]
  (assoc fx/partial-fill
         :oid (+ 9000 leg-idx)
         :side (nth leg-sides leg-idx)
         :sz (str sz)
         :tid tid
         :hash (str "0x" tid)))

(defn- apply-step [grid idx [kind leg-idx n flag]]
  (case kind
    :fill (evidence/ingest-fills grid {:account-address fx/account
                                       :rows [(fill-row leg-idx n (+ 5000 idx))]
                                       :received-at-ms fx/received-at-ms})
    :reported (assoc-in grid [:legs (nth cloids leg-idx) :reported-filled-base] (str n))
    :cancel (cond-> (lifecycle/add-cancel-operation
                     grid {:operation-id (str "c" idx) :cloids [(nth cloids leg-idx)]
                           :expires-after-ms 1000 :now-ms 1700000009000})
              flag (lifecycle/mark-sending (str "c" idx) (str "att" idx) 1700000009500))))

(defn- fully-filled [grid]
  (reduce (fn [g i] (apply-step g (+ 100 i) [:fill i (nth leg-sizes i) nil])) grid (range 3)))

(def ^:private step-gen
  (gen/one-of
   [(gen/let [leg (gen/choose 0 2) n (gen/choose 1 5)] [:fill leg n nil])
    (gen/let [leg (gen/choose 0 2) n (gen/choose 0 4)] [:reported leg n nil])
    (gen/let [leg (gen/choose 0 2) flag gen/boolean] [:cancel leg nil flag])]))

(def ^:private copies-gen
  (gen/let [triples (gen/vector (gen/tuple step-gen gen/boolean gen/boolean) 0 9)]
    (let [indexed (map-indexed vector triples)
          build-copy (fn [pick]
                       (reduce (fn [g [idx [step a? b?]]]
                                 (if (pick a? b?) (apply-step g idx step) g))
                               (fx/grid) indexed))]
      {:a (build-copy (fn [a? _] a?))
       :b (build-copy (fn [_ b?] b?))})))

(defn- state-with [& grids]
  {:vol-range {:execution {:busy {} :grids (into {} (map (juxt :grid-id identity)) grids)}}})

(defn- grid-of [state] (get-in state [:vol-range :execution :grids "grid-live"]))

(defn- terminal-cloids [grid]
  (set (keep (fn [[c l]] (when (= :terminal (:order-state l)) c)) (:legs grid))))

(defn- op-ranks [grid]
  (into {} (map (fn [[k op]] [k (op-rank (:state op))])) (:operations grid)))

(defn- reported [grid cloid]
  (js/parseFloat (get-in grid [:legs cloid :reported-filled-base] "0")))

(defn- fill-keys [grid] (set (keys (:fills grid))))

(defn- keeps-evidence-of? [m & copies]
  (every? (fn [c]
            (and (set/subset? (fill-keys c) (fill-keys m))
                 (set/subset? (terminal-cloids c) (terminal-cloids m))
                 (every? (fn [cloid] (>= (reported m cloid) (reported c cloid))) cloids)
                 (every? (fn [[k r]] (>= (get (op-ranks m) k -1) r)) (op-ranks c))))
          copies))

(defn- merged [stored ours]
  (grid-of (grid-store/merge-grid-into-state (state-with stored) ours)))

(defn- evidence-summary [grid]
  {:fills (fill-keys grid)
   :terminal (terminal-cloids grid)
   :ranks (op-ranks grid)})

(deftest merged-copy-never-loses-evidence-from-either-input-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [a b]} copies-gen]
                  (keeps-evidence-of? (merged a b) a b)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest merge-into-state-is-idempotent-and-order-insensitive-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [a b]} copies-gen]
                  (let [m (merged a b)]
                    (and (= m (merged m b))
                         (= m (merged m a))
                         (= (evidence-summary m) (evidence-summary (merged b a)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest merge-into-state-touches-only-the-merged-grid-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [a b]} copies-gen]
                  (let [other (assoc (fx/grid) :grid-id "grid-other")
                        s (-> (state-with a other)
                              (assoc-in [:vol-range :execution :busy] {[:sync] true}))
                        s* (grid-store/merge-grid-into-state s b)]
                    (and (identical? other (get-in s* [:vol-range :execution :grids "grid-other"]))
                         (= {[:sync] true} (get-in s* [:vol-range :execution :busy]))
                         (identical? s (grid-store/merge-grid-into-state s nil))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-journal-sync-keeps-store-only-evidence-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [a b]} copies-gen]
                  (let [foreign-store (-> (fx/grid) (assoc :grid-id "grid-foreign")
                                          (assoc-in [:scope :account-address] "0xdef"))
                        store-only (assoc a :grid-id "grid-store-only")
                        s (state-with a store-only foreign-store)
                        gs (get-in (grid-store/merge-account-grids s "0xABC" [b foreign-store])
                                   [:vol-range :execution :grids])]
                    (and (= #{"grid-live"} (set (keys gs)))
                         (keeps-evidence-of? (get gs "grid-live") a b)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-journal-sync-ignores-a-store-copy-of-another-account-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [a b]} copies-gen]
                  (let [foreign (assoc-in a [:scope :account-address] "0xdef")
                        gs (get-in (grid-store/merge-account-grids (state-with foreign) fx/account [b])
                                   [:vol-range :execution :grids])]
                    (= b (get gs "grid-live")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest adapter-store-write-keeps-store-only-evidence-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [a b]} copies-gen]
                  (let [other (assoc (fx/grid) :grid-id "grid-other")
                        s (state-with a other)
                        s* (#'vre/put-grid s b)]
                    (and (keeps-evidence-of? (grid-of s*) a b)
                         (identical? other (get-in s* [:vol-range :execution :grids "grid-other"]))
                         (identical? s (#'vre/put-grid s nil))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- settled-now [v]
  #js {:then (fn [f]
               (let [r (f v)]
                 (if (and (object? r) (fn? (.-then r))) r (settled-now r))))})

(defn- journal-sync [state journal-grids]
  (let [store (atom state)]
    (with-redefs [ex/load! (fn [_] (settled-now {:ok? true :records []}))
                  jr/grids (fn [_ _] journal-grids)
                  account-context/active-trading-account-address (constantly fx/account)]
      (#'vre/sync-once! store))
    @store))

(deftest adapter-journal-sync-keeps-store-only-evidence-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [a b]} copies-gen]
                  (let [foreign (-> (fx/grid) (assoc :grid-id "grid-foreign")
                                    (assoc-in [:scope :account-address] "0xdef"))
                        s (state-with a (assoc a :grid-id "grid-store-only") foreign)
                        gs (get-in (journal-sync s [b foreign]) [:vol-range :execution :grids])]
                    (and (= #{"grid-live"} (set (keys gs)))
                         (keeps-evidence-of? (get gs "grid-live") a b)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private ladders-gen
  (gen/let [copies (gen/vector (gen/tuple copies-gen gen/boolean) 1 3)]
    (vec (map-indexed (fn [i [{:keys [a b]} close?]]
                        (let [gid (str "g" i)]
                          {:store (assoc (cond-> a close? fully-filled) :grid-id gid)
                           :reconciled (assoc b :grid-id gid)}))
                      copies))))

(defn- reconcile-open-merges-each-target? [ladders]
  (let [store (atom (apply state-with (map :store ladders)))
        reconciled (into {} (map (juxt (comp :grid-id :store) :reconciled)) ladders)
        targets (mapv :grid-id (grid-store/reconcile-targets @store))
        orig ex/reconcile!]
    (set! ex/reconcile! (fn [_ g] (js/Promise.resolve {:status :live :persisted? true
                                                       :grid (get reconciled (:grid-id g))})))
    (-> (#'vre/reconcile-open! store)
        (.then (fn [results]
                 (and (vector? results)
                      (= targets (mapv (comp :grid-id :grid) results))
                      (every? (fn [gid]
                                (keeps-evidence-of? (get-in @store [:vol-range :execution :grids gid])
                                                    (get reconciled gid)
                                                    (:store (first (filter #(= gid (:grid-id (:store %))) ladders)))))
                              targets))))
        (.finally (fn [] (set! ex/reconcile! orig))))))

(deftest adapter-reconcile-open-resolves-one-merged-result-per-open-ladder-property-test
  (async done
    (-> (reduce (fn [p ladders]
                  (.then p (fn [bad]
                             (or bad
                                 (.then (reconcile-open-merges-each-target? ladders)
                                        (fn [ok?] (when-not ok? ladders)))))))
                (js/Promise.resolve nil)
                (gen/sample ladders-gen 40))
        (.then (fn [bad] (is (nil? (some->> bad (mapv (comp :grid-id :store)))))))
        (.catch (fn [e] (is false (str e))))
        (.finally done))))
