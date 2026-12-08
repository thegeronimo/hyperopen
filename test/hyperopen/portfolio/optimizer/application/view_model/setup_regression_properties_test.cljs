(ns hyperopen.portfolio.optimizer.application.view-model.setup-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [clojure.string :as str]
            [hyperopen.portfolio.optimizer.application.view-model.setup :as setup]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.setup-context :as setup-context]
            [hyperopen.views.portfolio.optimize.setup-readiness-panel :as setup-readiness-panel]))

(def ^:private note-codes
  #{:proxy-history-used :vault-derived-history-used :funding-history-missing
    :manual-capital-base :missing-market-cap-prior :missing-current-portfolio-prior
    :excluded-from-alignment :sparse-native-history
    :optimizer-history-api-legacy-fallback})

(def ^:private downgradable-codes
  #{:stale-history :insufficient-common-history})

(def ^:private actionable-codes
  #{:source-fetch-failed :duplicate-underlying :missing-candle-history
    :validation-failed :some-unknown-code})

(def ^:private all-codes
  (vec (concat note-codes downgradable-codes actionable-codes)))

(def ^:private stale-codes
  #{:stale-history :source-fetch-failed})

(def ^:private stale-extra-gen
  (gen/one-of
   [(gen/return {})
    (gen/return {:severity "error"})
    (gen/fmap (fn [age] {:details {:serve-age-days age}}) (gen/choose 0 30))]))

(def ^:private warning-gen
  (gen/let [code (gen/elements all-codes)
            asset (gen/elements ["BTC" "ETH" "SOL" "HYPE"])
            extra stale-extra-gen]
    (merge {:code code :instrument-id (str "perp:" asset)} extra)))

(def ^:private warnings-gen
  (gen/vector warning-gen 0 15))

(def ^:private plain-downgradable-warning-gen
  (gen/let [code (gen/elements (vec downgradable-codes))
            asset (gen/elements ["BTC" "ETH" "SOL" "HYPE"])
            age (gen/one-of [(gen/return nil) (gen/choose 0 6)])]
    (cond-> {:code code :instrument-id (str "perp:" asset)}
      (and age (= :stale-history code)) (assoc :details {:serve-age-days age}))))

(defn- incident?
  [warning]
  (boolean
   (and (contains? stale-codes (:code warning))
        (or (= "error" (:severity warning))
            (>= (or (get-in warning [:details :serve-age-days]) 0) 7)))))

(defn- reference-severity
  [blocking? code group]
  (cond
    blocking? :blocking
    (and (contains? stale-codes code) (some incident? group)) :caution
    (contains? note-codes code) :info
    (contains? downgradable-codes code) :info
    :else :caution))

(defn- reference-severities
  [warnings]
  (->> (group-by :code warnings)
       (map (fn [[code group]] (reference-severity false code group)))))

(defn- ready-readiness
  [warnings refreshing?]
  {:status :ready
   :refreshing? refreshing?
   :warnings warnings})

(def ^:private idle {:status :idle})

(deftest downgradable-notes-never-count-as-issues-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [warnings (gen/vector plain-downgradable-warning-gen 1 12)]
                  (let [readiness (ready-readiness warnings false)
                        model (setup/readiness-panel-model readiness idle)
                        verdict (setup/run-verdict readiness idle)]
                    (and (= :ready (get-in model [:status :level]))
                         (zero? (get-in model [:status :issue-count]))
                         (every? #(= :info (:severity %)) (:warnings model))
                         (= :ready (:level verdict))
                         (zero? (:warning-count verdict))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest issue-count-equals-non-note-groups-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [warnings warnings-gen
                               refreshing? gen/boolean]
                  (let [model (setup/readiness-panel-model
                               (ready-readiness warnings refreshing?) idle)
                        expected (count (remove #{:info} (reference-severities warnings)))]
                    (and (= expected (get-in model [:status :issue-count]))
                         (= expected (count (remove #(= :info (:severity %))
                                                    (:warnings model))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest group-severity-matches-reference-model-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [warnings warnings-gen
                               blocking-subset (gen/vector warning-gen 0 4)]
                  (let [blocking? (boolean (seq blocking-subset))
                        readiness (cond-> (ready-readiness warnings false)
                                    blocking? (assoc :status :blocked
                                                     :blocking-warnings blocking-subset))
                        chosen (if blocking? blocking-subset warnings)
                        groups (setup/group-readiness-warnings readiness)
                        expected (into {}
                                       (map (fn [[code group]]
                                              [code (reference-severity blocking? code group)]))
                                       (group-by :code chosen))]
                    (and (= expected (into {} (map (juxt :code :severity)) groups))
                         (= (count chosen) (reduce + (map :count groups)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest groups-are-sorted-blocking-before-caution-before-info-property-test
  (let [rank {:blocking 0 :caution 1 :info 2}
        result (tc/quick-check
                150
                (prop/for-all [warnings warnings-gen
                               blocking-subset (gen/vector warning-gen 0 3)]
                  (let [readiness (cond-> (ready-readiness warnings false)
                                    (seq blocking-subset)
                                    (assoc :blocking-warnings blocking-subset))
                        ranks (map (comp rank :severity)
                                   (setup/group-readiness-warnings readiness))]
                    (= ranks (sort ranks)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest verdict-is-caution-only-when-an-actionable-group-exists-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [warnings warnings-gen]
                  (let [readiness (ready-readiness warnings false)
                        severities (reference-severities warnings)
                        issues (count (remove #{:info} severities))
                        model (setup/readiness-panel-model readiness idle)
                        verdict (setup/run-verdict readiness idle)]
                    (and (= (if (some #{:caution} severities) :caution :ready)
                            (get-in model [:status :level]))
                         (= issues (:warning-count verdict))
                         (= (if (pos? issues) :caution :ready) (:level verdict))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private card-role "portfolio-optimizer-readiness-warning")

(def ^:private notes-role "portfolio-optimizer-readiness-notes")

(defn- cards-in
  [node]
  (if node
    (hiccup/find-all-nodes node #(= card-role (get-in % [1 :data-role])))
    []))

(defn- rendered-panel-cards
  [readiness]
  (let [panel (setup-readiness-panel/readiness-panel readiness idle)
        notes (hiccup/find-by-data-role panel notes-role)
        all-cards (cards-in panel)
        folded (cards-in notes)]
    {:notes notes
     :all-severities (mapv #(get-in % [1 :data-severity]) all-cards)
     :folded-severities (mapv #(get-in % [1 :data-severity]) folded)}))

(defn- expected-notes-summary
  [n]
  (str n " data " (if (= 1 n) "note" "notes")))

(deftest only-info-cards-fold-into-collapsed-data-notes-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [warnings warnings-gen
                               blocking-subset (gen/vector warning-gen 0 3)]
                  (let [readiness (cond-> (ready-readiness warnings false)
                                    (seq blocking-subset)
                                    (assoc :status :blocked
                                           :blocking-warnings blocking-subset))
                        chosen (if (seq blocking-subset) blocking-subset warnings)
                        {:keys [notes all-severities folded-severities]}
                        (rendered-panel-cards readiness)
                        info-count (count (filter #{"info"} all-severities))]
                    (and (= (count (distinct (map :code chosen))) (count all-severities))
                         (every? #{"info"} folded-severities)
                         (= info-count (count folded-severities))
                         (if (pos? info-count)
                           (and (= :details (first notes))
                                (not (get-in notes [1 :open]))
                                (some #{(expected-notes-summary info-count)}
                                      (hiccup/collect-strings notes)))
                           (nil? notes))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private plain-actionable-warning-gen
  (gen/let [code (gen/elements [:duplicate-underlying :missing-candle-history
                                :validation-failed])
            asset (gen/elements ["BTC" "ETH" "SOL" "HYPE"])]
    {:code code :instrument-id (str "perp:" asset)}))

(deftest downgradable-cards-are-folded-while-actionable-cards-stay-expanded-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [notes (gen/vector plain-downgradable-warning-gen 1 8)
                               actionable (gen/vector plain-actionable-warning-gen 0 6)
                               order gen/boolean]
                  (let [warnings (vec (if order (concat notes actionable) (concat actionable notes)))
                        {:keys [all-severities folded-severities]}
                        (rendered-panel-cards (ready-readiness warnings false))
                        note-kinds (count (distinct (map :code notes)))
                        actionable-kinds (count (distinct (map :code actionable)))]
                    (and (= note-kinds (count folded-severities))
                         (= (+ note-kinds actionable-kinds) (count all-severities))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest plain-stale-history-detail-never-asks-for-a-refresh-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [warnings (gen/vector plain-downgradable-warning-gen 1 10)]
                  (let [groups (setup/group-readiness-warnings
                                (ready-readiness warnings false))
                        stale (first (filter #(= :stale-history (:code %)) groups))]
                    (or (nil? stale)
                        (and (string? (:detail stale))
                             (not (str/starts-with? (str/lower-case (:detail stale))
                                                    "refresh"))
                             (str/includes? (str/lower-case (:detail stale))
                                            "cached history"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private rail-btc {:instrument-id "perp:BTC" :market-type :perp :coin "BTC"})

(defn- rail-section-roles
  [objective-kind return-model-kind warnings]
  (let [aside (setup-context/context-rail
               {:state {}
                :draft {:universe [rail-btc]
                        :objective {:kind objective-kind}
                        :return-model {:kind return-model-kind}
                        :constraints {:max-asset-weight 0.5}
                        :history-assumptions {}}
                :readiness {:status :ready
                            :request {:requested-universe [rail-btc]
                                      :universe [rail-btc]
                                      :objective {:kind objective-kind}}
                            :blocking-warnings []
                            :warnings warnings}
                :snapshot {:snapshot-loaded? true}
                :preview-snapshot {:capital-ready? true :execution-ready? true :account {}}
                :run-state {:status :idle}
                :optimization-progress {:status :idle}
                :history-load-state {:status :succeeded
                                     :request-signature {:universe [rail-btc]}}
                :last-successful-run {}
                :current-result? false
                :result-path nil})]
    (vec (keep #(get-in % [1 :data-role]) (hiccup/node-children aside)))))

(defn- index-of-role
  [roles role]
  (first (keep-indexed (fn [idx r] (when (= role r) idx)) roles)))

(deftest inactive-return-views-note-sits-above-data-health-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [[objective-kind return-model-kind]
                               (gen/one-of
                                [(gen/tuple (gen/elements [:minimum-variance :equal-risk
                                                           :inverse-volatility])
                                            (gen/elements [:historical-mean :black-litterman]))
                                 (gen/tuple (gen/elements [:max-sharpe :minimum-variance])
                                            (gen/return :historical-mean))])
                               warnings warnings-gen]
                  (let [roles (rail-section-roles objective-kind return-model-kind warnings)
                        views (index-of-role roles "portfolio-optimizer-assumptions-rail")
                        health (index-of-role roles "portfolio-optimizer-trust-freshness-panel")]
                    (and (some? views) (some? health) (< views health)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
