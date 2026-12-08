(ns hyperopen.portfolio.optimizer.application.scenario-state-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.scenario-state :as scenario-state]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer-scenarios :as scenario-effects]))

(def ^:private hex-char-gen
  (gen/elements (vec "0123456789abcdef")))

(def ^:private canonical-address-gen
  (gen/fmap (fn [chars] (str "0x" (apply str chars)))
            (gen/vector hex-char-gen 40)))

(defn- recase
  [text upper-flags]
  (apply str (map (fn [ch upper?] (if upper? (str/upper-case ch) ch))
                  text
                  (concat upper-flags (repeat false)))))

(def ^:private spelled-address-gen
  (gen/let [canonical canonical-address-gen
            spelling (gen/elements [:canonical :mixed-case :padded])
            upper-flags (gen/vector gen/boolean 42)]
    {:canonical canonical
     :text (case spelling
             :canonical canonical
             :mixed-case (str "0x" (subs (recase canonical upper-flags) 2))
             :padded (str "  " canonical " "))}))

(def ^:private optional-address-gen
  (gen/frequency [[4 spelled-address-gen]
                  [1 (gen/return nil)]
                  [1 (gen/return {:canonical nil :text "0xnot-an-address"})]]))

(def ^:private scenario-id-gen
  (gen/fmap (fn [chars] (str "scn_" (apply str chars)))
            (gen/vector (gen/elements (vec "abcdefghijk0123456789")) 1 8)))

(defn- scenario-record-gen-with
  [address-gen]
  (gen/let [scenario-id scenario-id-gen
            address address-gen
            status (gen/elements [:saved :computed :draft])
            scenario-name (gen/elements ["Core" "Hedge" "Carry"])
            objective-kind (gen/elements [:max-sharpe :minimum-variance])]
    {:address address
     :record (cond-> {:schema-version 1
                      :id scenario-id
                      :name scenario-name
                      :status status
                      :config {:id scenario-id
                               :name scenario-name
                               :objective {:kind objective-kind}
                               :return-model {:kind :historical-mean}
                               :risk-model {:kind :diagonal-shrink}
                               :metadata {:dirty? false}}
                      :saved-run nil
                      :updated-at-ms 3000}
               address (assoc :address (:text address)))}))

(def ^:private scenario-record-gen
  (scenario-record-gen-with optional-address-gen))

(def ^:private addressed-scenario-record-gen
  (scenario-record-gen-with
   (gen/frequency [[4 spelled-address-gen]
                   [1 (gen/return {:canonical nil :text "0xnot-an-address"})]])))

(def ^:private base-state
  {:router {:path "/portfolio/optimize/draft"}
   :portfolio {:optimizer {}}})

(defn- active-scenario
  [state]
  (get-in state [:portfolio :optimizer :active-scenario]))

(defn- carries-record-address?
  [active record]
  (and (= (:id record) (:loaded-id active))
       (if (some? (:address record))
         (= (:address record) (:address active))
         (not (contains? active :address)))))

(def ^:private scenario-index
  {:ordered-ids [] :by-id {}})

(deftest save-success-keeps-record-address-on-active-scenario-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [record]} scenario-record-gen]
                  (let [state (scenario-state/apply-scenario-save-success
                               base-state scenario-index record 100 200)]
                    (carries-record-address? (active-scenario state) record))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest load-success-keeps-record-address-on-active-scenario-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [record]} scenario-record-gen
                               with-tracking? gen/boolean]
                  (let [state (if with-tracking?
                                (scenario-state/apply-scenario-load-success
                                 base-state (:id record) record
                                 {:status :idle :snapshots []} 100 200)
                                (scenario-state/apply-scenario-load-success
                                 base-state (:id record) record 100 200))]
                    (carries-record-address? (active-scenario state) record))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest manual-tracking-success-keeps-record-address-on-active-scenario-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [record]} scenario-record-gen]
                  (let [state (scenario-state/apply-manual-tracking-success
                               base-state scenario-index record)]
                    (carries-record-address? (active-scenario state) record))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- run-save-effect
  [state]
  (let [index-loads (atom [])
        store (atom state)
        env {:now-ms (fn [] 4200)
             :next-scenario-id (fn [_now-ms] "scn_next")
             :load-scenario-index! (fn [address]
                                     (swap! index-loads conj address)
                                     (js/Promise. (fn [_resolve _reject] nil)))}]
    (scenario-effects/save-portfolio-optimizer-scenario-effect env store {:name "Resaved"})
    {:index-loads @index-loads
     :state @store}))

(deftest save-effect-falls-back-to-active-scenario-address-without-wallet-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [wallet optional-address-gen
                               scenario-address optional-address-gen
                               scenario-id scenario-id-gen]
                  (let [state (cond-> (assoc-in base-state
                                                [:portfolio :optimizer :active-scenario]
                                                (cond-> {:loaded-id scenario-id
                                                         :status :saved
                                                         :read-only? false}
                                                  scenario-address (assoc :address (:text scenario-address))))
                                wallet (assoc :wallet {:address (:text wallet)}))
                        expected (or (:canonical wallet) (:canonical scenario-address))
                        {:keys [index-loads state]} (run-save-effect state)
                        save-status (get-in state [:portfolio :optimizer :scenario-save-state :status])]
                    (if expected
                      (and (= [expected] index-loads) (= :saving save-status))
                      (and (= [] index-loads) (= :failed save-status))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest loaded-scenario-resaves-to-its-own-address-without-wallet-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [record address]} addressed-scenario-record-gen]
                  (let [loaded (scenario-state/apply-scenario-load-success
                                base-state (:id record) record 100 200)
                        {:keys [index-loads]} (run-save-effect loaded)]
                    (= (if (:canonical address) [(:canonical address)] [])
                       index-loads))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
