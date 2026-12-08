(ns hyperopen.portfolio.optimizer.application.history-loader.alignment-status-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.view-model.universe :as universe-vm]
            [hyperopen.portfolio.optimizer.contracts :as contracts]))

(defn- quick-check-passes?
  [n property]
  (let [result (tc/quick-check n property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private readiness-ids
  ["perp:A" "perp:B" "perp:C" "vault:0xa" "vault:0xb" "perp:D"])

(def ^:private per-instrument-warning-gen
  (gen/elements [:missing-candle-history :missing-vault-history
                 :insufficient-candle-history :insufficient-vault-history]))

(def ^:private readiness-case-gen
  (gen/bind (gen/fmap vec (gen/shuffle readiness-ids))
            (fn [ids]
              (gen/hash-map :requested (gen/fmap #(vec (take % ids)) (gen/choose 1 (count ids)))
                            :aligned-mask (gen/vector gen/boolean (count ids))
                            :warning-codes (gen/vector (gen/one-of [(gen/return nil) per-instrument-warning-gen])
                                                       (count ids))
                            :common-gap? gen/boolean))))

(defn- readiness-from
  [{:keys [requested aligned-mask warning-codes common-gap?]}]
  (let [aligned (keep-indexed (fn [idx id] (when (nth aligned-mask idx) id)) requested)
        warnings (keep-indexed (fn [idx id]
                                 (when-let [code (nth warning-codes idx)]
                                   {:code code :instrument-id id}))
                               requested)]
    {:request {:requested-universe (mapv (fn [id] {:instrument-id id}) requested)
               :universe (mapv (fn [id] {:instrument-id id}) aligned)
               :warnings (cond-> (vec warnings)
                           common-gap? (conj {:code :insufficient-common-history
                                              :observations 1
                                              :required 2}))}
     :warnings []}))

(def ^:private status-for-per-instrument-warning
  {:missing-candle-history :missing
   :missing-vault-history :missing
   :insufficient-candle-history :insufficient
   :insufficient-vault-history :insufficient})

(defn- expected-history-status-by-id
  [{:keys [requested aligned-mask warning-codes common-gap?]}]
  (into {}
        (map-indexed (fn [idx id]
                       [id (cond
                             (some? (nth warning-codes idx))
                             (status-for-per-instrument-warning (nth warning-codes idx))

                             (nth aligned-mask idx)
                             :aligned

                             common-gap?
                             :loaded-but-misaligned

                             :else
                             :missing)]))
        requested))

(deftest every-requested-asset-reads-its-warning-then-alignment-then-shared-gap-status-property-test
  (quick-check-passes?
   200
   (prop/for-all [readiness-case readiness-case-gen]
     (= (expected-history-status-by-id readiness-case)
        (setup-readiness/history-status-by-instrument (readiness-from readiness-case))))))

(def ^:private load-case-gen
  (gen/hash-map :load-status (gen/elements [:succeeded :succeeded :idle :failed :loading])
                :signature-mask (gen/vector gen/boolean (count readiness-ids))
                :cached-mask (gen/vector gen/boolean (count readiness-ids))))

(defn- instrument-for
  [id]
  {:instrument-id id :coin id :market-type :perp})

(defn- load-state-from
  [{:keys [requested]} {:keys [load-status signature-mask]}]
  {:status load-status
   :request-signature {:universe (vec (keep-indexed (fn [idx id]
                                                      (when (nth signature-mask idx)
                                                        (instrument-for id)))
                                                    requested))}})

(defn- state-with-cached-candles
  [{:keys [requested]} {:keys [cached-mask]}]
  (reduce (fn [state [idx id]]
            (cond-> state
              (nth cached-mask idx)
              (assoc-in (conj contracts/history-data-path :candle-history-by-coin id)
                        [{:time-ms 1 :close 1}])))
          {}
          (map-indexed vector requested)))

(defn- expected-row-status-by-id
  [{:keys [requested aligned-mask] :as readiness-case} {:keys [load-status signature-mask cached-mask]}]
  (let [readiness-status-by-id (expected-history-status-by-id readiness-case)]
    (into {}
          (map-indexed
           (fn [idx id]
             (let [in-signature? (nth signature-mask idx)
                   validated? (and (= :succeeded load-status) in-signature?)
                   readiness-status (get readiness-status-by-id id)]
               [id (cond
                     (and (= :loading load-status) in-signature?) :loading
                     (= :loaded-but-misaligned readiness-status) :shared-gap
                     (nth aligned-mask idx) :sufficient
                     (= :insufficient readiness-status) (if (or validated? (nth cached-mask idx))
                                                          :insufficient
                                                          :pending)
                     validated? :missing
                     :else :pending)])))
          requested)))

(deftest universe-row-reads-shared-gap-missing-insufficient-or-pending-from-readiness-and-load-state-property-test
  (quick-check-passes?
   200
   (prop/for-all [readiness-case readiness-case-gen
                  load-case load-case-gen]
     (let [readiness (readiness-from readiness-case)
           status-by-id (setup-readiness/history-status-by-instrument readiness)
           history-load-state (load-state-from readiness-case load-case)
           state (state-with-cached-candles readiness-case load-case)]
       (= (expected-row-status-by-id readiness-case load-case)
          (into {}
                (map (fn [id]
                       [id (universe-vm/selected-history-status state readiness history-load-state
                                                                status-by-id (instrument-for id))]))
                (:requested readiness-case)))))))

(deftest universe-section-derives-row-history-statuses-from-readiness-property-test
  (quick-check-passes?
   100
   (prop/for-all [readiness-case readiness-case-gen
                  load-case load-case-gen]
     (let [readiness (readiness-from readiness-case)
           model (universe-vm/universe-section-model
                  (state-with-cached-candles readiness-case load-case)
                  {:universe (mapv instrument-for (:requested readiness-case))}
                  {:readiness readiness
                   :history-load-state (load-state-from readiness-case load-case)})]
       (and (= (expected-history-status-by-id readiness-case) (:history-status-by-id model))
            (= (expected-row-status-by-id readiness-case load-case)
               (into {} (map (juxt :instrument-id :history-status)) (:selected-rows model))))))))
