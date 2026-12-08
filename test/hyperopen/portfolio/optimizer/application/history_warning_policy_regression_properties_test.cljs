(ns hyperopen.portfolio.optimizer.application.history-warning-policy-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.history-loader.api-v2.alignment :as api-v2-alignment]
            [hyperopen.portfolio.optimizer.application.history-warning-policy :as warning-policy]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]))

(def ^:private status-by-code
  {:missing-history-coin :missing
   :missing-candle-history :missing
   :missing-return-history :missing
   :missing-vault-address :missing
   :missing-vault-history :missing
   :missing-native-risk-history :missing
   :identity-ambiguous :missing
   :insufficient-candle-history :insufficient
   :insufficient-return-history :insufficient
   :insufficient-vault-history :insufficient
   :insufficient-common-history :insufficient
   :excluded-from-alignment :loaded-but-misaligned
   :stale-history :stale
   :source-fetch-failed :stale
   :instrument-kind-mismatch :rejected
   :proxy-mapping-unapproved :rejected
   :proxy-validation-failed :rejected
   :rejected :rejected
   :validation-failed :rejected})

(def ^:private status-free-codes
  [:funding-history-missing :history-assumption-required :history-assumption-incomplete
   :extreme-return-observation :unknown-code])

(def ^:private status-rank
  {:stale 0
   :stale-critical 1
   :loaded-but-misaligned 2
   :insufficient 3
   :missing 4
   :rejected 5})

(defn- stale-critical?
  [warning]
  (or (contains? #{"error" :error} (:severity warning))
      (let [age (get-in warning [:details :serve-age-days])]
        (and (number? age) (>= age 7)))))

(defn- model-status
  [warning]
  (let [status (get status-by-code (:code warning))]
    (cond
      (:forgiven? warning) nil
      (and (= :stale status) (stale-critical? warning)) :stale-critical
      :else status)))

(defn- model-strongest-status-by-id
  [warnings]
  (->> warnings
       (filter :instrument-id)
       (keep (fn [warning]
               (when-let [status (model-status warning)]
                 [(:instrument-id warning) status])))
       (group-by first)
       (into {}
             (map (fn [[id pairs]]
                    [id (apply max-key status-rank (map second pairs))])))))

(def ^:private id-pool
  ["perp:BTC" "perp:STRK" "perp:POL"])

(def ^:private warning-gen
  (gen/let [code (gen/elements (into (vec (keys status-by-code)) status-free-codes))
            instrument-id (gen/elements (conj id-pool nil))
            severity (gen/elements [nil "warning" "error" :error])
            serve-age-days (gen/elements [nil 0 3 6 7 30])
            forgiven? (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])]
    (cond-> {:code code}
      instrument-id (assoc :instrument-id instrument-id)
      severity (assoc :severity severity)
      serve-age-days (assoc :details {:serve-age-days serve-age-days})
      forgiven? (assoc :forgiven? true))))

(deftest strongest-status-is-order-independent-maximum-by-severity-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[warnings shuffled] (gen/bind (gen/vector warning-gen 0 12)
                                                             (fn [warnings]
                                                               (gen/tuple (gen/return warnings)
                                                                          (gen/shuffle warnings))))]
                  (let [status (warning-policy/strongest-warning-status-by-id warnings)]
                    (and (= (model-strongest-status-by-id warnings) status)
                         (= status (warning-policy/strongest-warning-status-by-id shuffled))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest readiness-history-status-resolves-warnings-by-severity-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [warnings (gen/vector warning-gen 1 12)]
                  (let [readiness {:request {:requested-universe (mapv (fn [id] {:instrument-id id}) id-pool)
                                             :universe []
                                             :warnings warnings}}
                        expected (model-strongest-status-by-id warnings)
                        statuses (setup-readiness/history-status-by-instrument readiness)]
                    (every? (fn [[id status]] (= status (get statuses id)))
                            expected))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest forgiven-warning-never-drives-a-history-status-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [warnings (gen/vector warning-gen 1 10)]
                  (let [forgiven (mapv #(assoc % :forgiven? true) warnings)]
                    (and (every? #(nil? (warning-policy/warning-history-status %)) forgiven)
                         (= {} (warning-policy/strongest-warning-status-by-id forgiven))
                         (every? (fn [warning]
                                   (= (model-status (dissoc warning :forgiven?))
                                      (warning-policy/warning-history-status (dissoc warning :forgiven?))))
                                 warnings)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private blocking-codes
  #{:missing-history-coin :missing-candle-history :missing-return-history
    :insufficient-candle-history :insufficient-return-history :missing-vault-address
    :missing-vault-history :insufficient-vault-history :insufficient-common-history
    :missing-native-risk-history :identity-ambiguous :instrument-kind-mismatch
    :proxy-mapping-unapproved :proxy-validation-failed :validation-failed
    :history-assumption-required :history-assumption-incomplete})

(def ^:private assumption-codes
  #{:history-assumption-required :history-assumption-incomplete})

(defn- model-blocking-warnings
  [requested-ids aligned-ids warnings]
  (let [missing-ids (set (remove (set aligned-ids) requested-ids))
        candidates (filter (fn [warning]
                             (and (not (:forgiven? warning))
                                  (or (contains? missing-ids (:instrument-id warning))
                                      (contains? blocking-codes (:code warning)))))
                           warnings)
        assumption-ids (set (keep (fn [warning]
                                    (when (assumption-codes (:code warning))
                                      (:instrument-id warning)))
                                  candidates))]
    (vec (remove (fn [warning]
                   (and (contains? assumption-ids (:instrument-id warning))
                        (not (assumption-codes (:code warning)))))
                 candidates))))

(deftest forgiven-warnings-never-block-a-run-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [warnings (gen/vector warning-gen 0 10)
                               aligned-ids (gen/fmap #(vec (take 2 %)) (gen/shuffle id-pool))]
                  (let [request {:universe (mapv (fn [id] {:instrument-id id}) aligned-ids)
                                 :warnings warnings}
                        requested (mapv (fn [id] {:instrument-id id}) id-pool)
                        blocking (#'setup-readiness/blocking-history-warnings requested request)]
                    (and (not-any? :forgiven? blocking)
                         (= (model-blocking-warnings id-pool aligned-ids warnings)
                            (mapv #(dissoc % :message) blocking))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private calendar
  (mapv #(* 86400000 (+ 20000 %)) (range 10)))

(defn- series-points
  []
  (mapv (fn [idx]
          {:time-ms (nth calendar idx)
           :close (+ 100 idx)
           :return (when (pos? idx) 0.01)})
        (range (count calendar))))

(def ^:private member-gen
  (gen/let [lineage-kind (gen/elements [:native :vault-derived :proxy])
            quality-status (gen/elements [nil :ok :failed :rejected])
            proxy-warning-code (gen/elements [nil :proxy-validation-failed :proxy-mapping-unapproved])
            warning-id-kind (gen/elements [:backend :local])
            stale? gen/boolean]
    {:lineage-kind lineage-kind
     :quality-status quality-status
     :proxy-warning-code proxy-warning-code
     :warning-id-kind warning-id-kind
     :stale? stale?}))

(def ^:private alignment-scenario-gen
  (gen/let [members (gen/vector member-gen 3)
            ids (gen/shuffle id-pool)]
    (zipmap ids members)))

(defn- own-usable?
  [{:keys [lineage-kind quality-status]}]
  (and (contains? #{:native :vault-derived} lineage-kind)
       (not (contains? #{:failed :rejected} quality-status))))

(defn- scenario-alignment
  [scenario]
  (let [warning-target (fn [id {:keys [warning-id-kind]}]
                         (if (= :backend warning-id-kind) (str "hl:" id) id))]
    (api-v2-alignment/align-api-v2-history-inputs
     {:universe (mapv (fn [id]
                        {:instrument-id id
                         :market-type :perp
                         :coin (subs id 5)
                         :optimizer-history/instrument-id (str "hl:" id)})
                      (keys scenario))
      :api-v2-history
      {:status :partial
       :common-calendar calendar
       :return-calendar (vec (rest calendar))
       :aligned-returns-by-instrument (into {}
                                            (map (fn [id]
                                                   [id {:returns (vec (repeat (dec (count calendar)) 0.01))}]))
                                            (keys scenario))
       :series-by-instrument (into {}
                                   (map (fn [[id member]]
                                          [id (cond-> {:instrument-id (str "hl:" id)
                                                       :lineage-kind (:lineage-kind member)
                                                       :points (series-points)
                                                       :funding {:status :available :annualized-carry 0}
                                                       :warnings []}
                                                (:quality-status member)
                                                (assoc :quality {:status (:quality-status member)}))]))
                                   scenario)
       :warnings (vec (mapcat (fn [[id member]]
                                (cond-> []
                                  (:proxy-warning-code member)
                                  (conj {:code (:proxy-warning-code member)
                                         :instrument-id (warning-target id member)})
                                  (:stale? member)
                                  (conj {:code :stale-history
                                         :instrument-id (warning-target id member)})))
                              scenario))}})))

(deftest failed-proxy-extension-excludes-only-assets-without-usable-own-history-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [scenario alignment-scenario-gen]
                  (let [aligned (scenario-alignment scenario)
                        expected-excluded (set (keep (fn [[id member]]
                                                       (when (and (:proxy-warning-code member)
                                                                  (not (own-usable? member)))
                                                         id))
                                                     scenario))]
                    (and (= expected-excluded
                            (set (map :instrument-id (:excluded-instruments aligned))))
                         (= (set (remove expected-excluded (keys scenario)))
                            (set (map :instrument-id (:eligible-instruments aligned))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest forgiven-proxy-extension-warning-never-badges-an-aligned-asset-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [scenario alignment-scenario-gen]
                  (let [aligned (scenario-alignment scenario)
                        proxy-warnings (filter #(contains? #{:proxy-validation-failed
                                                             :proxy-mapping-unapproved}
                                                           (:code %))
                                               (:warnings aligned))
                        statuses (warning-policy/strongest-warning-status-by-id (:warnings aligned))
                        eligible-ids (map :instrument-id (:eligible-instruments aligned))]
                    (and (= (count proxy-warnings)
                            (count (filter :proxy-warning-code (vals scenario))))
                         (every? (fn [warning]
                                   (= (own-usable? (get scenario (:instrument-id warning)))
                                      (true? (:forgiven? warning))))
                                 proxy-warnings)
                         (every? #(not= :rejected (get statuses %)) eligible-ids)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private proxy-extension-codes
  #{:proxy-validation-failed :proxy-mapping-unapproved})

(defn- candle-rows
  []
  (mapv (fn [idx]
          {:t (nth calendar idx) :o 100 :h 101 :l 99 :c (+ 100 idx) :v 1})
        (range (count calendar))))

(defn- own-history-alignment
  [members {:keys [top-level-warnings?]}]
  (api-v2-alignment/align-api-v2-history-inputs
   {:universe (mapv (fn [id]
                      {:instrument-id id
                       :market-type :perp
                       :coin (subs id 5)
                       :optimizer-history/instrument-id (str "hl:" id)})
                    (keys members))
    :candle-history-by-coin (into {}
                                  (keep (fn [[id member]]
                                          (when (:candles? member)
                                            [(subs id 5) (candle-rows)])))
                                  members)
    :api-v2-history
    {:status :partial
     :common-calendar calendar
     :return-calendar (vec (rest calendar))
     :aligned-returns-by-instrument (into {}
                                          (map (fn [id]
                                                 [id {:returns (vec (repeat (dec (count calendar)) 0.01))}]))
                                          (keys members))
     :series-by-instrument (into {}
                                 (map (fn [[id member]]
                                        [id (cond-> {:instrument-id (str "hl:" id)
                                                     :lineage-kind (:lineage-kind member)
                                                     :points (if (:empty-points? member) [] (series-points))
                                                     :funding {:status :available :annualized-carry 0}
                                                     :warnings (if-let [code (:series-warning-code member)]
                                                                 [{:code code :instrument-id (str "hl:" id)}]
                                                                 [])}
                                              (:quality-status member)
                                              (assoc :quality {:status (:quality-status member)}))]))
                                 members)
     :warnings (if top-level-warnings?
                 (vec (keep (fn [[id member]]
                              (when-let [code (:top-level-code member)]
                                {:code code
                                 :instrument-id (if (= :backend (:warning-id-kind member))
                                                  (str "hl:" id)
                                                  id)}))
                            members))
                 [])}}))

(def ^:private own-usable-member-gen
  (gen/let [lineage-kind (gen/elements [:native :vault-derived])
            quality-status (gen/elements [nil :ok])
            warning-id-kind (gen/elements [:backend :local])]
    {:lineage-kind lineage-kind
     :quality-status quality-status
     :warning-id-kind warning-id-kind}))

(def ^:private gap-flagged-member-gen
  (gen/let [member own-usable-member-gen
            series-warning-code (gen/elements [nil :missing-candle-history :identity-ambiguous])
            candles? gen/boolean
            top-level-code (gen/elements [nil :proxy-validation-failed :proxy-mapping-unapproved])]
    (assoc member
           :series-warning-code series-warning-code
           :candles? candles?
           :top-level-code top-level-code)))

(defn- legacy-fallback-ids
  [aligned]
  (set (keep (fn [warning]
               (when (= :optimizer-history-api-legacy-fallback (:code warning))
                 (:instrument-id warning)))
             (:warnings aligned))))

(deftest forgivable-proxy-warning-never-changes-the-legacy-fallback-decision-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [members (gen/let [members (gen/vector gap-flagged-member-gen 3)
                                                 ids (gen/shuffle id-pool)]
                                         (zipmap ids members))]
                  (let [expected (set (keep (fn [[id member]]
                                              (when (and (:series-warning-code member) (:candles? member))
                                                id))
                                            members))]
                    (= expected
                       (legacy-fallback-ids (own-history-alignment members {:top-level-warnings? true}))
                       (legacy-fallback-ids (own-history-alignment members {:top-level-warnings? false}))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private hard-coded-member-gen
  (gen/let [member own-usable-member-gen
            empty-points? (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])
            top-level-code (gen/elements [nil :validation-failed :instrument-kind-mismatch :identity-ambiguous
                                          :proxy-validation-failed :proxy-mapping-unapproved])
            empty-series-proxy-code (gen/elements (vec proxy-extension-codes))]
    (assoc member
           :empty-points? empty-points?
           :top-level-code (if empty-points? empty-series-proxy-code top-level-code))))

(deftest proxy-extension-codes-are-forgiven-only-on-usable-own-history-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [members (gen/let [members (gen/vector hard-coded-member-gen 3)
                                                 ids (gen/shuffle id-pool)]
                                         (zipmap ids members))]
                  (let [aligned (own-history-alignment members {:top-level-warnings? true})
                        expected-excluded (set (keep (fn [[id {:keys [top-level-code empty-points?]}]]
                                                       (when (or empty-points?
                                                                 (and top-level-code
                                                                      (not (proxy-extension-codes top-level-code))))
                                                         id))
                                                     members))
                        coded-warnings (filter #(contains? #{:validation-failed :instrument-kind-mismatch
                                                             :identity-ambiguous :proxy-validation-failed
                                                             :proxy-mapping-unapproved}
                                                           (:code %))
                                               (:warnings aligned))]
                    (and (= expected-excluded
                            (set (map :instrument-id (:excluded-instruments aligned))))
                         (= (set (remove expected-excluded (keys members)))
                            (set (map :instrument-id (:eligible-instruments aligned))))
                         (every? (fn [warning]
                                   (= (and (contains? proxy-extension-codes (:code warning))
                                           (not (:empty-points? (get members (:instrument-id warning)))))
                                      (true? (:forgiven? warning))))
                                 coded-warnings)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
