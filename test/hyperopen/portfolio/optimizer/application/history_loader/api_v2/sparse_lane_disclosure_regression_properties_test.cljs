(ns hyperopen.portfolio.optimizer.application.history-loader.api-v2.sparse-lane-disclosure-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.view-model.universe :as universe-vm]
            [hyperopen.portfolio.optimizer.domain.constraints :as constraints]
            [hyperopen.views.portfolio.optimize.setup-universe :as setup-universe]))

(def ^:private row-asset-gen
  (gen/let [kind (gen/elements [:lane-vault :lane-vault :thin :dense :on-calendar-sparse])
            thin-observations (gen/choose 2 59)
            elapsed-days (gen/choose 90 900)]
    {:kind kind
     :observations (if (= :dense kind) 1200 thin-observations)
     :elapsed-days elapsed-days}))

(defn- row-readiness
  [by-id]
  {:request
   {:history
    {:raw-price-series-by-instrument
     (into {} (map (fn [[id {:keys [observations]}]] [id (vec (repeat observations {}))])) by-id)
     :off-calendar-instrument-ids (vec (keep (fn [[id {:keys [kind]}]]
                                               (when (= :lane-vault kind) id))
                                             by-id))
     :cadence-by-instrument
     (into {}
           (map (fn [[id {:keys [kind elapsed-days]}]]
                  [id {:sparse? (contains? #{:lane-vault :on-calendar-sparse} kind)
                       :off-calendar? (= :lane-vault kind)
                       :elapsed-days elapsed-days}]))
           by-id)}}})

(def ^:private expected-badge-by-kind
  {:lane-vault :sparse-history
   :thin :short-history
   :on-calendar-sparse :short-history
   :dense :ready})

(defn- hiccup-nodes
  [hiccup]
  (tree-seq coll? seq hiccup))

(defn- chip-badge-names
  [chip]
  (set (keep :data-badge (filter map? (hiccup-nodes chip)))))

(defn- chip-texts
  [chip]
  (set (filter string? (hiccup-nodes chip))))

(def ^:private other-badge-labels
  (set (vals (dissoc universe-vm/assumption-badge-labels :sparse-history))))

(defn- lane-row-reads-as-sparse-history?
  [row chip]
  (let [label (:assumption-badge-label row)
        tooltip (:assumption-badge-tooltip row)]
    (and (= "Sparse history" label)
         (not (contains? other-badge-labels label))
         (string? tooltip)
         (not (str/blank? tooltip))
         (= #{"sparse-history"} (chip-badge-names chip))
         (contains? (chip-texts chip) label)
         (contains? (chip-texts chip) tooltip))))

(deftest off-calendar-row-paints-a-sparse-history-chip-with-label-and-tooltip-property-test
  (let [render-chip #'setup-universe/assumption-workflow-chip
        result (tc/quick-check
                150
                (prop/for-all [assets (gen/vector row-asset-gen 1 6)]
                  (let [ids (mapv #(str "vault:asset-" %) (range (count assets)))
                        by-id (zipmap ids assets)
                        readiness (row-readiness by-id)
                        status-by-id (zipmap ids (repeat :aligned))]
                    (every? (fn [id]
                              (let [kind (:kind (by-id id))
                                    row (universe-vm/selected-row-model
                                         {} readiness nil status-by-id
                                         {:instrument-id id :market-type :vault :coin id})
                                    chip (render-chip row)]
                                (and (= (expected-badge-by-kind kind) (:assumption-badge row))
                                     (case kind
                                       :lane-vault (lane-row-reads-as-sparse-history? row chip)
                                       :dense (nil? chip)
                                       (= #{"short-history"} (chip-badge-names chip))))))
                            ids))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private group-summary-tail-by-code
  {:sparse-native-history
   " estimated from their own sparse samples, outside the shared daily window"
   :optimizer-history-api-legacy-fallback
   " served from Hyperliquid directly"})

(deftest lane-disclosure-group-summaries-count-assets-in-plain-words-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [code (gen/elements (vec (keys group-summary-tail-by-code)))
                               n (gen/choose 1 60)]
                  (= (str n
                          (if (= 1 n) " asset is" " assets are")
                          (get group-summary-tail-by-code code))
                     (setup-readiness/warning-code-summary code n))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private disclosure-warning-gen
  (gen/let [suffix (gen/choose 0 999)
            asset-name (gen/one-of [(gen/return nil)
                                    (gen/fmap #(str "Vault " %) (gen/choose 0 999))])
            observations (gen/choose 30 90)
            elapsed-tenths (gen/one-of [(gen/return nil) (gen/choose 900 20000)])]
    (let [instrument-id (str "perp:LANE" suffix)]
      {:instrument-id instrument-id
       :label (or asset-name (str "LANE" suffix))
       :request {:requested-universe
                 [(cond-> {:instrument-id instrument-id
                           :market-type :perp
                           :coin (str "LANE" suffix)}
                    asset-name (assoc :name asset-name))]}
       :observations observations
       :elapsed-days (when elapsed-tenths (/ elapsed-tenths 10))})))

(deftest lane-disclosure-messages-name-the-asset-and-its-sampling-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [instrument-id label request observations elapsed-days]}
                               disclosure-warning-gen]
                  (and (= (str label ": " observations " samples across "
                               (js/Math.round (or elapsed-days 0))
                               " days - estimated from its own samples, outside the shared daily window.")
                          (setup-readiness/warning-display-message
                           request
                           (cond-> {:code :sparse-native-history
                                    :instrument-id instrument-id
                                    :observations observations}
                             elapsed-days (assoc :elapsed-days elapsed-days))))
                       (= (str label ": served from Hyperliquid directly because the optimizer "
                               "history service has no record for it.")
                          (setup-readiness/warning-display-message
                           request
                           {:code :optimizer-history-api-legacy-fallback
                            :instrument-id instrument-id})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private capped-member-gen
  (gen/let [interval-count (gen/choose 2 400)
            off-calendar? gen/boolean]
    {:interval-count interval-count :off-calendar? off-calendar?}))

(defn- encode-sparse-members
  [members]
  (let [ids (mapv #(str "asset:" %) (range (count members)))]
    (assoc (constraints/encode-constraints
            {:universe (mapv (fn [id] {:instrument-id id}) ids)
             :history {:cadence-by-instrument
                       (zipmap ids (map (fn [{:keys [interval-count off-calendar?]}]
                                          (cond-> {:kind :sparse
                                                   :sparse? true
                                                   :interval-count interval-count}
                                            off-calendar? (assoc :off-calendar? true)))
                                        members))}
             :constraints {:long-only? false :max-asset-weight 1}})
           :ids ids)))

(defn- cap-percent-prefix
  [bound]
  (str "sparse history weight cap applied at " (js/Math.round (* 100 bound)) "% "))

(deftest off-calendar-cap-warning-blames-sample-spacing-not-interval-count-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [members (gen/vector capped-member-gen 1 6)]
                  (let [{:keys [ids upper-bounds warnings]} (encode-sparse-members members)
                        message-by-id (into {}
                                            (keep (fn [{:keys [code instrument-id message]}]
                                                    (when (= :sparse-history-weight-cap-applied code)
                                                      [instrument-id message])))
                                            warnings)]
                    (every? true?
                            (map (fn [id {:keys [interval-count off-calendar?]} bound]
                                   (let [message (get message-by-id id)]
                                     (cond
                                       off-calendar?
                                       (= (str (cap-percent-prefix bound)
                                               "because its samples are too far apart to join "
                                               "the shared daily window.")
                                          message)

                                       (< interval-count 60)
                                       (= (str (cap-percent-prefix bound)
                                               "based on " interval-count " native intervals.")
                                          message)

                                       :else (nil? message))))
                                 ids members upper-bounds)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
