(ns hyperopen.portfolio.optimizer.application.request-builder-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.actions.run :as run-actions]
            [hyperopen.portfolio.optimizer.application.request-builder :as request-builder]
            [hyperopen.portfolio.optimizer.contracts :as contracts]))

(def ^:private coins
  ["BTC" "ETH" "SOL" "HYPE" "DOGE"])

(defn- perp-id
  [coin]
  (str "perp:" coin))

(def ^:private pool-ids
  (mapv perp-id coins))

(def ^:private view-id-pool
  (into pool-ids ["BTC" "perp:XYZ"]))

(defn- perp-instrument
  [instrument-id]
  {:instrument-id instrument-id
   :market-type :perp
   :coin (subs instrument-id 5)})

(def ^:private candle-closes
  {"BTC" ["100" "104" "103" "110"]
   "ETH" ["50" "52" "51" "55"]
   "SOL" ["20" "21" "23" "22"]
   "HYPE" ["10" "12" "11" "14"]
   "DOGE" ["1" "1.1" "1.05" "1.2"]})

(defn- candles
  [coin]
  (mapv (fn [idx close]
          {:time (* 1000 (inc idx)) :close close})
        (range)
        (get candle-closes coin)))

(def ^:private universe-and-history-gen
  (gen/let [universe-ids (gen/fmap (comp vec distinct)
                                   (gen/vector (gen/elements pool-ids) 1 5))
            history-flags (gen/vector gen/boolean (count universe-ids))]
    {:universe-ids universe-ids
     :history-ids (set (keep (fn [[id with-history?]]
                               (when with-history? id))
                             (map vector universe-ids history-flags)))}))

(def ^:private absolute-view-gen
  (gen/let [instrument-id (gen/elements view-id-pool)
            return-pct (gen/choose -80 80)]
    {:kind :absolute
     :instrument-id instrument-id
     :return (/ return-pct 100)
     :confidence 0.5}))

(def ^:private distinct-pair-gen
  (gen/such-that (fn [[a b]] (not= a b))
                 (gen/tuple (gen/elements view-id-pool)
                            (gen/elements view-id-pool))
                 100))

(def ^:private relative-comparator-view-gen
  (gen/let [[a b] distinct-pair-gen
            direction (gen/elements [:outperform :underperform])
            return-pct (gen/choose -40 40)]
    {:kind :relative
     :instrument-id a
     :comparator-instrument-id b
     :direction direction
     :return (/ return-pct 100)
     :confidence 0.6}))

(def ^:private relative-long-short-view-gen
  (gen/let [[a b] distinct-pair-gen
            return-pct (gen/choose -40 40)]
    {:kind :relative
     :long-instrument-id a
     :short-instrument-id b
     :return (/ return-pct 100)
     :confidence 0.6}))

(def ^:private valid-view-gen
  (gen/one-of [absolute-view-gen
               relative-comparator-view-gen
               relative-long-short-view-gen]))

(def ^:private views-gen
  (gen/fmap (fn [views]
              (vec (map-indexed (fn [idx view]
                                  (assoc view :id (str "view-" idx)))
                                views)))
            (gen/vector valid-view-gen 0 6)))

(defn- referenced-ids
  [view]
  (case (:kind view)
    :absolute [(:instrument-id view)]
    (if (:instrument-id view)
      [(:instrument-id view) (:comparator-instrument-id view)]
      [(:long-instrument-id view) (:short-instrument-id view)])))

(defn- inside?
  [eligible-ids view]
  (every? #(contains? eligible-ids %) (referenced-ids view)))

(defn- build-black-litterman-request
  [{:keys [universe-ids history-ids]} views]
  (request-builder/build-engine-request
   {:draft {:id "draft-bl-property"
            :universe (mapv perp-instrument universe-ids)
            :objective {:kind :max-sharpe}
            :return-model {:kind :black-litterman
                           :views views}
            :risk-model {:kind :sample-covariance}
            :constraints {}}
    :history-data {:candle-history-by-coin
                   (into {}
                         (map (fn [id]
                                (let [coin (subs id 5)]
                                  [coin (candles coin)])))
                         history-ids)
                   :funding-history-by-coin {}}
    :market-cap-by-coin {}
    :as-of-ms 5000}))

(defn- outside-universe-warnings
  [request]
  (filterv #(= :black-litterman-view-outside-universe (:code %))
           (:warnings request)))

(deftest build-engine-request-partitions-black-litterman-views-by-eligible-universe-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [universe universe-and-history-gen
                               views views-gen]
                  (let [request (build-black-litterman-request universe views)
                        eligible-ids (set (keep :instrument-id
                                                (get-in request [:history :eligible-instruments])))
                        expected-kept (filterv #(inside? eligible-ids %) views)
                        expected-dropped (filterv #(not (inside? eligible-ids %)) views)
                        kept (get-in request [:return-model :views])
                        warnings (outside-universe-warnings request)]
                    (and (= (:history-ids universe) eligible-ids)
                         (= (mapv :id expected-kept) (mapv :id kept))
                         (= (mapv (fn [view]
                                    {:code :black-litterman-view-outside-universe
                                     :view-id (:id view)
                                     :instrument-ids (referenced-ids view)})
                                  expected-dropped)
                            (mapv #(select-keys % [:code :view-id :instrument-ids])
                                  warnings))
                         (= (count views) (+ (count kept) (count warnings)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private weight-entry-gen
  (gen/tuple (gen/elements (into view-id-pool ["" "  " nil]))
             (gen/elements [0 1 -1 0.5 js/NaN])))

(def ^:private weights-only-view-gen
  (gen/let [kind (gen/elements [:custom :basket nil])
            entries (gen/vector weight-entry-gen 0 4)]
    {:kind kind
     :weights (into {} entries)}))

(defn- live-weight-ids
  [view]
  (keep (fn [[id weight]]
          (when (and (string? id)
                     (not (str/blank? id))
                     (number? weight)
                     (js/isFinite weight)
                     (not (zero? weight)))
            id))
        (:weights view)))

(deftest filter-black-litterman-views-keeps-weights-views-touching-eligible-universe-property-test
  (let [filter-views #'request-builder/filter-black-litterman-views-for-universe
        result (tc/quick-check
                150
                (prop/for-all [eligible-ids (gen/fmap set (gen/vector (gen/elements pool-ids) 0 5))
                               raw-views (gen/vector weights-only-view-gen 0 5)
                               non-bl-kind (gen/elements [:historical-mean :ew-mean nil])]
                  (let [views (vec (map-indexed #(assoc %2 :id (str "w-" %1)) raw-views))
                        eligible-universe (mapv perp-instrument (sort eligible-ids))
                        touches? (fn [view] (boolean (some eligible-ids (live-weight-ids view))))
                        bl (filter-views {:kind :black-litterman :views views} eligible-universe)
                        non-bl-model {:kind non-bl-kind :views views}
                        non-bl (filter-views non-bl-model eligible-universe)]
                    (and (= (mapv :id (filter touches? views))
                            (mapv :id (get-in bl [:return-model :views])))
                         (= (mapv :id (remove touches? views))
                            (mapv :view-id (:warnings bl)))
                         (= {:return-model non-bl-model :warnings []} non-bl)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private editor-draft-path
  [:portfolio-ui :optimizer :black-litterman-editor])

(defn- black-litterman-run-state
  [universe-ids existing-views editor-draft editing-view-id]
  {:portfolio
   {:optimizer
    {:draft {:id "draft-bl-run"
             :universe (mapv perp-instrument universe-ids)
             :objective {:kind :max-sharpe}
             :return-model {:kind :black-litterman
                            :views existing-views}
             :risk-model {:kind :sample-covariance}
             :constraints {:long-only? true}
             :metadata {:dirty? false}}
     :history-data {:candle-history-by-coin {}
                    :funding-history-by-coin {}}
     :runtime {:as-of-ms 2500}}}
   :portfolio-ui
   {:optimizer
    {:black-litterman-editor
     (cond-> {:selected-kind :absolute
              :drafts {:absolute editor-draft}
              :errors {}}
       editing-view-id (assoc :editing-view-id editing-view-id))}}})

(defn- existing-view
  [idx instrument-id]
  {:id (str "existing-" idx)
   :kind :absolute
   :instrument-id instrument-id
   :return 0.1
   :confidence 0.5
   :weights {instrument-id 1}})

(def ^:private draft-shapes
  [:typed-touched :typed-untouched :bad-text-touched :bad-text-untouched
   :notes-only :outside-asset :empty :whitespace-only])

(def ^:private valid-draft-shapes
  #{:typed-touched :typed-untouched})

(def ^:private untouched-blank-draft-shapes
  #{:empty :whitespace-only})

(defn- editor-draft-for-shape
  [shape target return-pct bad-text]
  (let [base {:instrument-id target
              :return-text (str return-pct)
              :return-text-touched? true
              :confidence :medium
              :horizon :3m
              :notes ""}]
    (case shape
      :typed-touched base
      :typed-untouched (assoc base :return-text-touched? false)
      :bad-text-touched (assoc base :return-text bad-text)
      :bad-text-untouched (assoc base :return-text bad-text :return-text-touched? false)
      :notes-only (assoc base :return-text "" :return-text-touched? false :notes "my note")
      :outside-asset (assoc base :instrument-id "perp:NOTLISTED")
      :empty (assoc base :return-text "" :return-text-touched? false)
      :whitespace-only (assoc base :return-text "  " :return-text-touched? false :notes "   "))))

(def ^:private run-scenario-gen
  (gen/let [universe-ids (gen/fmap (comp vec distinct)
                                   (gen/vector (gen/elements pool-ids) 1 4))
            existing-targets (gen/vector (gen/elements universe-ids) 0 3)
            target (gen/elements universe-ids)
            return-pct (gen/choose -90 90)
            shape (gen/elements draft-shapes)
            bad-text (gen/elements ["abc" "1.2.3" "x%" "--"])
            editing-pick (gen/choose -1 2)]
    (let [existing (vec (map-indexed existing-view existing-targets))
          editing-index (when (< -1 editing-pick (count existing)) editing-pick)
          editing-view-id (when editing-index (:id (nth existing editing-index)))
          pending? (or (some? editing-view-id)
                       (not (contains? untouched-blank-draft-shapes shape)))]
      {:state (black-litterman-run-state universe-ids
                                         existing
                                         (editor-draft-for-shape shape target return-pct bad-text)
                                         editing-view-id)
       :pending? pending?
       :valid? (and pending? (contains? valid-draft-shapes shape))
       :editing-index editing-index
       :target target
       :return (/ return-pct 100)
       :existing existing})))

(defn- saved-views-before-pipeline
  [effects]
  (let [pipeline-index (first (keep-indexed (fn [idx effect]
                                              (when (= [:effects/run-portfolio-optimizer-pipeline] effect)
                                                idx))
                                            effects))]
    (when pipeline-index
      (some (fn [effect]
              (when (= :effects/save-many (first effect))
                (some (fn [[path value]]
                        (when (= contracts/draft-return-model-views-path path)
                          value))
                      (second effect))))
            (take pipeline-index effects)))))

(defn- pipeline-effect?
  [effects]
  (boolean (some #{[:effects/run-portfolio-optimizer-pipeline]} effects)))

(defn- saves-path?
  [effects path]
  (boolean
   (some (fn [effect]
           (case (first effect)
             :effects/save (= path (second effect))
             :effects/save-many (some #(= path (first %)) (second effect))
             false))
         effects)))

(defn- materialized-view-matches?
  [view target return]
  (and (= :absolute (:kind view))
       (= target (:instrument-id view))
       (< (js/Math.abs (- return (:return view))) 1e-12)))

(defn- valid-pending-run-materializes?
  [effects {:keys [target return existing editing-index]}]
  (let [saved (saved-views-before-pipeline effects)]
    (and (pipeline-effect? effects)
         (vector? saved)
         (if editing-index
           (and (= (count existing) (count saved))
                (= (:id (nth existing editing-index)) (:id (nth saved editing-index)))
                (materialized-view-matches? (nth saved editing-index) target return)
                (= (concat (take editing-index existing) (drop (inc editing-index) existing))
                   (concat (take editing-index saved) (drop (inc editing-index) saved))))
           (and (= (inc (count existing)) (count saved))
                (= existing (vec (butlast saved)))
                (materialized-view-matches? (last saved) target return))))))

(deftest run-from-draft-materializes-valid-pending-view-and-never-runs-invalid-one-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [state pending? valid?] :as scenario} run-scenario-gen]
                  (let [effects (run-actions/run-portfolio-optimizer-from-draft state)]
                    (cond
                      valid?
                      (valid-pending-run-materializes? effects scenario)

                      pending?
                      (and (not (pipeline-effect? effects))
                           (not (saves-path? effects contracts/draft-return-model-views-path))
                           (saves-path? effects (conj editor-draft-path :errors)))

                      :else
                      (and (pipeline-effect? effects)
                           (not (saves-path? effects contracts/draft-return-model-views-path))
                           (not (saves-path? effects (conj editor-draft-path :errors))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
