(ns hyperopen.portfolio.optimizer.actions.universe-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.common :as action-common]
            [hyperopen.portfolio.optimizer.actions.universe :as universe-actions]
            [hyperopen.portfolio.optimizer.application.engine.context :as engine-context]
            [hyperopen.portfolio.optimizer.application.instrument-labels :as instrument-labels]
            [hyperopen.portfolio.optimizer.application.request-builder :as request-builder]
            [hyperopen.portfolio.optimizer.application.view-model.rebalance :as rebalance]))

(def ^:private bases
  ["BTC" "ETH" "SOL" "HYPE"])

(def ^:private blocklist-path
  [:portfolio :optimizer :draft :constraints :blocklist])

(def ^:private unrelated-ids
  ["perp:ZZZ" "vault:0xdead" "spot:PURR"])

(defn- instrument-spec-gen
  [market-gen base]
  (gen/hash-map :base (gen/return base)
                :market market-gen
                :id-form (gen/elements [:canonical :hl])
                :key-alias? gen/boolean
                :local-alias? gen/boolean
                :blocked-alias (gen/one-of [(gen/return nil) (gen/choose 0 3)])
                :allowed-alias (gen/one-of [(gen/return nil) (gen/choose 0 3)])
                :target-weight (gen/fmap #(/ % 10) (gen/choose -5 10))
                :in-result? gen/boolean))

(defn- specs-gen
  [market-gen]
  (gen/bind (gen/fmap (comp vec distinct) (gen/vector (gen/elements bases) 1 4))
            (fn [chosen] (apply gen/tuple (map (partial instrument-spec-gen market-gen) chosen)))))

(def ^:private universe-specs-gen
  (specs-gen (gen/elements [:perp :spot])))

(def ^:private perp-specs-gen
  (specs-gen (gen/return :perp)))

(defn- canonical-id
  [{:keys [market base]}]
  (str (name market) ":" base))

(defn- instrument
  [{:keys [market base id-form key-alias? local-alias?] :as spec}]
  (cond-> {:instrument-id (case id-form
                            :canonical (canonical-id spec)
                            :hl (str "hl:" (canonical-id spec)))
           :market-type market
           :coin base}
    key-alias? (assoc :key (str "mk:" base))
    local-alias? (assoc :local-instrument-id (str "local:" base))))

(defn- aliases
  [{:keys [base key-alias? local-alias?] :as spec}]
  (vec (distinct (cond-> [(:instrument-id (instrument spec)) (canonical-id spec)]
                   key-alias? (conj (str "mk:" base))
                   local-alias? (conj (str "local:" base))))))

(defn- blocked-alias
  [spec]
  (when-let [idx (:blocked-alias spec)]
    (let [candidates (aliases spec)]
      (nth candidates (mod idx (count candidates))))))

(defn- blocklist-for
  [specs unrelated order-seed]
  (let [entries (concat (keep blocked-alias specs) unrelated)]
    (vec (sort-by #(hash [order-seed %]) entries))))

(defn- blocked?
  [blocklist spec]
  (boolean (some (set (aliases spec)) blocklist)))

(defn- universe-state
  [specs blocklist]
  {:portfolio {:optimizer {:draft {:universe (mapv instrument specs)
                                   :constraints {:blocklist blocklist}}}}})

(defn- saved-blocklist
  [effects]
  (some (fn [[effect-id path-values]]
          (when (= :effects/save-many effect-id)
            (some (fn [[path value]] (when (= blocklist-path path) value))
                  path-values)))
        effects))

(defn- toggle
  [state alias]
  (universe-actions/toggle-portfolio-optimizer-universe-instrument-exclusion-and-run state alias))

(deftest exclusion-toggle-flips-alias-closed-membership-and-leaves-other-ids-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [specs universe-specs-gen
                               unrelated (gen/vector (gen/elements unrelated-ids) 0 2)
                               order-seed gen/nat
                               target-idx gen/nat
                               alias-idx gen/nat
                               second-alias-idx gen/nat]
                  (let [target (nth specs (mod target-idx (count specs)))
                        target-aliases (aliases target)
                        alias (nth target-aliases (mod alias-idx (count target-aliases)))
                        second-alias (nth target-aliases (mod second-alias-idx (count target-aliases)))
                        blocklist (blocklist-for specs unrelated order-seed)
                        state (universe-state specs blocklist)
                        toggled (saved-blocklist (toggle state alias))
                        others (fn [ids] (vec (remove (set target-aliases) ids)))
                        toggled-back (when toggled
                                       (saved-blocklist
                                        (toggle (assoc-in state blocklist-path toggled)
                                                second-alias)))]
                    (and (vector? toggled)
                         (= (not (blocked? blocklist target)) (blocked? toggled target))
                         (= (others blocklist) (others toggled))
                         (every? (fn [spec]
                                   (= (blocked? blocklist spec) (blocked? toggled spec)))
                                 (remove #{target} specs))
                         (if (blocked? blocklist target)
                           true
                           (= blocklist toggled-back))
                         (= [] (toggle state "perp:NOT-IN-UNIVERSE"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- closes
  [base]
  (case base
    "BTC" [100 103 101 106 108 104]
    "ETH" [50 52 51 50 55 57]
    "SOL" [20 19 22 23 21 24]
    "HYPE" [10 12 11 13 12 15]))

(def ^:private base-engine-request
  (request-builder/build-engine-request
   {:draft {:id "alias-blocklist-property"
            :universe (mapv (fn [base] {:instrument-id (str "perp:" base)
                                        :market-type :perp
                                        :coin base})
                            bases)
            :objective {:kind :minimum-variance}
            :return-model {:kind :historical-mean}
            :risk-model {:kind :sample-covariance}
            :constraints {:long-only? true :max-asset-weight 1.0}}
    :current-portfolio {:capital {:nav-usdc 10000}
                        :by-instrument {}}
    :history-data {:candle-history-by-coin
                   (into {}
                         (map (fn [base]
                                [base (mapv (fn [idx close] {:time-ms (* 100 idx) :close (str close)})
                                            (range)
                                            (closes base))]))
                         bases)
                   :funding-history-by-coin {}}
    :market-cap-by-coin {}
    :as-of-ms 1000
    :stale-after-ms 86400000}))

(defn- allowed-alias
  [spec]
  (when-let [idx (:allowed-alias spec)]
    (let [candidates (aliases spec)]
      (nth candidates (mod idx (count candidates))))))

(defn- optimization-context-for
  [universe allowlist blocklist]
  (engine-context/optimization-context
   (cond-> (-> base-engine-request
               (assoc :universe universe)
               (assoc-in [:constraints :blocklist] blocklist))
     allowlist (assoc-in [:constraints :allowlist] allowlist))))

(defn- active-specs
  [specs allowlist blocklist]
  (filter (fn [spec]
            (and (or (nil? allowlist)
                     (some (set (aliases spec)) allowlist))
                 (not (blocked? blocklist spec))))
          specs))

(defn- square-of-size?
  [n matrix]
  (and (= n (count matrix))
       (every? #(= n (count %)) matrix)))

(deftest engine-drops-blocklisted-instruments-whatever-alias-the-blocklist-holds-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [specs perp-specs-gen
                               unrelated (gen/vector (gen/elements unrelated-ids) 0 2)
                               order-seed gen/nat]
                  (let [blocklist (blocklist-for specs unrelated order-seed)
                        active (active-specs specs nil blocklist)
                        expected-ids (mapv canonical-id active)
                        context (optimization-context-for (mapv instrument specs) nil blocklist)
                        risk (:risk-result context)
                        removed-risk (when (seq active)
                                       (:risk-result
                                        (optimization-context-for (mapv instrument active) nil [])))]
                    (and (= expected-ids (:instrument-ids risk))
                         (square-of-size? (count expected-ids) (:covariance risk))
                         (if (seq active)
                           (and (= expected-ids (:instrument-ids (:encoded context)))
                                (= (:instrument-ids removed-risk) (:instrument-ids risk))
                                (= (:covariance removed-risk) (:covariance risk)))
                           true)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest engine-active-ids-keep-exactly-the-allowed-unblocked-instruments-by-alias-property-test
  (let [active-instrument-ids #'engine-context/active-instrument-ids
        history-ids (mapv #(str "perp:" %) bases)
        result (tc/quick-check
                150
                (prop/for-all [specs perp-specs-gen
                               unrelated (gen/vector (gen/elements unrelated-ids) 0 2)
                               use-allowlist? gen/boolean
                               order-seed gen/nat]
                  (let [blocklist (blocklist-for specs unrelated order-seed)
                        allowlist (when use-allowlist? (vec (keep allowed-alias specs)))
                        request (cond-> {:universe (mapv instrument specs)
                                         :constraints {:blocklist blocklist}}
                                  allowlist (assoc-in [:constraints :allowlist] allowlist))]
                    (= (mapv canonical-id (active-specs specs allowlist blocklist))
                       (active-instrument-ids request history-ids)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- rows-for-instrument
  [model spec]
  (filter #(contains? (set (aliases spec)) (:instrument-id %)) (:rows model)))

(deftest rebalance-shows-one-sell-to-zero-row-per-excluded-instrument-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [specs universe-specs-gen
                               unrelated (gen/vector (gen/elements unrelated-ids) 0 2)
                               order-seed gen/nat]
                  (let [blocklist (blocklist-for specs unrelated order-seed)
                        in-result (filter :in-result? specs)
                        result-ids (mapv canonical-id in-result)
                        model (rebalance/target-exposure-table-model
                               {:instrument-ids result-ids
                                :current-weights (vec (repeat (count result-ids) 0))
                                :target-weights (mapv :target-weight in-result)
                                :labels-by-instrument (zipmap result-ids (map :base in-result))
                                :rebalance-preview {:capital-usd 10000}}
                               {:draft {:universe (mapv instrument specs)
                                        :constraints {:blocklist blocklist}}})]
                    (every? (fn [spec]
                              (let [rows (rows-for-instrument model spec)
                                    row (first rows)]
                                (cond
                                  (blocked? blocklist spec)
                                  (and (= 1 (count rows))
                                       (true? (:excluded? row))
                                       (zero? (:target-weight row))
                                       (= "sell to 0" (:status-label row)))

                                  (:in-result? spec)
                                  (and (= 1 (count rows))
                                       (false? (:excluded? row))
                                       (= (:target-weight spec) (:target-weight row)))

                                  :else
                                  (empty? rows))))
                            specs))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest result-ids-take-the-coin-label-of-their-aliased-universe-instrument-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [specs universe-specs-gen
                               alias-idxs (gen/vector gen/nat 4)]
                  (let [requested (map (fn [spec idx]
                                         (let [candidates (aliases spec)]
                                           (nth candidates (mod idx (count candidates)))))
                                       specs
                                       alias-idxs)
                        labels (instrument-labels/labels-by-instrument (mapv instrument specs)
                                                                       requested)]
                    (= (zipmap requested (map :base specs)) labels))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest every-alias-resolves-to-its-own-universe-instrument-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [specs universe-specs-gen
                               unrelated (gen/elements (conj unrelated-ids "BTC" "hl:BTC"))]
                  (let [universe (mapv instrument specs)
                        state {:portfolio {:optimizer {:draft {:universe universe}}}}]
                    (and (every? (fn [spec]
                                   (every? (fn [alias]
                                             (and (action-common/instrument-present? universe alias)
                                                  (= (instrument spec)
                                                     (action-common/find-instrument universe alias))
                                                  (= (:market spec)
                                                     (action-common/instrument-market-type state alias))))
                                           (aliases spec)))
                                 specs)
                         (not (action-common/instrument-present? universe unrelated))
                         (nil? (action-common/instrument-market-type state unrelated))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
