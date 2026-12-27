(ns hyperopen.portfolio.optimizer.application.execution-regression-properties-resting-view-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.execution :as execution]
            [hyperopen.portfolio.optimizer.application.view-model :as view-model]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.execution-order-table :as order-table]
            [hyperopen.views.portfolio.optimize.execution-run-text :as run-text]
            [hyperopen.views.portfolio.optimize.execution-shared :as shared]
            [hyperopen.views.portfolio.optimize.execution-tab :as execution-tab]
            [hyperopen.views.portfolio.optimize.format :as opt-format]))

(defn- passes?
  [property]
  (let [result (tc/quick-check 120 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private post-run-phases #{:done :resting :halted :partial})

(def ^:private display-phase-gen
  (gen/elements [:staged :armed :running :done :resting :halted :partial]))

(def ^:private row-status-gen
  (gen/elements [:ready :working :submitted :resting :failed :blocked :skipped]))

(defn- status-rows
  [statuses]
  (vec (map-indexed (fn [i status]
                      {:row-id (str "perp:A" i)
                       :instrument-id (str "perp:A" i)
                       :instrument-label (str "A" i)
                       :status status
                       :side (if (even? i) :buy :sell)
                       :delta-notional-usd (* (if (even? i) 1 -1) (inc i) 100)})
                    statuses)))

(defn- expected-counts
  [statuses]
  (let [by (frequencies statuses)
        filled (get by :submitted 0)
        resting (get by :resting 0)]
    {:filled filled
     :resting resting
     :total (+ (get by :ready 0) (get by :working 0) filled resting (get by :failed 0))}))

(defn- terminal-state
  [run-status ledger-rows]
  {:portfolio
   {:optimizer
    {:execution {:status run-status
                 :history [{:status run-status :rows ledger-rows}]}
     :execution-modal {:open? true
                       :phase :armed
                       :plan {:summary {:ready-count (count ledger-rows)}
                              :rows (mapv #(assoc % :status :ready) ledger-rows)}}}}})

(deftest finished-run-tab-shows-ledger-rows-not-the-staged-plan-property-test
  (passes?
   (prop/for-all [run-status (gen/elements [:executed :resting :partially-executed :failed :blocked])
                  recorded (gen/vector (gen/elements [:submitted :resting :failed :blocked :skipped]) 1 8)]
     (let [statuses (if (= :resting run-status) (conj recorded :resting) recorded)
           ledger-rows (status-rows statuses)
           model (view-model/execution-tab-model (terminal-state run-status ledger-rows))]
       (and (true? (:terminal? model))
            (= (frequencies statuses) (frequencies (map :status (:rows model))))
            (contains? post-run-phases (:phase model))
            (if (and (= :resting run-status)
                     (= :resting (execution/final-ledger-status ledger-rows)))
              (= :resting (:phase model))
              true))))))

(defn- kpi-value-text
  [strip role]
  (let [card (hiccup/find-by-data-role strip role)]
    (hiccup/node-text (nth card 3))))

(defn- rendered-text
  [node]
  (cond
    (or (string? node) (number? node)) [(str node)]
    (vector? node) (mapcat rendered-text (hiccup/node-children node))
    (seq? node) (mapcat rendered-text node)
    :else []))

(defn- fill-progress-text
  [rail]
  (let [diag (hiccup/find-first-node
              rail
              (fn [node]
                (and (contains? (hiccup/node-class-set node) "optimizer-diag")
                     (str/includes? (hiccup/node-text node) "Fill progress"))))
        value (hiccup/find-first-node
               diag
               #(contains? (hiccup/node-class-set %) "optimizer-diag-value"))]
    (str/replace (apply str (rendered-text value)) #"\s+" " ")))

(deftest orders-kpi-and-fill-progress-count-resting-orders-in-the-run-total-property-test
  (passes?
   (prop/for-all [statuses (gen/vector row-status-gen 0 12)
                  phase display-phase-gen]
     (let [rows (status-rows statuses)
           model {:summary {} :phase phase :labels-by-instrument {}}
           {:keys [filled total]} (expected-counts statuses)
           expected (str filled " / " total)]
       (and (= expected (kpi-value-text (#'execution-tab/kpi-strip model rows)
                                        "portfolio-optimizer-execution-kpi-orders"))
            (= expected (fill-progress-text (#'execution-tab/health-rail model rows))))))))

(deftest realized-price-cost-shows-after-any-finished-run-including-resting-property-test
  (passes?
   (prop/for-all [statuses (gen/vector row-status-gen 0 10)
                  realized-bps (gen/choose 1 40)
                  phase display-phase-gen]
     (let [rows (mapv (fn [row]
                        (cond-> row
                          (= :submitted (:status row))
                          (assoc :realized {:slippage-bps realized-bps
                                            :slippage-usd (/ realized-bps 100)})))
                      (status-rows statuses))
           strip (#'execution-tab/kpi-strip {:summary {} :phase phase :labels-by-instrument {}} rows)
           label (hiccup/node-text (nth (hiccup/find-by-data-role
                                         strip "portfolio-optimizer-execution-kpi-price-cost")
                                        2))]
       (= (boolean (and (contains? post-run-phases phase) (some #{:submitted} statuses)))
          (str/starts-with? label "Realized"))))))

(defn- progressbar-value
  [band]
  (some-> (hiccup/find-first-node band #(= "progressbar" (:role (hiccup/node-attrs %))))
          hiccup/node-attrs
          :aria-valuenow))

(deftest running-progress-advances-as-orders-rest-on-the-book-property-test
  (passes?
   (prop/for-all [statuses (gen/vector row-status-gen 0 12)]
     (let [{:keys [filled resting total]} (expected-counts statuses)
           band (#'execution-tab/running-band {} (status-rows statuses))
           expected (if (pos? total)
                      (js/Math.round (* 100 (/ (+ filled resting) total)))
                      0)]
       (= (str expected) (progressbar-value band))))))

(def ^:private staging-action-ids
  #{:actions/confirm-portfolio-optimizer-execution
    :actions/set-portfolio-optimizer-execution-default-order-type
    :actions/set-portfolio-optimizer-execution-row-order-type})

(defn- offers-staging-control?
  [node]
  (let [text (pr-str node)]
    (boolean (some #(str/includes? text (str %)) staging-action-ids))))

(deftest finished-run-control-band-matches-its-phase-and-never-offers-staging-controls-property-test
  (passes?
   (prop/for-all [statuses (gen/vector (gen/elements [:submitted :resting :failed :blocked :skipped]) 1 10)
                  phase (gen/elements [:done :resting :halted :partial])]
     (let [band (#'execution-tab/control-band {:phase phase} (status-rows statuses))]
       (and (= (name phase) (:data-phase (hiccup/node-attrs band)))
            (not (offers-staging-control? band)))))))

(defn- detail-texts
  [panel]
  (->> (hiccup/find-all-nodes panel #(= :tr (first %)))
       (keep (fn [tr]
               (let [cells (filter #(and (vector? %) (= :td (first %))) (hiccup/node-children tr))]
                 (when (= 5 (count cells))
                   (hiccup/node-text (last cells))))))))

(deftest latest-attempt-panel-follows-finished-runs-with-readable-resume-reasons-property-test
  (passes?
   (prop/for-all [statuses (gen/vector (gen/elements [:submitted :resting :failed :blocked]) 1 10)
                  phase display-phase-gen]
     (let [resume-rows (mapv (fn [row]
                               (cond-> row
                                 (not (contains? #{:already-filled :already-resting} (:reason row)))
                                 (dissoc :reason)))
                             (:rows (execution/build-resume-plan
                                     {:scenario-id "scn" :summary {}}
                                     {:rows (status-rows statuses)})))
           attempt {:status (execution/final-ledger-status resume-rows) :rows resume-rows}
           panel (#'execution-tab/latest-attempt-panel {:latest-attempt attempt :phase phase})
           details (detail-texts panel)]
       (and (= (contains? post-run-phases phase) (some? panel))
            (if panel
              (and (= (count resume-rows) (count details))
                   (= (boolean (some #{:resting} statuses))
                      (boolean (some #{"Already resting"} details)))
                   (= (boolean (some #{:submitted} statuses))
                      (boolean (some #{"Already filled"} details)))
                   (not-any? #(str/includes? % "already-") details))
              true))))))

(defn- phase-status-label
  [rail]
  (let [diag (hiccup/find-first-node
              rail
              (fn [node]
                (and (contains? (hiccup/node-class-set node) "optimizer-diag")
                     (str/includes? (hiccup/node-text node) "Fill progress"))))]
    (hiccup/node-text (hiccup/find-first-node
                       diag
                       #(contains? (hiccup/node-class-set %) "optimizer-diag-status")))))

(defn- health-note-title
  [rail]
  (hiccup/node-text (first (hiccup/node-children
                            (hiccup/find-first-node
                             rail
                             #(contains? (hiccup/node-class-set %) "optimizer-note"))))))

(deftest resting-phase-reads-as-open-orders-on-every-surface-property-test
  (passes?
   (prop/for-all [phase display-phase-gen
                  statuses (gen/vector row-status-gen 0 8)]
     (let [model {:summary {} :phase phase :labels-by-instrument {}}
           rows (status-rows statuses)
           rail (#'execution-tab/health-rail model rows)
           tag (hiccup/node-text (#'execution-tab/status-tag phase))
           sub (run-text/subtitle phase rows)
           rail-label (phase-status-label rail)
           note-title (health-note-title rail)
           cells (map (fn [row]
                        (let [shown (#'order-table/row-display-state {:phase phase} row)]
                          [row shown (hiccup/node-text (#'order-table/state-cell shown row))]))
                      rows)]
       (and (if (= :resting phase)
              (and (= "resting" tag)
                   (str/includes? sub "resting on the book")
                   (= "resting" rail-label)
                   (str/includes? note-title "resting"))
              (not= "resting" tag))
            (if (contains? post-run-phases phase)
              (and (not= "staged" tag)
                   (not (str/includes? sub "staged"))
                   (not= "staged" rail-label)
                   (not= "Before you arm" note-title))
              true)
            (every? (fn [[row shown text]]
                      (and (some? (#'order-table/state-glyph shown))
                           (if (= :resting (:status row))
                             (and (= "open" text) (not (str/includes? text "filled")))
                             true)))
                    cells))))))

(defn- paragraph-texts
  [node]
  (map hiccup/node-text (hiccup/find-all-nodes node #(= :p (first %)))))

(def ^:private statuses-with-a-resting-row-gen
  (gen/fmap (fn [[before after]] (vec (concat before [:resting] after)))
            (gen/tuple (gen/vector row-status-gen 0 6) (gen/vector row-status-gen 0 6))))

(def ^:private statuses-often-resting-gen
  (gen/one-of [statuses-with-a-resting-row-gen (gen/vector row-status-gen 0 12)]))

(deftest running-band-sub-line-names-the-resting-count-beside-the-filled-count-property-test
  (passes?
   (prop/for-all [statuses statuses-often-resting-gen
                  abort-requested? gen/boolean]
     (let [{:keys [filled resting total]} (expected-counts statuses)
           band (#'execution-tab/running-band {:abort-requested? abort-requested?}
                                              (status-rows statuses))
           counts-line (str/join " · " (remove nil? [(str filled " filled")
                                                     (when (pos? resting)
                                                       (str resting " resting"))]))
           expected (str counts-line " / " total
                         (when abort-requested? " · in-flight orders still settle"))]
       (boolean (some #{expected} (paragraph-texts band)))))))

(deftest stopped-run-headline-names-resting-orders-between-filled-and-failed-property-test
  (passes?
   (prop/for-all [statuses statuses-often-resting-gen
                  phase (gen/elements [:halted :partial])]
     (let [by (frequencies statuses)
           resting (get by :resting 0)
           band (#'execution-tab/control-band {:phase phase} (status-rows statuses))
           segments (remove nil? [(str (get by :submitted 0) " filled")
                                  (when (pos? resting) (str resting " resting"))
                                  (str (get by :failed 0) " failed")])
           expected (str (if (= :partial phase) "Execution partial — " "Execution halted — ")
                         (str/join " · " segments))]
       (boolean (some #{expected} (paragraph-texts band)))))))

(def ^:private unblocked-status-gen
  (gen/elements [:ready :working :submitted :resting :failed :skipped]))

(deftest orders-kpi-sub-line-reports-orders-resting-on-the-book-property-test
  (passes?
   (prop/for-all [statuses (gen/one-of [(gen/vector unblocked-status-gen 0 12)
                                        (gen/vector row-status-gen 0 12)])
                  phase display-phase-gen]
     (let [by (frequencies statuses)
           resting (get by :resting 0)
           blocked (get by :blocked 0)
           strip (#'execution-tab/kpi-strip {:summary {} :phase phase :labels-by-instrument {}}
                                            (status-rows statuses))
           sub (hiccup/node-text
                (nth (hiccup/find-by-data-role strip "portfolio-optimizer-execution-kpi-orders") 4))]
       (cond
         (pos? blocked) (= (str blocked " blocked") sub)
         (pos? resting) (= (str resting " resting on book") sub)
         :else (not (str/includes? sub "resting")))))))

(def ^:private costed-statuses #{:ready :working :submitted :resting})

(defn- costed-rows
  [statuses source]
  (vec (map-indexed (fn [i row]
                      (assoc row :cost {:maker-fee-usd (inc i)
                                        :estimated-fee-usd (inc i)
                                        :source source}))
                    (status-rows statuses))))

(defn- costed-model
  [phase order-type]
  {:summary {} :phase phase :labels-by-instrument {} :default-order-type order-type})

(defn- diag-part-text
  [rail label part-class]
  (let [diag (hiccup/find-first-node
              rail
              (fn [node]
                (and (contains? (hiccup/node-class-set node) "optimizer-diag")
                     (= label (hiccup/node-text
                               (hiccup/find-first-node
                                node
                                #(contains? (hiccup/node-class-set %) "optimizer-diag-label")))))))]
    (hiccup/node-text (hiccup/find-first-node
                       diag
                       #(contains? (hiccup/node-class-set %) part-class)))))

(defn- expected-fee-text
  [rows]
  (opt-format/format-usdc
   (reduce + 0 (map #(get-in % [:cost :maker-fee-usd])
                    (filter #(contains? costed-statuses (:status %)) rows)))))

(def ^:private one-shot-order-type-gen (gen/elements [:market :passive :limit]))

(deftest kpi-fee-estimate-includes-orders-resting-on-the-book-property-test
  (passes?
   (prop/for-all [statuses statuses-with-a-resting-row-gen
                  phase display-phase-gen
                  order-type one-shot-order-type-gen]
     (let [rows (costed-rows statuses :orderbook)
           strip (#'execution-tab/kpi-strip (costed-model phase order-type) rows)]
       (= (expected-fee-text rows)
          (kpi-value-text strip "portfolio-optimizer-execution-kpi-fees"))))))

(deftest health-rail-fee-estimate-includes-orders-resting-on-the-book-property-test
  (passes?
   (prop/for-all [statuses statuses-with-a-resting-row-gen
                  phase display-phase-gen
                  order-type one-shot-order-type-gen]
     (let [rows (costed-rows statuses :orderbook)
           rail (#'execution-tab/health-rail (costed-model phase order-type) rows)]
       (= (expected-fee-text rows)
          (diag-part-text rail "Est. fees" "optimizer-diag-value"))))))

(deftest health-rail-cost-sources-count-orders-resting-on-the-book-property-test
  (passes?
   (prop/for-all [statuses statuses-with-a-resting-row-gen
                  phase display-phase-gen
                  order-type one-shot-order-type-gen
                  source (gen/elements [:orderbook :flat-fallback :l2-snapshot])]
     (let [rows (costed-rows statuses source)
           rail (#'execution-tab/health-rail (costed-model phase order-type) rows)
           priced (count (filter #(contains? costed-statuses (:status %)) rows))
           segments (str/split (diag-part-text rail "Est. price cost" "optimizer-diag-sub")
                               #" · ")]
       (boolean (some #{(str priced " " (opt-format/keyword-label source))} segments))))))

(deftest staged-notional-fallback-sums-every-run-row-including-resting-property-test
  (passes?
   (prop/for-all [statuses statuses-with-a-resting-row-gen
                  phase display-phase-gen]
     (let [rows (status-rows statuses)
           run-notional (reduce + 0 (map #(js/Math.abs (:delta-notional-usd %))
                                         (remove #(contains? #{:blocked :skipped} (:status %))
                                                 rows)))
           strip (#'execution-tab/kpi-strip {:summary {} :phase phase :labels-by-instrument {}} rows)
           sub (hiccup/node-text
                (nth (hiccup/find-by-data-role strip "portfolio-optimizer-execution-kpi-notional")
                     4))]
       (= (str "of " (shared/format-knotional run-notional) " staged") sub)))))
