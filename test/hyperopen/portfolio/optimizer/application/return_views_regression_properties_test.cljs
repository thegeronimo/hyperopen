(ns hyperopen.portfolio.optimizer.application.return-views-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.draft :as draft-actions]
            [hyperopen.portfolio.optimizer.actions.run :as run-actions]
            [hyperopen.portfolio.optimizer.application.return-views :as return-views]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.view-model.setup :as setup-vm]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.setup-context :as setup-context]))

(def ^:private id-pool
  ["perp:BTC" "perp:ETH" "perp:SOL" "perp:HYPE"])

(def ^:private day-ms
  (* 24 60 60 1000))

(def ^:private now-ms
  (* 400 day-ms))

(def ^:private universe-entry-gen
  (gen/one-of [(gen/fmap (fn [id] {:instrument-id id}) (gen/elements id-pool))
               (gen/elements [{:instrument-id ""} {:instrument-id "  "} {:instrument-id nil} {}])]))

(def ^:private view-gen
  (gen/let [kind (gen/elements [:absolute "absolute" :relative])
            instrument-id (gen/elements (into id-pool ["perp:OUTSIDE" "" nil]))
            return-pct (gen/choose -80 80)
            level (gen/elements [nil :low :medium :high])
            confidence (gen/elements [nil 0.25 0.5 0.75 0.9])]
    (cond-> {:kind kind
             :instrument-id instrument-id
             :return (/ return-pct 100)}
      level (assoc :confidence-level level)
      confidence (assoc :confidence confidence))))

(def ^:private rows-input-gen
  (gen/let [universe (gen/vector universe-entry-gen 0 7)
            views (gen/vector view-gen 0 6)
            library-ages (gen/vector (gen/tuple (gen/elements id-pool) (gen/choose 0 90)) 0 4)
            implied (gen/vector (gen/tuple (gen/elements id-pool)
                                           (gen/fmap #(/ % 100) (gen/choose -50 50)))
                                0 4)]
    {:universe universe
     :views views
     :library-entries (into {}
                            (map (fn [[id age-days]]
                                   [id {:instrument-id id
                                        :updated-at-ms (- now-ms (* age-days day-ms))}]))
                            library-ages)
     :implied-returns-by-instrument (into {} implied)
     :now-ms now-ms}))

(defn- absolute-kind?
  [kind]
  (= "absolute" (some-> kind name)))

(defn- last-absolute-view
  [views instrument-id]
  (last (filter #(and (absolute-kind? (:kind %))
                      (= instrument-id (:instrument-id %)))
                views)))

(defn- present-id
  [entry]
  (let [id (:instrument-id entry)]
    (when (and (string? id) (not (str/blank? id)))
      id)))

(defn- row-honest?
  [{:keys [views implied-returns-by-instrument]} row]
  (let [view (last-absolute-view views (:instrument-id row))]
    (if view
      (and (= :user (:source row))
           (= (:return view) (:return row))
           (contains? #{:low :medium :high} (:confidence-level row)))
      (and (= :implied (:source row))
           (= (get implied-returns-by-instrument (:instrument-id row)) (:return row))
           (not (contains? row :confidence-level))
           (not (contains? row :stale?))
           (not (contains? row :age-label))))))

(deftest return-view-rows-mark-only-authored-assets-as-user-views-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [input rows-input-gen]
                  (let [rows (return-views/rows input)
                        summary (return-views/summary rows)
                        expected-ids (vec (keep present-id (:universe input)))
                        authored (filter #(last-absolute-view (:views input) %) expected-ids)]
                    (and (= expected-ids (mapv :instrument-id rows))
                         (every? #(row-honest? input %) rows)
                         (= (count rows) (:total summary))
                         (= (:total summary) (+ (:yours summary) (:implied summary)))
                         (= (count authored) (:yours summary))
                         (<= (:stale summary) (:yours summary))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private count-gen
  (gen/one-of [(gen/choose 0 50) (gen/return nil)]))

(def ^:private contract-label-pattern
  #"^(\d+) your (view|views) · (\d+) implied$")

(deftest returns-contract-label-always-states-both-counts-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [yours count-gen
                               implied count-gen]
                  (let [label (return-views/returns-contract-label {:yours yours :implied implied})
                        [_ yours-text noun implied-text] (re-matches contract-label-pattern label)
                        yours* (or yours 0)]
                    (and (some? yours-text)
                         (not= "Implied baseline" label)
                         (= yours* (js/parseInt yours-text 10))
                         (= (or implied 0) (js/parseInt implied-text 10))
                         (= (= 1 yours*) (= "view" noun))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private prior-warning-gen
  (gen/let [code (gen/elements [:missing-market-cap-prior :missing-current-portfolio-prior])
            fallback (gen/elements [nil :equal-weight :current-portfolio])]
    (cond-> {:code code}
      fallback (assoc :fallback fallback))))

(def ^:private request-gen
  (gen/elements [{} {:universe [{:instrument-id "perp:BTC" :coin "BTC"}]} nil]))

(deftest prior-fallback-warnings-render-human-copy-instead-of-codes-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [warning prior-warning-gen
                               request request-gen]
                  (let [message (setup-readiness/warning-display-message request warning)
                        code-name (name (:code warning))
                        equal-weights? (or (= :missing-current-portfolio-prior (:code warning))
                                           (= :equal-weight (:fallback warning)))]
                    (and (string? message)
                         (not (str/blank? message))
                         (not (str/includes? message code-name))
                         (= equal-weights? (str/includes? message "equal weights"))
                         (= (not equal-weights?) (str/includes? message "current holdings"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private caution-codes
  [:low-return-sample-size :duplicate-underlying :black-litterman-view-outside-universe])

(def ^:private readiness-warnings-gen
  (gen/let [prior-warnings (gen/vector prior-warning-gen 1 4)
            caution-picks (gen/vector (gen/elements caution-codes) 0 3)
            ordered (gen/shuffle (into prior-warnings
                                       (map (fn [code] {:code code :instrument-id "perp:BTC"})
                                            caution-picks)))]
    {:warnings (vec ordered)
     :caution-codes (set caution-picks)}))

(defn- expected-health-level
  [readiness-status load-status caution-codes]
  (cond
    (= :loading load-status) :loading
    (= :blocked readiness-status) :blocked
    (seq caution-codes) :caution
    :else :ready))

(deftest prior-fallback-warnings-stay-informational-in-data-health-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [warnings caution-codes]} readiness-warnings-gen
                               readiness-status (gen/elements [:ready :blocked])
                               load-status (gen/elements [:succeeded :loading :failed])]
                  (let [readiness {:status readiness-status
                                   :runnable? (= :ready readiness-status)
                                   :request {:universe [{:instrument-id "perp:BTC" :coin "BTC"}]}
                                   :warnings warnings}
                        panel (setup-vm/readiness-panel-model readiness {:status load-status})
                        group-by-code (into {} (map (juxt :code identity)) (:warnings panel))
                        market-cap-group (get group-by-code :missing-market-cap-prior)
                        status (:status panel)]
                    (and (= :info (:severity (get group-by-code :missing-market-cap-prior {:severity :info})))
                         (= :info (:severity (get group-by-code :missing-current-portfolio-prior {:severity :info})))
                         (or (nil? market-cap-group)
                             (and (string? (:detail market-cap-group))
                                  (not (str/blank? (:detail market-cap-group)))))
                         (= (count caution-codes) (:issue-count status))
                         (= (expected-health-level readiness-status load-status caution-codes)
                            (:level status))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- perp-instrument
  [instrument-id]
  {:instrument-id instrument-id
   :market-type :perp
   :coin (subs instrument-id 5)})

(defn- authored-view
  [idx instrument-id return-pct]
  {:id (str "authored-" idx)
   :kind :absolute
   :instrument-id instrument-id
   :return (/ return-pct 100)
   :confidence-level :high
   :confidence 0.75
   :confidence-variance 0.25
   :horizon :3m
   :weights {instrument-id 1}})

(def ^:private relative-view
  {:id "relative-0"
   :kind :relative
   :instrument-id "perp:BTC"
   :comparator-instrument-id "perp:ETH"
   :direction :outperform
   :return 0.02
   :confidence 0.5
   :weights {"perp:BTC" 1 "perp:ETH" -1}})

(def ^:private draft-state-gen
  (gen/let [universe-ids (gen/fmap (comp vec distinct) (gen/vector (gen/elements id-pool) 1 4))
            authored (gen/vector (gen/tuple (gen/elements (conj id-pool "perp:OUTSIDE"))
                                            (gen/choose -60 60))
                                 0 3)
            include-relative? gen/boolean
            library (gen/vector (gen/tuple (gen/elements id-pool) (gen/choose -60 60)) 0 4)
            return-model-kind (gen/elements [:historical-mean :black-litterman])
            objective-kind (gen/elements [:minimum-variance :max-sharpe :target-volatility])]
    (let [first-per-id (reduce (fn [acc [id :as pair]]
                                 (if (some #(= id (first %)) acc) acc (conj acc pair)))
                               []
                               authored)
          authored-views (vec (map-indexed (fn [idx [id pct]] (authored-view idx id pct))
                                           first-per-id))
          views (cond-> authored-views
                  include-relative? (conj relative-view))
          library-entries (into {}
                                (map (fn [[id pct]]
                                       [id {:instrument-id id
                                            :return (/ pct 100)
                                            :confidence-level :low
                                            :updated-at-ms 1000}]))
                                library)]
      {:universe-ids universe-ids
       :views views
       :library library-entries
       :state {:portfolio
               {:optimizer
                {:draft {:id "draft-return-views"
                         :universe (mapv perp-instrument universe-ids)
                         :objective {:kind objective-kind}
                         :return-model {:kind return-model-kind
                                        :views views}
                         :risk-model {:kind :sample-covariance}
                         :constraints {:long-only? true}
                         :metadata {:dirty? false}}
                 :view-library library-entries
                 :history-data {:candle-history-by-coin {}
                                :funding-history-by-coin {}}
                 :runtime {:as-of-ms 2500}}}
               :portfolio-ui
               {:optimizer
                {:black-litterman-editor
                 {:selected-kind :absolute
                  :drafts {:absolute {:instrument-id (first universe-ids)
                                      :return-text ""
                                      :return-text-touched? false
                                      :confidence :medium
                                      :horizon :3m
                                      :notes ""}}
                  :errors {}}}}}})))

(defn- saved-value
  [effects path]
  (some (fn [effect]
          (when (= :effects/save-many (first effect))
            (some (fn [[saved-path value]]
                    (when (= path saved-path) [value]))
                  (second effect))))
        effects))

(defn- library-gap-ids
  [universe-ids views library]
  (let [covered (set (keep #(when (= :absolute (:kind %)) (:instrument-id %)) views))]
    (filterv #(and (not (contains? covered %))
                   (contains? library %))
             universe-ids)))

(defn- views-only-from-draft-or-library?
  [{:keys [universe-ids views library]} saved-views]
  (let [gap-ids (library-gap-ids universe-ids views library)
        added (drop (count views) saved-views)]
    (and (= views (vec (take (count views) saved-views)))
         (= gap-ids (mapv :instrument-id added))
         (= (mapv #(get-in library [% :return]) gap-ids)
            (mapv :return added)))))

(deftest max-sharpe-selection-never-invents-views-for-unauthored-assets-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [scenario draft-state-gen
                               entry-point (gen/elements [:preset :switch])]
                  (let [state (:state scenario)
                        effects (case entry-point
                                  :preset (draft-actions/apply-portfolio-optimizer-setup-preset
                                           state :max-sharpe)
                                  :switch (draft-actions/switch-portfolio-optimizer-objective-and-run
                                           state :max-sharpe))
                        [return-model] (saved-value effects contracts/draft-return-model-path)]
                    (and (= :black-litterman (:kind return-model))
                         (views-only-from-draft-or-library? scenario (:views return-model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest legacy-preset-keys-apply-exactly-the-max-sharpe-preset-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [state]} draft-state-gen
                               legacy-key (gen/elements [:risk-adjusted :use-my-views
                                                         "risk-adjusted" "use-my-views"])]
                  (let [max-sharpe (draft-actions/apply-portfolio-optimizer-setup-preset state :max-sharpe)
                        legacy (draft-actions/apply-portfolio-optimizer-setup-preset state legacy-key)
                        [objective] (saved-value legacy contracts/draft-objective-path)]
                    (and (seq legacy)
                         (= :max-sharpe (:kind objective))
                         (= max-sharpe legacy)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest black-litterman-run-without-pending-editor-draft-always-runs-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [state]} draft-state-gen]
                  (let [bl-state (assoc-in state
                                           (conj contracts/draft-return-model-path :kind)
                                           :black-litterman)
                        effects (run-actions/run-portfolio-optimizer-from-draft bl-state)]
                    (and (some #{[:effects/run-portfolio-optimizer-pipeline]} effects)
                         (nil? (saved-value effects contracts/draft-return-model-views-path))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest non-sharpe-objective-switch-leaves-return-model-and-views-alone-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [state]} draft-state-gen
                               option (gen/elements [:minimum-volatility :target-volatility
                                                     :maximum-return :equal-risk
                                                     :inverse-volatility])]
                  (let [effects (draft-actions/switch-portfolio-optimizer-objective-and-run
                                 state option)]
                    (and (some? (saved-value effects contracts/draft-objective-path))
                         (nil? (saved-value effects contracts/draft-return-model-path))
                         (nil? (saved-value effects contracts/draft-return-model-views-path))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- context-rail-node
  [draft readiness]
  (setup-context/context-rail
   {:state {}
    :draft draft
    :readiness readiness
    :snapshot {:snapshot-loaded? true}
    :preview-snapshot {:capital-ready? true :execution-ready? true :account {}}
    :run-state {:status :idle}
    :optimization-progress {:status :idle}
    :history-load-state {:status :succeeded}
    :last-successful-run {}
    :current-result? false
    :result-path nil}))

(defn- issue-suffix
  [issue-count]
  (str " · " issue-count (if (= 1 issue-count) " issue" " issues")))

(deftest maximum-sharpe-rail-opens-return-views-and-counts-health-issues-property-test
  (let [result (tc/quick-check
                80
                (prop/for-all [{:keys [state]} draft-state-gen
                               {:keys [warnings caution-codes]} readiness-warnings-gen
                               objective-kind (gen/elements [:max-sharpe :target-volatility :target-return])
                               readiness-status (gen/elements [:ready :blocked])]
                  (let [draft (-> (get-in state contracts/draft-path)
                                  (assoc-in [:return-model :kind] :black-litterman)
                                  (assoc :objective {:kind objective-kind}))
                        readiness {:status readiness-status
                                   :runnable? (= :ready readiness-status)
                                   :request {:universe (:universe draft)}
                                   :warnings warnings}
                        node (context-rail-node draft readiness)
                        editor (hiccup/find-by-data-role node "portfolio-optimizer-setup-use-my-views-editor")
                        health-text (hiccup/node-text
                                     (hiccup/find-by-data-role node "portfolio-optimizer-data-health-status"))
                        issue-count (count caution-codes)
                        counted? (and (pos? issue-count)
                                      (or (= :blocked readiness-status)
                                          (boolean (seq caution-codes))))]
                    (and (= :details (first editor))
                         (true? (:open (hiccup/node-attrs editor)))
                         (= counted? (str/ends-with? health-text (issue-suffix issue-count)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- sync-payloads
  [effects]
  (into []
        (comp (filter #(= :effects/sync-portfolio-optimizer-view-library (first %)))
              (map second))
        effects))

(defn- authored-absolute-view?
  [instrument-id view]
  (and (= :absolute (:kind view))
       (= instrument-id (:instrument-id view))))

(deftest reset-to-implied-drops-the-authored-view-and-forgets-its-library-entry-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [state views]} draft-state-gen
                               instrument-id (gen/elements (conj id-pool "perp:OUTSIDE"))]
                  (let [typing-buffers {(keyword instrument-id) {:return-text "12"}
                                        :perp:KEPT {:return-text "3"}}
                        effects (draft-actions/remove-portfolio-optimizer-objective-menu-view
                                 (-> state
                                     (assoc-in contracts/ui-objective-menu-view-drafts-path
                                               typing-buffers)
                                     (assoc-in contracts/ui-objective-menu-view-order-path
                                               [instrument-id "perp:KEPT"]))
                                 instrument-id)
                        black-litterman? (= :black-litterman
                                            (get-in state (conj contracts/draft-return-model-path :kind)))
                        authored? (boolean (some #(authored-absolute-view? instrument-id %) views))
                        [saved-buffers] (saved-value effects contracts/ui-objective-menu-view-drafts-path)
                        [saved-order] (saved-value effects contracts/ui-objective-menu-view-order-path)
                        saved-views (saved-value effects contracts/draft-return-model-views-path)]
                    (and (= {:perp:KEPT {:return-text "3"}} saved-buffers)
                         (not (some #{instrument-id} saved-order))
                         (some #{"perp:KEPT"} saved-order)
                         (if (and black-litterman? authored?)
                           (and (= [{:upserts [] :removes [instrument-id]}] (sync-payloads effects))
                                (= [(filterv #(not (authored-absolute-view? instrument-id %)) views)]
                                   (mapv vec saved-views)))
                           (and (empty? (sync-payloads effects))
                                (nil? saved-views)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest choosing-black-litterman-return-model-restores-remembered-views-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario draft-state-gen
                               kind (gen/elements [:black-litterman "black-litterman"])]
                  (let [effects (draft-actions/set-portfolio-optimizer-return-model-kind
                                 (:state scenario) kind)
                        [return-model] (saved-value effects contracts/draft-return-model-path)]
                    (and (= :black-litterman (:kind return-model))
                         (views-only-from-draft-or-library? scenario (:views return-model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
