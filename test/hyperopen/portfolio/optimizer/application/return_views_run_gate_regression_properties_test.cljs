(ns hyperopen.portfolio.optimizer.application.return-views-run-gate-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.common :as action-common]
            [hyperopen.portfolio.optimizer.actions.draft :as draft-actions]
            [hyperopen.portfolio.optimizer.actions.draft-options :as draft-options]
            [hyperopen.portfolio.optimizer.actions.run :as run-actions]
            [hyperopen.portfolio.optimizer.application.black-litterman-editor-model :as bl-model]
            [hyperopen.portfolio.optimizer.application.return-inputs :as return-inputs]
            [hyperopen.portfolio.optimizer.application.return-views :as return-views]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.view-library :as view-library]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.fixtures :as fixtures]))

(def ^:private coins
  ["BTC" "ETH" "SOL"])

(defn- perp-instrument
  [coin]
  {:instrument-id (str "perp:" coin)
   :market-type :perp
   :coin coin})

(def ^:private closes-gen
  (gen/vector (gen/fmap #(str (+ 50 %)) (gen/choose 0 100)) 2 6))

(def ^:private authored-view-gen
  (gen/let [coin (gen/elements coins)
            return-pct (gen/choose -50 50)]
    {:kind :absolute
     :instrument-id (str "perp:" coin)
     :return (/ return-pct 100)
     :confidence-level :medium
     :confidence 0.5
     :confidence-variance 1
     :horizon :3m
     :weights {(str "perp:" coin) 1}}))

(def ^:private optimizer-state-gen
  (gen/let [universe-coins (gen/fmap (comp vec distinct) (gen/vector (gen/elements coins) 1 3))
            closes (gen/vector closes-gen (count universe-coins))
            objective-kind (gen/elements [:max-sharpe :minimum-variance])
            views (gen/vector authored-view-gen 0 2)]
    (let [universe-ids (set (map #(str "perp:" %) universe-coins))
          views* (vec (map-indexed (fn [idx view] (assoc view :id (str "view-" idx)))
                                   (filter #(contains? universe-ids (:instrument-id %)) views)))]
      {:views views*
       :state {:portfolio
               {:optimizer
                {:draft {:id "draft-current"
                         :universe (mapv perp-instrument universe-coins)
                         :objective {:kind objective-kind}
                         :return-model {:kind :historical-mean}
                         :risk-model {:kind :sample-covariance}
                         :constraints {:long-only? true
                                       :max-asset-weight 1.0}
                         :metadata {:dirty? false}}
                 :history-data {:candle-history-by-coin
                                (into {}
                                      (map (fn [coin coin-closes]
                                             [coin (mapv (fn [idx close]
                                                           {:time (* 1000 (inc idx)) :close close})
                                                         (range)
                                                         coin-closes)])
                                           universe-coins
                                           closes))
                                :funding-history-by-coin {}}
                 :market-cap-by-coin {}
                 :runtime {:as-of-ms 9000
                           :stale-after-ms 60000}}}
               :webdata2 {:clearinghouseState
                          {:marginSummary {:accountValue "1000"}
                           :assetPositions []}}}})))

(defn- with-return-model
  [state return-model]
  (assoc-in state contracts/draft-return-model-path return-model))

(def ^:private zero-view-black-litterman
  {:kind :black-litterman :views []})

(deftest zero-view-black-litterman-draft-is-as-runnable-as-historical-mean-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [state]} optimizer-state-gen]
                  (let [historical (setup-readiness/build-readiness
                                    (with-return-model state {:kind :historical-mean}))
                        black-litterman (setup-readiness/build-readiness
                                         (with-return-model state zero-view-black-litterman))]
                    (and (true? (:runnable? historical))
                         (true? (:runnable? black-litterman))
                         (= :ready (:status black-litterman))
                         (nil? (:reason black-litterman))
                         (empty? (get-in black-litterman [:request :return-model :views]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- stale-solved-state
  [state]
  (let [request (:request (setup-readiness/build-readiness state))]
    (-> state
        (assoc-in contracts/last-successful-run-path
                  (fixtures/sample-last-successful-run
                   {:request-signature (action-common/build-request-signature request)
                    :result {:status :solved}}))
        (assoc-in [:portfolio :optimizer :draft :metadata :dirty?] true))))

(deftest stale-black-litterman-scenario-auto-recomputes-regardless-of-view-count-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [state views]} optimizer-state-gen
                               zero-views? gen/boolean]
                  (let [return-model {:kind :black-litterman
                                      :views (if zero-views? [] views)}
                        stale-state (stale-solved-state (with-return-model state return-model))
                        request (:request (setup-readiness/build-readiness stale-state))
                        effects (run-actions/auto-recompute-stale-portfolio-optimizer-scenario
                                 stale-state)]
                    (= [[:effects/save
                         contracts/ui-stale-auto-recompute-path
                         {:request-signature (action-common/build-request-signature request)
                          :input-signature (contracts/optimizer-input-signature request)
                          :scenario-id "draft-current"}]
                        [:effects/run-portfolio-optimizer-pipeline]]
                       effects))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private objective-kind->menu-option
  {:minimum-variance :minimum-volatility
   :max-sharpe :max-sharpe
   :equal-risk :equal-risk
   :inverse-volatility :inverse-volatility
   :target-volatility :target-volatility
   :target-return :maximum-return})

(defn- saved-value
  [effects path]
  (some (fn [effect]
          (case (first effect)
            :effects/save (when (= path (second effect)) [(nth effect 2)])
            :effects/save-many (some (fn [[saved-path value]]
                                       (when (= path saved-path) [value]))
                                     (second effect))
            nil))
        effects))

(deftest objective-menu-selection-follows-objective-not-return-model-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [state views]} optimizer-state-gen
                               objective-kind (gen/elements (keys objective-kind->menu-option))
                               return-model (gen/elements [:historical-mean :black-litterman-empty
                                                           :black-litterman-views])]
                  (let [state* (-> state
                                   (assoc-in contracts/draft-objective-path
                                             (get draft-options/objective-models objective-kind))
                                   (with-return-model
                                     (case return-model
                                       :historical-mean {:kind :historical-mean}
                                       :black-litterman-empty zero-view-black-litterman
                                       :black-litterman-views {:kind :black-litterman :views views})))
                        expected-option (objective-kind->menu-option objective-kind)
                        [selection] (saved-value (draft-actions/open-portfolio-optimizer-objective-menu state*)
                                                 contracts/ui-objective-menu-selection-path)
                        applied (draft-actions/apply-portfolio-optimizer-objective-menu-selection-and-run
                                 state*)
                        [applied-objective] (saved-value applied contracts/draft-objective-path)]
                    (and (= expected-option selection)
                         (contains? draft-options/objective-menu-options selection)
                         (seq applied)
                         (= objective-kind (:kind applied-objective))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private row-edit-gen
  (gen/one-of [(gen/fmap (fn [n] [:type (str (/ n 2))]) (gen/choose -120 120))
               (gen/return [:type ""])
               (gen/fmap (fn [direction] [:step direction]) (gen/elements [:up :down]))
               (gen/fmap (fn [level] [:confidence level]) (gen/elements [:low :medium :high]))]))

(defn- authored-for
  [views instrument-id]
  (first (filter #(and (= :absolute (:kind %)) (= instrument-id (:instrument-id %))) views)))

(defn- without-instrument
  [views instrument-id]
  (vec (remove #(= instrument-id (:instrument-id %)) views)))

(defn- view-library-sync
  [effects]
  (some (fn [effect]
          (when (= :effects/sync-portfolio-optimizer-view-library (first effect))
            (second effect)))
        effects))

(defn- displayed-return
  [existing implied]
  (or (:return existing)
      (some-> implied bl-model/decimal->percent-text bl-model/parse-percent-text)
      0))

(defn- expected-row-edit
  [existing implied [edit-kind arg]]
  (case edit-kind
    :type (when-let [parsed (bl-model/parse-percent-text arg)]
            {:return parsed})
    :step {:return (bl-model/parse-percent-text
                    (bl-model/decimal->percent-text
                     (+ (displayed-return existing implied)
                        (* (if (= :up arg) 1 -1) 0.005))))}
    :confidence (when-let [value (or (:return existing) implied)]
                  {:return value :confidence-level arg})))

(defn- dispatch-row-edit
  [state instrument-id [edit-kind arg]]
  (case edit-kind
    :type (draft-actions/set-portfolio-optimizer-objective-menu-view-return state instrument-id arg)
    :step (draft-actions/step-portfolio-optimizer-objective-menu-view-return state instrument-id arg)
    :confidence (draft-actions/set-portfolio-optimizer-objective-menu-view-confidence
                 state instrument-id arg)))

(defn- authored-row-edit-honest?
  [views implied instrument-id edit effects]
  (let [existing (authored-for views instrument-id)
        expected (expected-row-edit existing implied edit)
        [saved] (saved-value effects contracts/draft-return-model-views-path)
        sync (view-library-sync effects)
        clears? (and (= [:type ""] edit) existing)]
    (cond
      clears?
      (and (= (without-instrument views instrument-id) saved)
           (= [instrument-id] (:removes sync)))

      expected
      (let [authored (authored-for saved instrument-id)]
        (and (= (without-instrument views instrument-id) (without-instrument saved instrument-id))
             (= (count (filter #(= instrument-id (:instrument-id %)) saved)) 1)
             (< (js/Math.abs (- (:return expected) (:return authored))) 1e-12)
             (or (nil? (:confidence-level expected))
                 (= (:confidence-level expected) (:confidence-level authored)))
             (= [instrument-id] (mapv :instrument-id (:upserts sync)))))

      :else
      (nil? saved))))

(deftest inline-row-edits-author-the-users-view-immediately-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [state views]} optimizer-state-gen
                               edit row-edit-gen
                               pick (gen/choose 0 2)
                               black-litterman? gen/boolean]
                  (let [distinct-views (vec (vals (into {} (map (juxt :instrument-id identity)) views)))
                        universe-ids (mapv :instrument-id
                                           (get-in state contracts/draft-universe-path))
                        instrument-id (nth universe-ids (mod pick (count universe-ids)))
                        state* (with-return-model state
                                 (if black-litterman?
                                   {:kind :black-litterman :views distinct-views}
                                   {:kind :historical-mean}))
                        implied (get (return-inputs/readiness-inputs-by-instrument
                                      (setup-readiness/build-readiness state*))
                                     instrument-id)
                        effects (dispatch-row-edit state* instrument-id edit)]
                    (if black-litterman?
                      (authored-row-edit-honest? distinct-views implied instrument-id edit effects)
                      (nil? (saved-value effects contracts/draft-return-model-views-path))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private route-path-gen
  (gen/one-of [(gen/elements ["/portfolio/optimize" "/portfolio/optimize/new"])
               (gen/fmap #(str "/portfolio/optimize/scn-" %) (gen/choose 1 999))
               (gen/elements ["/portfolio" "/trade" "/vaults"])]))

(deftest optimizer-routes-load-the-wallet-view-library-exactly-once-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [path route-path-gen
                               {:keys [state]} optimizer-state-gen]
                  (let [effects (run-actions/load-portfolio-optimizer-route state path)
                        optimizer-route? (boolean (re-find #"^/portfolio/optimize" path))
                        loads (filter #(= [:effects/load-portfolio-optimizer-view-library] %) effects)]
                    (= (if optimizer-route? 1 0) (count loads)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private library-ids
  ["perp:BTC" "perp:ETH" "perp:SOL" "perp:HYPE" "spot:PURR"])

(def ^:private stored-entries-gen
  (gen/fmap (fn [ids]
              (into {}
                    (map (fn [id]
                           [id {:instrument-id id
                                :return 0.01
                                :confidence-level :low
                                :updated-at-ms 1000}]))
                    ids))
            (gen/vector (gen/elements library-ids) 0 5)))

(def ^:private upserts-gen
  (gen/fmap (fn [pairs]
              (vec (vals (into {}
                               (map (fn [[id pct level]]
                                      [id {:instrument-id id
                                           :return (/ pct 100)
                                           :confidence-level level}]))
                               pairs))))
            (gen/vector (gen/tuple (gen/elements library-ids)
                                   (gen/choose 2 60)
                                   (gen/elements [:low :medium :high]))
                        0 3)))

(deftest view-library-sync-forgets-removed-instruments-and-stamps-upserts-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [entries stored-entries-gen
                               removes (gen/vector (gen/elements (into library-ids [nil "" "  "]))
                                                   0 4)
                               upserts upserts-gen
                               now-ms (gen/choose 2000 9000)]
                  (let [synced (view-library/apply-sync entries
                                                        {:upserts upserts :removes removes}
                                                        now-ms)
                        upserted-ids (set (map :instrument-id upserts))
                        surviving-ids (set/difference (set (keys entries))
                                                      (set removes)
                                                      upserted-ids)]
                    (and (= (set/union surviving-ids upserted-ids) (set (keys synced)))
                         (every? #(= (get entries %) (get synced %)) surviving-ids)
                         (every? (fn [{:keys [instrument-id return confidence-level]}]
                                   (= {:instrument-id instrument-id
                                       :return return
                                       :confidence-level confidence-level
                                       :updated-at-ms now-ms}
                                      (get synced instrument-id)))
                                 upserts)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest return-views-summary-line-names-stale-views-exactly-when-some-exist-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [yours (gen/choose 0 12)
                               implied (gen/choose 0 12)
                               stale-seed (gen/choose 0 12)]
                  (let [stale (min yours stale-seed)
                        line (return-views/summary-line {:total (+ yours implied)
                                                         :yours yours
                                                         :implied implied
                                                         :stale stale})
                        segments (str/split line #" · ")]
                    (if (zero? yours)
                      (and (= 1 (count segments))
                           (str/includes? line (str " " implied " "))
                           (not (str/includes? line "stale")))
                      (and (= (if (pos? stale) 3 2) (count segments))
                           (str/starts-with? (first segments) (str yours " your view"))
                           (= (= 1 yours) (str/ends-with? (first segments) "view"))
                           (= (str implied " implied") (second segments))
                           (= (when (pos? stale) (str stale " stale")) (get segments 2)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
