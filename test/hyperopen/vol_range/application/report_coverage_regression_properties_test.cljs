(ns hyperopen.vol-range.application.report-coverage-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.vol-range.application.report-coverage :as coverage]
            [hyperopen.vol-range.contracts :as contracts]
            [hyperopen.vol-range.domain.report-intervals :as iv]
            [hyperopen.vol-range.infrastructure.report-executor :as report-executor]))

(def ^:private settle (:read-settle-ms contracts/report-policy))
(def ^:private skew (:boundary-skew-ms contracts/report-policy))
(def ^:private account "0xabc")
(def ^:private network :hyperliquid-mainnet)

(defn- read-of [{:keys [rows complete? reason r]}]
  {:rows rows :complete? complete? :reason reason :requested-at-ms r :received-at-ms (+ r 200) :error nil})

(defn- fills-deltas [rd start tokens]
  (coverage/fills-read->coverage {:read rd :start-ms start :base-token-ids tokens
                                  :network network :account-address account}))

(defn- ledger-deltas [rd start tokens]
  (coverage/ledger-read->coverage {:read rd :start-ms start :base-token-ids tokens}))

(defn- row [i time] {:coin "@9001" :time time :tid i :oid i :px "1" :sz "1" :side "B"})

(def ^:private gen-start (gen/choose 0 1000000))

(def ^:private gen-cut-reason
  (gen/elements [:fills/page-cap :fills/no-progress]))

(def ^:private gen-row-times (gen/vector (gen/choose 0 1100000) 0 6))

(defn- reason-code [reason]
  (if (= "page-cap" (name reason)) :coverage/page-cap :coverage/no-progress))

(deftest complete-read-proves-up-to-the-settle-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [start gen-start span (gen/choose -10000 1000000) times gen-row-times
                               stream (gen/elements [:fills :ledger])]
                  (let [r (+ start span)
                        rd (read-of {:rows (vec (map-indexed row times)) :complete? true :r r})
                        deltas (if (= :fills stream) (fills-deltas rd start #{"9001"}) (ledger-deltas rd start #{"9001"}))
                        end (- r settle)]
                    (= [{:stream stream :base-token-id "9001"
                         :complete (if (> end start) [[start end]] []) :failure nil}]
                       deltas))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest read-cut-by-page-cap-or-no-progress-proves-up-to-its-newest-row-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [start gen-start span (gen/choose 0 1000000) times gen-row-times reason gen-cut-reason
                               stream (gen/elements [:fills :ledger])]
                  (let [r (+ start span)
                        reason (if (= :fills stream) reason (keyword "ledger" (name reason)))
                        rd (read-of {:rows (vec (map-indexed row times)) :complete? false :reason reason :r r})
                        [delta :as deltas] (if (= :fills stream) (fills-deltas rd start #{"9001"}) (ledger-deltas rd start #{"9001"}))
                        newest (when (seq times) (apply max times))
                        covered-to (if (and newest (> newest start)) newest start)]
                    (and (= 1 (count deltas))
                         (= (if (and newest (> newest start)) [[start newest]] []) (:complete delta))
                         (every? (fn [[_ b]] (<= b (or newest start))) (:complete delta))
                         (= (reason-code reason) (get-in delta [:failure :reason]))
                         (= covered-to (get-in delta [:failure :from-ms]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest failed-read-proves-nothing-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [start gen-start span (gen/choose 0 1000000) times gen-row-times
                               reason (gen/elements [nil :fills/error :other])]
                  (let [r (+ start span)
                        rd (read-of {:rows (vec (map-indexed row times)) :complete? false :reason reason :r r})
                        [delta] (fills-deltas rd start #{"9001"})]
                    (and (= [] (:complete delta))
                         (= :coverage/read-error (get-in delta [:failure :reason]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private small-retention-count 40)

(defn- retention-rows [n oldest step duplicate-last?]
  (let [rows (mapv #(row % (+ oldest (* % step))) (range n))]
    (if duplicate-last? (conj (pop rows) (first rows)) rows)))

(deftest retention-limited-read-proves-what-follows-its-oldest-row-property-test
  (with-redefs [contracts/report-policy (assoc contracts/report-policy :venue-fill-retention-count small-retention-count)]
    (let [result (tc/quick-check
                  150
                  (prop/for-all [start gen-start offset (gen/choose -2 50) step (gen/choose 1 3)
                                 n (gen/choose (- small-retention-count 2) (+ small-retention-count 2))
                                 tail (gen/choose 6000 100000) duplicate? gen/boolean
                                 cut? gen/boolean]
                    (let [oldest (+ start offset)
                          rows (retention-rows n oldest step duplicate?)
                          newest (apply max (map :time rows))
                          r (+ newest tail)
                          rd (read-of (if cut?
                                        {:rows rows :complete? false :reason :fills/page-cap :r r}
                                        {:rows rows :complete? true :r r}))
                          deltas (fills-deltas rd start #{"9001"})
                          retained? (>= (if duplicate? (dec n) n) small-retention-count)
                          from (if retained? (max start (inc oldest)) start)
                          end (if cut? newest (- r settle))
                          lost (filter :permanent? (keep :failure deltas))
                          proven (apply iv/union (map :complete deltas))]
                      (and (= (if (and retained? (> from start)) [[start from]] [])
                              (mapv (juxt :from-ms :to-ms) lost))
                           (every? #(= :coverage/retention (:reason %)) lost)
                           (= (if (> end from) [[from end]] []) proven)
                           (empty? (iv/intersect proven (map (juxt :from-ms :to-ms) lost)))))))]
      (is (true? (:pass? result)) (pr-str (:shrunk result))))))

(def ^:private gen-interval
  (gen/let [a (gen/choose 0 60) len (gen/choose 1 20)] [a (+ a len)]))

(def ^:private gen-delta
  (gen/let [complete (gen/vector gen-interval 0 3)
            failure (gen/frequency
                     [[2 (gen/return nil)]
                      [2 (gen/let [[a b] gen-interval] {:from-ms a :to-ms b :reason :coverage/page-cap :at-ms 1})]
                      [3 (gen/let [[a b] gen-interval] {:from-ms a :to-ms b :reason :coverage/retention :permanent? true :at-ms 1})]])]
    {:stream :fills :base-token-id "9001" :complete (iv/normalize complete) :failure failure}))

(defn- in? [ivs t] (boolean (some (fn [[a b]] (and (<= a t) (< t b))) ivs)))

(defn- lost-points [failures t]
  (boolean (some #(and (:permanent? %) (<= (:from-ms %) t) (< t (:to-ms %))) failures)))

(deftest merge-coverage-never-proves-lost-time-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [deltas (gen/vector gen-delta 1 8)]
                  (let [steps (reductions (fn [rec d] (coverage/merge-coverage rec d {:account-address account :now-ms 1}))
                                          nil deltas)
                        steps (rest steps)
                        points (range 0 90)]
                    (and (every? (fn [[i rec]]
                                   (let [failures (keep :failure (take (inc i) deltas))
                                         prior (take (inc i) deltas)]
                                     (every? (fn [t]
                                               (= (boolean (some (fn [[j d]]
                                                                   (and (in? (:complete d) t)
                                                                        (not (lost-points (keep :failure (take (inc j) deltas)) t))))
                                                                 (map-indexed vector prior)))
                                                  (iv/contains-point? (:complete rec) t)))
                                             points)))
                                 (map-indexed vector steps))
                         (let [first-rec (first steps)]
                           (empty? (iv/intersect (:complete first-rec) (coverage/lost-intervals first-rec))))
                         (every? (fn [[prev nxt]]
                                   (every? #(or (not (iv/contains-point? (:complete prev) %))
                                                (iv/contains-point? (:complete nxt) %))
                                           points))
                                 (map vector steps (rest steps)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private gen-record
  (gen/let [complete (gen/vector gen-interval 0 3)
            failures (gen/vector
                      (gen/let [[a b] gen-interval permanent? gen/boolean]
                        {:from-ms a :to-ms b :permanent? permanent? :reason :coverage/retention :at-ms 1})
                      0 3)]
    {:complete (iv/normalize complete) :failures failures}))

(def ^:private gen-campaign
  (gen/let [k (gen/choose 0 30) len (gen/choose 0 60)]
    {:start k :now (+ k len)}))

(defn- first-needed-point [{:keys [start now]} rec]
  (let [lost (map (juxt :from-ms :to-ms) (filter :permanent? (:failures rec)))]
    (first (filter #(and (not (in? (:complete rec) %)) (not (in? lost %))) (range start now)))))

(deftest read-start-skips-proven-and-permanently-lost-time-property-test
  (let [result (tc/quick-check
                300
                (prop/for-all [c1 gen-campaign rec1 gen-record c2 gen-campaign rec2 gen-record
                               overlap (gen/choose 0 20) now-extra (gen/choose 0 40)]
                  (let [now (+ now-extra (max (:now c1) (:now c2)))
                        camp (fn [id token {:keys [start]}] [id {:campaign-id id :t0-ms (+ start skew) :scope {:base-token-id token}}])
                        campaigns (into {} [(camp "c1" "9001" c1) (camp "c2" "9002" c2)])
                        wide (fn [c] (assoc c :now now))
                        firsts (keep identity [(first-needed-point (wide c1) rec1) (first-needed-point (wide c2) rec2)])
                        expected (max 0 (- (if (seq firsts) (apply min firsts) now) overlap))]
                    (= expected
                       (coverage/read-start {:campaigns campaigns :closures nil :coverage {"9001" rec1 "9002" rec2}
                                             :overlap overlap :now-ms now})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private gen-campaign-span
  (gen/let [start (gen/choose 0 60)
            closed-after (gen/one-of [(gen/return nil) (gen/choose 0 30)])]
    {:start start :closed-after closed-after}))

(defn- needed-points [spans now]
  (into #{} (mapcat (fn [{:keys [start closed-after]}]
                      (range start (if closed-after (min now (+ start closed-after)) now))))
        spans))

(deftest read-start-needs-only-each-campaigns-own-open-span-property-test
  (let [result (tc/quick-check
                300
                (prop/for-all [spans1 (gen/vector gen-campaign-span 1 3) rec1 gen-record
                               spans2 (gen/vector gen-campaign-span 1 3) rec2 gen-record
                               overlap (gen/choose 0 5) now-extra (gen/choose 0 30)]
                  (let [now (+ 90 now-extra)
                        entries (concat (map-indexed (fn [i s] [(str "a" i) "9001" s]) spans1)
                                        (map-indexed (fn [i s] [(str "b" i) "9002" s]) spans2))
                        campaigns (into {} (for [[id token {:keys [start]}] entries]
                                             [id {:campaign-id id :t0-ms (+ start skew) :scope {:base-token-id token}}]))
                        closures (into {} (for [[id _ {:keys [start closed-after]}] entries :when closed-after]
                                            [id {:ended-at-ms (+ start closed-after)}]))
                        first-open (fn [spans rec]
                                     (let [lost (map (juxt :from-ms :to-ms) (filter :permanent? (:failures rec)))]
                                       (first (sort (remove #(or (in? (:complete rec) %) (in? lost %))
                                                            (needed-points spans now))))))
                        firsts (keep identity [(first-open spans1 rec1) (first-open spans2 rec2)])
                        expected (max 0 (- (if (seq firsts) (apply min firsts) now) overlap))
                        coverage-by-token {"9001" rec1 "9002" rec2}]
                    (and (= expected
                            (coverage/read-start {:campaigns campaigns :closures closures :coverage coverage-by-token
                                                  :overlap overlap :now-ms now}))
                         (= expected
                            (with-redefs [contracts/report-policy (assoc contracts/report-policy :fills-overlap-ms overlap)]
                              (#'report-executor/start-for {:now-ms! (constantly now)}
                                                           {:campaigns campaigns :closures closures
                                                            :ledger {:coverage {:fills coverage-by-token}}}
                                                           nil #{"9001" "9002"} :fills)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private gen-permanent-loss
  (gen/let [[a b] gen-interval]
    {:from-ms a :to-ms b :reason :coverage/retention :permanent? true :at-ms 1}))

(def ^:private gen-transient-failure
  (gen/let [[a b] gen-interval reason (gen/elements [:coverage/page-cap :coverage/no-progress :coverage/read-error])]
    {:from-ms a :to-ms b :reason reason :at-ms 1}))

(def ^:private gen-failure-history
  (gen/let [losses (gen/vector gen-permanent-loss 1 4)
            transients (gen/vector gen-transient-failure 0 45)
            failures (gen/shuffle (vec (concat losses transients)))]
    {:losses losses :failures failures}))

(deftest permanent-losses-outlive-many-transient-failures-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [losses failures]} gen-failure-history
                               late-proof (gen/vector gen-interval 1 3)]
                  (let [deltas (concat (map (fn [f] {:stream :fills :base-token-id "9001" :complete [] :failure f}) failures)
                                       [{:stream :fills :base-token-id "9001" :complete (iv/normalize late-proof) :failure nil}])
                        rec (reduce #(coverage/merge-coverage %1 %2 {:account-address account :now-ms 1}) nil deltas)
                        lost (iv/normalize (map (juxt :from-ms :to-ms) losses))]
                    (and (= lost (coverage/lost-intervals rec))
                         (empty? (iv/intersect (:complete rec) lost))
                         (= (iv/subtract (iv/normalize late-proof) lost) (:complete rec))
                         (= (vec (take-last 20 (remove :permanent? failures)))
                            (vec (remove :permanent? (:failures rec))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private gen-unparsed-read
  (gen/let [start (gen/choose 0 1000000)
            span (gen/choose 0 1000000)
            times (gen/vector (gen/frequency [[1 (gen/return nil)] [4 (gen/choose 0 2100000)]]) 0 6)
            kind (gen/elements [:complete :fills/page-cap :fills/no-progress])
            u (gen/one-of (cond-> [(gen/return nil)]
                            (some number? times) (conj (gen/elements (filter number? times)))
                            (some nil? times) (conj (gen/return start))))]
    {:start start :r (+ start span) :times times :kind kind :u u}))

(deftest unparsed-row-ends-the-proof-for-its-own-token-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [start r times kind u]} gen-unparsed-read]
                  (let [complete? (= :complete kind)
                        rd (read-of {:rows (vec (map-indexed row times)) :complete? complete?
                                     :reason (when-not complete? kind) :r r})
                        deltas (coverage/fills-read->coverage {:read rd :start-ms start :base-token-ids #{"9001" "9002"}
                                                               :network network :account-address account
                                                               :unparsed (when u {"9001" u})})
                        by-token (into {} (map (juxt :base-token-id identity)) deltas)
                        numeric-times (filter number? times)
                        read-end (if complete? (- r settle) (when (seq numeric-times) (apply max numeric-times)))
                        cut? (and (number? u) (or (nil? read-end) (< u read-end)))
                        end (if cut? u read-end)
                        proof (fn [e] (if (and (number? e) (> e start)) [[start e]] []))]
                    (and (= 2 (count deltas))
                         (= (proof end) (:complete (by-token "9001")))
                         (= (proof read-end) (:complete (by-token "9002")))
                         (= (if cut? :coverage/unparsed-row (when-not complete? (reason-code kind)))
                            (get-in by-token ["9001" :failure :reason]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private gen-mixed-record
  (gen/let [complete (gen/vector gen-interval 0 2)
            failures (gen/vector (gen/one-of [gen-permanent-loss gen-transient-failure]) 0 6)]
    {:complete (iv/normalize complete) :failures failures}))

(defn- expected-state-at [{:keys [complete failures]} t]
  (let [containing (filter #(and (<= (:from-ms %) t) (< t (:to-ms %))) (reverse failures))
        f (or (first (filter :permanent? containing)) (first containing))]
    (cond (in? complete t) [:complete nil]
          f [:gap (:reason f)]
          :else [:partial :coverage/backfill-pending])))

(deftest stream-intervals-report-a-permanent-loss-before-any-transient-failure-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [rec gen-mixed-record from (gen/choose 0 40) len (gen/choose 1 50)]
                  (let [to (+ from len)
                        ivs (coverage/stream-intervals rec [from to])
                        at (fn [t] (first (filter #(and (<= (:from-ms %) t) (< t (:to-ms %))) ivs)))]
                    (every? (fn [t] (= (expected-state-at rec t) ((juxt :state :reason) (at t))))
                            (range from to)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unreadable-stored-rows-are-a-gap-from-the-earliest-one-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [t0 (gen/choose (+ skew 1) (+ skew 50)) len (gen/choose 1 60)
                               unreadable (gen/vector (gen/choose 0 (+ skew 120)) 0 3)]
                  (let [from (- t0 skew)
                        to (+ t0 len)
                        full {:complete [[0 (+ to 100)]] :failures []}
                        cov (coverage/campaign-coverage {:campaign {:campaign-id "c" :t0-ms t0 :scope {:base-token-id "9001"}}
                                                         :coverage {:fills full :ledger full}
                                                         :until-ms to
                                                         :unreadable (map (fn [t] {:time t}) unreadable)})
                        inside (filter #(< % to) unreadable)
                        bad-from (when (seq inside) (max from (apply min inside)))
                        expected (if bad-from
                                   (cond-> []
                                     (< from bad-from) (conj [from bad-from :complete nil])
                                     :always (conj [bad-from to :gap :storage/unreadable-rows]))
                                   [[from to :complete nil]])]
                    (= expected (mapv (juxt :from-ms :to-ms :state :reason) (:intervals cov))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
