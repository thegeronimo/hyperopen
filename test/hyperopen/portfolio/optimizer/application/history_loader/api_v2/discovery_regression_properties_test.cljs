(ns hyperopen.portfolio.optimizer.application.history-loader.api-v2.discovery-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.history-loader.api-v2.discovery :as discovery]
            [hyperopen.portfolio.optimizer.application.history-warning-policy :as warning-policy]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.view-model.universe :as universe-vm]
            [hyperopen.portfolio.optimizer.contracts :as contracts]))

(def ^:private lower-alnum-gen
  (gen/elements (vec "abcdefghijklmnopqrstuvwxyz0123456789")))

(def ^:private upper-alnum-gen
  (gen/elements (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")))

(def ^:private dex-gen
  (gen/such-that #(not (contains? #{"perp" "hip3"} %))
                 (gen/fmap #(apply str %) (gen/vector lower-alnum-gen 1 6))))

(def ^:private base-gen
  (gen/fmap #(apply str %) (gen/vector upper-alnum-gen 1 6)))

(defn- hip3-alias
  [dex base]
  (str "hip3:" dex ":" base))

(defn- discovery-for
  [alias backend-id]
  (discovery/normalize-discovery
   {:status "ok"
    :instruments [{:instrument_id backend-id
                   :instrument_kind "perp"
                   :display_symbol "SYM"
                   :aliases {:hyperopen_market_key alias}
                   :history {:status "ok"
                             :quality_status "ok"}}]}))

(def ^:private local-market-gen
  (gen/let [dex dex-gen
            base base-gen
            key-prefix (gen/elements ["perp:" "hip3:" "" nil])
            coin? gen/boolean
            instrument-id-prefix (gen/elements ["perp:" "hip3:" nil])
            fields? gen/boolean
            backend-prefix (gen/elements ["hl:hip3:" "hl:perp:" "backend:"])]
    {:dex dex
     :base base
     :backend-id (str backend-prefix dex ":" base)
     :market (cond-> {:market-type :perp
                      :hip3? true}
               (some? key-prefix) (assoc :key (str key-prefix dex ":" base))
               coin? (assoc :coin (str dex ":" base))
               (some? instrument-id-prefix)
               (assoc :instrument-id (str instrument-id-prefix dex ":" base))
               fields? (assoc :dex dex :base base))}))

(defn- identifiable?
  [{:keys [market]}]
  (boolean (or (:key market) (:coin market) (:instrument-id market) (:dex market))))

(deftest hip3-market-in-any-local-form-resolves-backend-identity-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [dex base backend-id market]}
                               (gen/such-that identifiable? local-market-gen)]
                  (let [resolved (discovery/with-discovery-metadata
                                  market
                                  (discovery-for (hip3-alias dex base) backend-id))]
                    (and (= backend-id (:optimizer-history/instrument-id resolved))
                         (= :perp (:optimizer-history/instrument-kind resolved))
                         (= :ok (:optimizer-history/history-status resolved))
                         (= market (select-keys resolved (keys market)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest market-without-discovery-entry-is-returned-unchanged-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [dex base backend-id market]}
                               (gen/such-that identifiable? local-market-gen)]
                  (= market
                     (discovery/with-discovery-metadata
                      market
                      (discovery-for (hip3-alias dex (str base "Q")) backend-id)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private rejected-codes
  [:instrument-kind-mismatch
   :proxy-mapping-unapproved
   :proxy-validation-failed
   :rejected
   :validation-failed])

(def ^:private stale-codes
  [:stale-history
   :source-fetch-failed])

(def ^:private warning-gen
  (gen/let [kind (gen/elements [:rejected :stale])
            rejected-code (gen/elements rejected-codes)
            stale-code (gen/elements stale-codes)
            severity (gen/elements [nil "warning" "error"])
            serve-age-days (gen/one-of [(gen/return nil) (gen/choose 0 30)])]
    {:kind kind
     :warning (cond-> {:code (if (= kind :rejected) rejected-code stale-code)}
                severity (assoc :severity severity)
                serve-age-days (assoc :details {:serve-age-days serve-age-days}))}))

(deftest rejected-and-stale-warnings-never-read-as-missing-history-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [kind warning]} warning-gen]
                  (let [status (warning-policy/warning-history-status warning)]
                    (if (= kind :rejected)
                      (= :rejected status)
                      (contains? #{:stale :stale-critical} status)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private readiness-scenario-gen
  (gen/let [n (gen/choose 1 5)
            aligned-flags (gen/vector gen/boolean n)
            warning-kinds (gen/vector (gen/elements [nil :rejected :stale]) n)
            rejected-code (gen/elements rejected-codes)
            stale-code (gen/elements stale-codes)]
    (let [ids (mapv #(str "perp:A" %) (range n))]
      {:ids ids
       :aligned (set (keep-indexed (fn [idx id] (when (nth aligned-flags idx) id)) ids))
       :warning-kind-by-id (zipmap ids warning-kinds)
       :rejected-code rejected-code
       :stale-code stale-code})))

(defn- readiness-for
  [{:keys [ids aligned warning-kind-by-id rejected-code stale-code]}]
  {:request {:requested-universe (mapv (fn [id] {:instrument-id id}) ids)
             :universe (mapv (fn [id] {:instrument-id id}) (filter aligned ids))
             :warnings (vec (keep (fn [id]
                                    (case (get warning-kind-by-id id)
                                      :rejected {:code rejected-code :instrument-id id}
                                      :stale {:code stale-code :instrument-id id}
                                      nil))
                                  ids))}})

(deftest warning-status-outranks-aligned-status-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [ids aligned warning-kind-by-id] :as scenario}
                               readiness-scenario-gen]
                  (let [status-by-id (setup-readiness/history-status-by-instrument
                                      (readiness-for scenario))]
                    (every? (fn [id]
                              (= (case (get warning-kind-by-id id)
                                   :rejected :rejected
                                   :stale :stale
                                   (if (contains? aligned id) :aligned :missing))
                                 (get status-by-id id)))
                            ids))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private selected-status-scenario-gen
  (gen/let [coin base-gen
            readiness-status (gen/elements [:rejected :stale :aligned])
            prefetch-status (gen/elements [nil :queued :loading])
            load-status (gen/elements [nil :loading :succeeded])
            in-load-signature? gen/boolean
            eligible? gen/boolean
            cached? gen/boolean
            warning-code (gen/elements [nil :missing-candle-history :insufficient-candle-history])]
    {:coin coin
     :readiness-status readiness-status
     :prefetch-status prefetch-status
     :load-status load-status
     :in-load-signature? in-load-signature?
     :eligible? eligible?
     :cached? cached?
     :warning-code warning-code}))

(defn- selected-status-inputs
  [{:keys [coin prefetch-status load-status in-load-signature? eligible? cached? warning-code]}]
  (let [instrument {:instrument-id (str "perp:" coin)
                    :market-type :perp
                    :coin coin}
        instrument-id (:instrument-id instrument)
        other {:instrument-id "perp:OTHER" :market-type :perp :coin "OTHER"}]
    {:instrument instrument
     :state (cond-> {}
              prefetch-status
              (assoc-in (conj contracts/history-prefetch-path :by-instrument-id instrument-id :status)
                        prefetch-status)
              cached?
              (assoc-in (conj contracts/history-data-path :candle-history-by-coin coin)
                        [{:time 1 :close "1"} {:time 2 :close "2"}]))
     :readiness (cond-> {:request {:universe (if eligible? [other instrument] [other])}}
                  warning-code
                  (assoc :blocking-warnings [{:code warning-code :instrument-id instrument-id}]))
     :load-state (when load-status
                   {:status load-status
                    :request-signature {:universe (if in-load-signature? [instrument] [other])}})}))

(defn- expected-selected-status
  [{:keys [readiness-status prefetch-status load-status in-load-signature?]}]
  (cond
    (= :queued prefetch-status) :queued
    (= :loading prefetch-status) :loading
    (and (= :loading load-status) in-load-signature?) :loading
    (contains? #{:rejected :stale} readiness-status) readiness-status
    :else :sufficient))

(deftest rejected-and-stale-outrank-eligibility-but-not-in-flight-loads-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [readiness-status] :as scenario} selected-status-scenario-gen]
                  (let [{:keys [instrument state readiness load-state]} (selected-status-inputs scenario)
                        status-by-id {(:instrument-id instrument) readiness-status}
                        expected (expected-selected-status scenario)]
                    (and (= expected
                            (universe-vm/selected-history-status
                             state readiness load-state status-by-id instrument))
                         (= (name expected)
                            (universe-vm/selected-history-label
                             state readiness load-state status-by-id instrument))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private warning-copy-by-code
  {:rejected "backend rejected optimizer history."
   :source-fetch-failed "source refresh failed; cached optimizer history may be stale."})

(def ^:private labelled-warning-gen
  (gen/let [coin base-gen
            asset-name (gen/one-of [(gen/return nil)
                                    (gen/fmap #(str "Name " %) base-gen)])
            asset-symbol (gen/one-of [(gen/return nil)
                                      (gen/fmap #(str "SYM-" %) base-gen)])
            requested? gen/boolean
            code (gen/elements (vec (keys warning-copy-by-code)))]
    (let [instrument-id (str "perp:" coin)]
      {:code code
       :instrument-id instrument-id
       :request {:requested-universe
                 (if requested?
                   [(cond-> {:instrument-id instrument-id :market-type :perp :coin coin}
                      asset-name (assoc :name asset-name)
                      asset-symbol (assoc :symbol asset-symbol))]
                   [])}
       :expected-label (if requested?
                         (or asset-name asset-symbol coin)
                         instrument-id)})))

(deftest rejected-and-refresh-failure-warnings-read-as-sentences-about-the-asset-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [code instrument-id request expected-label]}
                               labelled-warning-gen]
                  (= (str expected-label ": " (get warning-copy-by-code code))
                     (setup-readiness/warning-display-message
                      request
                      {:code code :instrument-id instrument-id}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
