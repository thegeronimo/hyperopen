(ns hyperopen.views.portfolio.optimize.results-diagnostics-rail-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.format :as opt-format]
            [hyperopen.views.portfolio.optimize.results-diagnostics-rail :as rail]))

(defn- double-in
  [lo hi]
  (gen/double* {:min lo :max hi :NaN? false :infinite? false}))

(def ^:private universe-size-gen
  (gen/one-of [(gen/choose 0 100) (gen/return nil) (gen/return 18)]))

(def ^:private finite-n-gen
  (double-in -5 80))

(def ^:private severity-rank {:ok 0 :caution 1 :bad 2})

(def ^:private unknown-n-gen
  (gen/elements [js/NaN js/Infinity js/-Infinity nil "3" "0.5" :x [] {}]))

(defn- caution-floor
  [universe]
  (if (and (number? universe) (pos? universe)) (* 0.25 universe) 0))

(def ^:private labelled-case-gen
  (gen/let [universe (gen/choose 0 60)
            region (gen/elements [:unknown :bad :caution :ok])
            unknown-n unknown-n-gen
            fraction (double-in 0 0.999)
            above (double-in 0 40)]
    (let [floor (caution-floor universe)
          ok-floor (max 1.5 floor)]
      (case region
        :unknown {:n unknown-n :universe universe :expected :unknown}
        :bad {:n (- 1.4999 (* 6 fraction)) :universe universe :expected :bad}
        :caution (if (> floor 1.5)
                   {:n (+ 1.5 (* fraction (- floor 1.5))) :universe universe :expected :caution}
                   {:n (+ ok-floor above) :universe universe :expected :ok})
        :ok {:n (+ ok-floor above) :universe universe :expected :ok}))))

(deftest diversification-status-classifies-each-effective-n-region-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [n universe expected]} labelled-case-gen]
                  (= expected (rail/diversification-status n universe))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))
    (is (= :bad (rail/diversification-status 0.5 18)))
    (is (= :caution (rail/diversification-status 3 18)))
    (is (= :ok (rail/diversification-status 4.5 18)))
    (is (= :unknown (rail/diversification-status js/NaN 18)))))

(deftest diversification-status-single-position-is-never-ok-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [n (double-in -5 1.4999)
                               universe universe-size-gen]
                  (= :bad (rail/diversification-status n universe))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest diversification-status-severity-monotone-in-effective-n-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [a finite-n-gen
                               b finite-n-gen
                               universe universe-size-gen]
                  (let [[lo hi] (sort [a b])]
                    (>= (severity-rank (rail/diversification-status lo universe))
                        (severity-rank (rail/diversification-status hi universe))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- trust-row-nodes
  [rail-node]
  (hiccup/find-all-nodes
   rail-node
   (fn [node]
     (and (= :div (first node))
          (contains? (hiccup/node-class-set node) "px-4")
          (contains? (hiccup/node-class-set node) "py-3")
          (contains? (hiccup/node-class-set node) "border-b")))))

(defn- trust-row-by-label
  [rail-node label]
  (some (fn [row]
          (when (some #(= label %)
                      (hiccup/collect-strings
                       (hiccup/find-first-node row #(= :span (first %)))))
            row))
        (trust-row-nodes rail-node)))

(defn- diversification-row
  [effective-n universe-size]
  (trust-row-by-label
   (rail/trust-diagnostics-rail
    {:diagnostics {:effective-n effective-n}
     :instrument-ids (mapv #(str "perp:A" %) (range universe-size))})
   "Diversification"))

(defn- status-span
  [row]
  (hiccup/find-first-node
   row
   (fn [node]
     (and (= :span (first node))
          (some #(str/starts-with? % "● ") (hiccup/direct-texts node))))))

(defn- row-subtext
  [row]
  (last (hiccup/collect-strings row)))

(def ^:private expected-status-label
  {:ok "● ok" :caution "● caution" :bad "● bad" :unknown "● unknown"})

(def ^:private expected-status-class
  {:ok "text-trading-green" :caution "text-warning" :bad "text-trading-red"
   :unknown "text-trading-muted"})

(def ^:private reassuring-ok-subtext
  (row-subtext (diversification-row 40 40)))

(deftest trust-rail-diversification-row-reflects-effective-n-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [n universe expected]} labelled-case-gen]
                  (let [row (diversification-row n universe)
                        span (status-span row)
                        subtext (row-subtext row)]
                    (and (= [(expected-status-label expected)]
                            (vec (hiccup/direct-texts span)))
                         (contains? (hiccup/node-class-set span)
                                    (expected-status-class expected))
                         (string? subtext)
                         (seq subtext)
                         (or (= :ok expected)
                             (not= reassuring-ok-subtext subtext))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))
    (is (contains? (hiccup/node-class-set (status-span (diversification-row 0.5 18)))
                   "text-trading-red"))))

(deftest trust-rail-diversification-subtext-differs-per-status-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [a labelled-case-gen
                               b labelled-case-gen]
                  (let [subtext-a (row-subtext (diversification-row (:n a) (:universe a)))
                        subtext-b (row-subtext (diversification-row (:n b) (:universe b)))]
                    (= (= (:expected a) (:expected b))
                       (= subtext-a subtext-b)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private code-gen
  (gen/elements [:stale-history :source-fetch-failed :proxy-history-used
                 :missing-candle-history :sparse-native-history :other-code]))

(def ^:private symbol-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (seq "ABCDEFGHIJKLMNOPQRSTUVWXYZ")) 2 5)))

(def ^:private prefix-gen
  (gen/elements ["perp" "spot" "xyz"]))

(def ^:private recurring-symbol-gen
  (gen/frequency [[3 (gen/elements ["HYPE" "XRP" "PAXG"])]
                  [1 symbol-gen]]))

(def ^:private namespaced-id-pattern #"(perp|spot|xyz):")

(defn- warning-gen
  [labelled?]
  (gen/let [code code-gen
            prefix prefix-gen
            sym recurring-symbol-gen
            template (gen/elements [:embedded :embedded-twice :fixed :fixed-2 :blank])]
    (let [instrument-id (str prefix ":" sym)
          message (case template
                    :embedded (str "History for " instrument-id " is stale.")
                    :embedded-twice (str instrument-id " lagged; " instrument-id " uses proxy.")
                    :fixed "Provider failed."
                    :fixed-2 "Proxy returns used."
                    :blank "")]
      (cond-> {:code code
               :instrument-id instrument-id
               :message message}
        labelled? (assoc :instrument-label sym)))))

(def ^:private labelled-warnings-gen
  (gen/vector (warning-gen true) 0 30))

(def ^:private unlabelled-warnings-gen
  (gen/vector (warning-gen false) 0 30))

(defn- base-symbol
  [instrument-id]
  (last (str/split instrument-id #":")))

(defn- rendered-warning-rows
  [warnings]
  (hiccup/find-all-nodes
   (rail/trust-diagnostics-rail {:diagnostics {:effective-n 3}
                                 :instrument-ids ["perp:A" "perp:B"]
                                 :warnings warnings})
   #(= "portfolio-optimizer-result-warning" (:data-role (hiccup/node-attrs %)))))

(defn- row-headline
  [row]
  (hiccup/find-first-node row #(= :p (first %))))

(defn- row-code-label
  [row]
  (hiccup/node-text
   (hiccup/find-first-node row #(contains? (hiccup/node-class-set %) "font-semibold"))))

(defn- row-assets
  [row]
  (some-> (hiccup/find-first-node row #(contains? (hiccup/node-class-set %) "ml-2"))
          hiccup/node-text
          (str/split #" · ")
          vec))

(defn- row-detail-lines
  [row]
  (mapv hiccup/node-text
        (hiccup/find-all-nodes row #(contains? (hiccup/node-class-set %) "mt-1"))))

(defn- rows-by-code-label
  [rows]
  (into {} (map (juxt row-code-label identity)) rows))

(defn- expected-detail-lines
  [group]
  (->> group
       (map (fn [{:keys [message instrument-id instrument-label]}]
              (str/replace message instrument-id (or instrument-label instrument-id))))
       (remove str/blank?)
       distinct
       vec))

(deftest rendered-warnings-show-one-row-per-distinct-code-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [warnings labelled-warnings-gen]
                  (let [rows (rendered-warning-rows warnings)
                        groups (group-by :code warnings)
                        by-label (rows-by-code-label rows)]
                    (and (= (count groups) (count rows))
                         (= (count rows) (count by-label))
                         (= (set (map opt-format/keyword-label (keys groups)))
                            (set (keys by-label)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))
    (is (= 1 (count (rendered-warning-rows
                     [{:code :x :instrument-id "perp:A" :message "m"}
                      {:code :x :instrument-id "perp:B" :message "m"}]))))))

(deftest rendered-warning-rows-list-each-asset-once-by-base-symbol-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [warnings unlabelled-warnings-gen]
                  (let [by-label (rows-by-code-label (rendered-warning-rows warnings))]
                    (every? (fn [[code group]]
                              (let [row (get by-label (opt-format/keyword-label code))
                                    expected (->> group
                                                  (map :instrument-id)
                                                  distinct
                                                  (mapv base-symbol))]
                                (and (some? row)
                                     (= expected (row-assets row))
                                     (not (re-find namespaced-id-pattern
                                                   (hiccup/node-text (row-headline row)))))))
                            (group-by :code warnings)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest rendered-warning-detail-lines-are-relabelled-and-deduplicated-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [warnings labelled-warnings-gen]
                  (let [by-label (rows-by-code-label (rendered-warning-rows warnings))]
                    (every? (fn [[code group]]
                              (let [row (get by-label (opt-format/keyword-label code))
                                    lines (row-detail-lines row)]
                                (and (= (expected-detail-lines group) lines)
                                     (= (count lines) (count (distinct lines)))
                                     (not (re-find namespaced-id-pattern
                                                   (hiccup/node-text row))))))
                            (group-by :code warnings)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest warning-rows-one-row-per-distinct-code-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [warnings unlabelled-warnings-gen]
                  (= (count (distinct (map :code warnings)))
                     (count (rail/warning-rows {} warnings)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private sensitivity-gen
  (gen/let [entries (gen/vector (gen/tuple prefix-gen symbol-gen
                                           (double-in 0 0.5) (double-in 0 0.5))
                                1 5)]
    (into {}
          (map (fn [[prefix sym up down]]
                 [(str prefix ":" sym) {:up-weight up :down-weight down}]))
          entries)))

(deftest weight-stability-subtext-names-asset-by-base-symbol-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [sensitivity sensitivity-gen]
                  (let [row (trust-row-by-label
                             (rail/trust-diagnostics-rail
                              {:diagnostics {:effective-n 3
                                             :weight-sensitivity-by-instrument sensitivity}
                               :labels-by-instrument {}
                               :instrument-ids (vec (keys sensitivity))})
                             "Weight Stability")
                        subtext (row-subtext row)
                        named (re-find #"^(\S+) is most sensitive" subtext)]
                    (and (some? named)
                         (not (re-find namespaced-id-pattern subtext))
                         (contains? (set (map base-symbol (keys sensitivity)))
                                    (second named))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest readiness-source-fetch-failed-sentence-differs-from-stale-sentence-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [n (gen/choose 1 60)]
                  (not= (setup-readiness/warning-code-summary :source-fetch-failed n)
                        (setup-readiness/warning-code-summary :stale-history n))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
