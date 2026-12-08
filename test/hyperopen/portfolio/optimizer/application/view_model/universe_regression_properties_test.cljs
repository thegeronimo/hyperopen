(ns hyperopen.portfolio.optimizer.application.view-model.universe-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.universe-candidates :as universe-candidates]
            [hyperopen.portfolio.optimizer.application.view-model :as optimizer-view-model]
            [hyperopen.portfolio.optimizer.application.view-model.universe :as universe]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.setup-sections :as setup-sections]
            [hyperopen.views.portfolio.optimize.workspace-view :as workspace-view]))

(def ^:private vault-address "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

(def ^:private perp-instrument
  {:instrument-id "perp:BTC" :market-type :perp :coin "BTC"})

(def ^:private spot-instrument
  {:instrument-id "spot:@1" :market-type :spot :coin "@1"})

(def ^:private vault-instrument
  {:instrument-id (str "vault:" vault-address)
   :market-type :vault
   :coin (str "vault:" vault-address)
   :vault-address vault-address})

(def ^:private other-instrument
  {:instrument-id "perp:ETH" :market-type :perp :coin "ETH"})

(def ^:private whitespace-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements [\space \tab \newline]) 0 8)))

(def ^:private non-blank-query-gen
  (gen/let [before whitespace-gen
            letters (gen/vector (gen/elements [\a \b \c \1 \-]) 1 6)
            after whitespace-gen]
    (str before (apply str letters) after)))

(def ^:private candidate-market
  {:key "perp:BTC" :market-type :perp :coin "BTC" :symbol "BTC-USDC"})

(defn- section-model-call-count
  [query include-blank?]
  (let [calls (atom 0)
        stub (fn
               ([_state _universe _query]
                (swap! calls inc)
                [candidate-market])
               ([_state _universe _query _opts]
                (swap! calls inc)
                [candidate-market]))
        model (with-redefs [universe-candidates/candidate-markets stub]
                (universe/universe-section-model
                 {:portfolio-ui {:optimizer {:universe-search-query query}}}
                 {:universe [other-instrument]}
                 {:history-load-state {:status :idle}
                  :include-blank-candidates? include-blank?}))]
    {:calls @calls :model model}))

(deftest blank-search-never-ranks-candidates-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [query (gen/one-of [(gen/return nil) whitespace-gen])]
                  (let [{:keys [calls model]} (section-model-call-count query false)]
                    (and (zero? calls)
                         (empty? (:market-keys model))
                         (empty? (:markets model))
                         (empty? (:candidate-rows model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest non-blank-search-ranks-candidates-exactly-once-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [query non-blank-query-gen]
                  (let [{:keys [calls model]} (section-model-call-count query false)]
                    (and (= 1 calls)
                         (= ["perp:BTC"] (:market-keys model))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest blank-search-ranks-only-when-blank-candidates-requested-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [query whitespace-gen]
                  (= 1 (:calls (section-model-call-count query true)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private instrument-gen
  (gen/elements [perp-instrument spot-instrument vault-instrument]))

(def ^:private missing-codes
  [:missing-candle-history :missing-return-history :missing-vault-history
   :missing-history-coin :missing-vault-address])

(def ^:private insufficient-codes
  [:insufficient-candle-history :insufficient-return-history :insufficient-vault-history])

(def ^:private warning-code-gen
  (gen/one-of [(gen/return nil)
               (gen/elements missing-codes)
               (gen/elements insufficient-codes)
               (gen/return :history-assumption-required)]))

(def ^:private load-status-gen
  (gen/elements [:idle :loading :succeeded :failed]))

(def ^:private readiness-status-gen
  (gen/elements [nil :missing :insufficient :stale :stale-critical :rejected
                 :loaded-but-misaligned :aligned]))

(def ^:private cache-gen
  (gen/elements [nil :candles]))

(defn- state-with-cache
  [instrument cached? prefetch-status]
  (cond-> {}
    cached?
    (assoc-in (if (= :vault (:market-type instrument))
                (conj contracts/history-data-path
                      :vault-details-by-address (:vault-address instrument))
                (conj contracts/history-data-path
                      :candle-history-by-coin (:coin instrument)))
              (if (= :vault (:market-type instrument))
                {:rows [1]}
                [{:time 1000 :close "100"}]))

    prefetch-status
    (assoc-in (conj contracts/history-prefetch-path
                    :by-instrument-id (:instrument-id instrument) :status)
              prefetch-status)))

(defn- scenario-status
  [{:keys [instrument cached? prefetch load-status in-signature? eligible?
           warning-code readiness-status]}]
  (let [id (:instrument-id instrument)]
    (universe/selected-history-status
     (state-with-cache instrument cached? prefetch)
     {:request {:universe (if eligible? [instrument] [other-instrument])}
      :blocking-warnings (if warning-code
                           [{:code warning-code :instrument-id id}]
                           [])}
     {:status load-status
      :request-signature {:universe (if in-signature? [instrument] [other-instrument])}}
     (if readiness-status {id readiness-status} {})
     instrument)))

(def ^:private scenario-gen
  (gen/hash-map :instrument instrument-gen
                :cached? gen/boolean
                :prefetch (gen/elements [nil :queued :loading :done])
                :load-status load-status-gen
                :in-signature? gen/boolean
                :eligible? gen/boolean
                :warning-code warning-code-gen
                :readiness-status readiness-status-gen))

(deftest history-chip-is-never-missing-before-load-validated-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario scenario-gen]
                  (let [status (scenario-status scenario)]
                    (or (not= :missing status)
                        (and (= :succeeded (:load-status scenario))
                             (:in-signature? scenario))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest history-chip-is-never-insufficient-without-validation-or-cached-rows-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario scenario-gen]
                  (let [status (scenario-status scenario)]
                    (or (not= :insufficient status)
                        (:cached? scenario)
                        (and (= :succeeded (:load-status scenario))
                             (:in-signature? scenario))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest eligible-instrument-is-never-missing-or-insufficient-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario (gen/fmap #(assoc % :eligible? true) scenario-gen)]
                  (not (contains? #{:missing :insufficient} (scenario-status scenario)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest in-flight-load-reads-loading-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario (gen/fmap #(assoc %
                                                          :prefetch nil
                                                          :load-status :loading
                                                          :in-signature? true)
                                                  scenario-gen)]
                  (= :loading (scenario-status scenario))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unvalidated-ineligible-instrument-reads-pending-unless-cached-insufficient-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario (gen/let [base scenario-gen
                                                  load-status (gen/elements [:idle :failed])
                                                  status (gen/elements [nil :missing :insufficient])
                                                  in-signature? gen/boolean]
                                          (assoc base
                                                 :prefetch nil
                                                 :eligible? false
                                                 :load-status load-status
                                                 :in-signature? in-signature?
                                                 :readiness-status status))]
                  (let [insufficient-signal? (or (= :insufficient (:readiness-status scenario))
                                                 (some #{(:warning-code scenario)}
                                                       insufficient-codes))]
                    (= (if (and (:cached? scenario) insufficient-signal?)
                         :insufficient
                         :pending)
                       (scenario-status scenario)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest history-label-agrees-with-history-status-property-test
  (let [labels {:queued "queued" :loading "loading" :shared-gap "shared gap"
                :sufficient "sufficient" :stale "stale" :stale-critical "stale"
                :insufficient "insufficient" :rejected "rejected"
                :missing "missing" :pending "pending"}
        result (tc/quick-check
                150
                (prop/for-all [scenario scenario-gen]
                  (let [instrument (:instrument scenario)
                        id (:instrument-id instrument)
                        args [(state-with-cache instrument (:cached? scenario) (:prefetch scenario))
                              {:request {:universe (if (:eligible? scenario)
                                                     [instrument]
                                                     [other-instrument])}
                               :blocking-warnings (if (:warning-code scenario)
                                                    [{:code (:warning-code scenario)
                                                      :instrument-id id}]
                                                    [])}
                              {:status (:load-status scenario)
                               :request-signature {:universe (if (:in-signature? scenario)
                                                               [instrument]
                                                               [other-instrument])}}
                              (if (:readiness-status scenario)
                                {id (:readiness-status scenario)}
                                {})
                              instrument]]
                    (= (get labels (apply universe/selected-history-status args))
                       (apply universe/selected-history-label args)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- wired-readiness
  [{:keys [instrument eligible? requested? warning-code]}]
  (cond-> {:request {:universe (if eligible? [instrument] [other-instrument])}
           :blocking-warnings (if warning-code
                                [{:code warning-code :instrument-id (:instrument-id instrument)}]
                                [])}
    requested? (assoc-in [:request :requested-universe] [instrument])))

(defn- wired-load-state
  [{:keys [instrument load-status in-signature?]}]
  {:status load-status
   :request-signature {:universe (if in-signature? [instrument] [other-instrument])}})

(defn- expected-wired-status
  [scenario]
  (let [readiness (wired-readiness scenario)]
    (universe/selected-history-status
     (state-with-cache (:instrument scenario) (:cached? scenario) (:prefetch scenario))
     readiness
     (wired-load-state scenario)
     (setup-readiness/history-status-by-instrument readiness)
     (:instrument scenario))))

(def ^:private wired-scenario-gen
  (gen/let [base scenario-gen
            requested? gen/boolean
            eligible-idle? (gen/frequency [[1 (gen/return true)] [2 (gen/return false)]])]
    (cond-> (assoc base :requested? requested?)
      eligible-idle? (assoc :eligible? true :prefetch nil :load-status :idle))))

(defn- eligible-idle-scenario?
  [{:keys [eligible? prefetch load-status requested?]}]
  (and eligible? (nil? prefetch) (= :idle load-status) (not requested?)))

(defn- section-row-status
  [scenario]
  (let [instrument (:instrument scenario)
        model (universe/universe-section-model
               (state-with-cache instrument (:cached? scenario) (:prefetch scenario))
               {:universe [instrument]}
               {:readiness (wired-readiness scenario)
                :history-load-state (wired-load-state scenario)})]
    (some #(when (= (:instrument-id instrument) (:instrument-id %)) (:history-status %))
          (:selected-rows model))))

(deftest section-model-rows-carry-readiness-aware-history-status-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario wired-scenario-gen]
                  (let [status (section-row-status scenario)]
                    (and (= (expected-wired-status scenario) status)
                         (or (not (eligible-idle-scenario? scenario))
                             (= :sufficient status))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- control-rail-row-status
  [scenario]
  (let [instrument (:instrument scenario)
        rail (setup-sections/control-rail
              {:state (state-with-cache instrument (:cached? scenario) (:prefetch scenario))
               :draft {:universe [instrument]}
               :readiness (wired-readiness scenario)
               :history-load-state (wired-load-state scenario)})
        row (hiccup/find-by-data-role
             rail
             (str "portfolio-optimizer-universe-selected-row-" (:instrument-id instrument)))]
    (get-in row [1 :data-history-status])))

(deftest control-rail-row-chip-reflects-readiness-and-load-state-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [scenario wired-scenario-gen]
                  (let [status (control-rail-row-status scenario)]
                    (and (= (name (expected-wired-status scenario)) status)
                         (or (not (eligible-idle-scenario? scenario))
                             (= "sufficient" status))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private workspace-route "/portfolio/optimize/new")

(defn- workspace-state
  [{:keys [coin candle-count load-status in-signature?]}]
  (let [instrument {:instrument-id (str "perp:" coin) :market-type :perp :coin coin}]
    {:instrument instrument
     :state {:router {:path workspace-route}
             :portfolio
             {:optimizer
              {:draft {:universe [instrument]
                       :objective {:kind :minimum-variance}
                       :return-model {:kind :historical-mean}
                       :risk-model {:kind :diagonal-shrink}
                       :constraints {:long-only? true}}
               :history-data {:candle-history-by-coin
                              {coin (mapv (fn [i] {:time (* 1000 (inc i))
                                                   :close (str (+ 100 i))})
                                          (range candle-count))}
                              :funding-history-by-coin {}}
               :history-load-state {:status load-status
                                    :request-signature
                                    {:universe (if in-signature? [instrument] [other-instrument])}}
               :runtime {:as-of-ms 2500}}}}}))

(def ^:private workspace-scenario-gen
  (gen/hash-map :coin (gen/elements ["BTC" "SOL"])
                :candle-count (gen/elements [0 0 1 2 5])
                :load-status (gen/elements [:idle :succeeded :succeeded :failed :loading])
                :in-signature? (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])))

(deftest workspace-universe-row-chip-uses-workspace-readiness-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [scenario workspace-scenario-gen]
                  (let [{:keys [instrument state]} (workspace-state scenario)
                        {:keys [readiness history-load-state]}
                        (optimizer-view-model/workspace-model state workspace-route)
                        expected (universe/selected-history-status
                                  state readiness history-load-state
                                  (setup-readiness/history-status-by-instrument readiness)
                                  instrument)
                        row (hiccup/find-by-data-role
                             (workspace-view/workspace-view state workspace-route)
                             (str "portfolio-optimizer-universe-selected-row-"
                                  (:instrument-id instrument)))
                        status (get-in row [1 :data-history-status])]
                    (and (= (name expected) status)
                         (or (not (and (= :succeeded (:load-status scenario))
                                       (:in-signature? scenario)
                                       (zero? (:candle-count scenario))))
                             (= "missing" status))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- state-with-stored-load-state
  [scenario]
  (assoc-in (state-with-cache (:instrument scenario) (:cached? scenario) nil)
            contracts/history-load-state-path
            (wired-load-state scenario)))

(defn- selected-row-status
  [model instrument]
  (some #(when (= (:instrument-id instrument) (:instrument-id %)) (:history-status %))
        (:selected-rows model)))

(def ^:private stored-in-flight-scenario-gen
  (gen/fmap #(assoc % :prefetch nil :load-status :loading :in-signature? true)
            scenario-gen))

(deftest section-model-without-load-state-opt-reads-stored-in-flight-load-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario stored-in-flight-scenario-gen
                               arity (gen/elements [:draft-only :readiness-only :panel])]
                  (let [instrument (:instrument scenario)
                        state (state-with-stored-load-state scenario)
                        draft {:universe [instrument]}
                        model (case arity
                                :draft-only (universe/universe-section-model state draft)
                                :readiness-only (universe/universe-section-model
                                                 state draft
                                                 {:readiness (wired-readiness scenario)})
                                :panel (universe/universe-panel-model state draft))]
                    (and (= (wired-load-state scenario) (:history-load-state model))
                         (= :loading (selected-row-status model instrument))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private stored-validated-missing-scenario-gen
  (gen/let [base scenario-gen
            code (gen/elements missing-codes)]
    (assoc base
           :cached? false
           :prefetch nil
           :load-status :succeeded
           :in-signature? true
           :eligible? false
           :requested? false
           :warning-code code)))

(deftest section-model-without-load-state-opt-reads-stored-validated-load-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [scenario stored-validated-missing-scenario-gen]
                  (let [instrument (:instrument scenario)
                        model (universe/universe-section-model
                               (state-with-stored-load-state scenario)
                               {:universe [instrument]}
                               {:readiness (wired-readiness scenario)})]
                    (= :missing (selected-row-status model instrument)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
