(ns hyperopen.portfolio.optimizer.application.setup-readiness-history-load-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.portfolio.optimizer.application.setup-readiness :as setup-readiness]
            [hyperopen.portfolio.optimizer.application.view-model.setup :as setup-vm]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.portfolio.optimize.setup-actions :as setup-actions]
            [hyperopen.views.portfolio.optimize.setup-context :as setup-context]))

(def ^:private refresh-copy
  "Optimizer history is loaded; a background refresh is running.")

(defn- two-point-history
  [coin]
  [coin [{:time 1000 :close "100"} {:time 2000 :close "110"}]])

(defn- perp
  [coin]
  {:instrument-id (str "perp:" coin) :market-type :perp :coin coin})

(defn- history-load-state
  [{:keys [loaded-coins universe-coins load-status loaded-at-ms]}]
  {:asset-selector {:market-by-key {}}
   :portfolio
   {:optimizer
    {:draft {:universe (mapv perp universe-coins)
             :objective {:kind :minimum-variance}
             :return-model {:kind :historical-mean}
             :risk-model {:kind :diagonal-shrink}
             :constraints {:long-only? true}}
     :runtime {:as-of-ms 2500
               :stale-after-ms 5000
               :funding-periods-per-year 1095}
     :history-load-state (when load-status {:status load-status})
     :history-data (cond-> {:candle-history-by-coin (into {} (map two-point-history) loaded-coins)
                            :funding-history-by-coin {}}
                     (some? loaded-at-ms) (assoc :loaded-at-ms loaded-at-ms))}}})

(def ^:private coin-pool
  ["BTC" "ETH" "SOL" "DOGE" "AVAX" "LINK"])

(def ^:private history-load-case-gen
  (gen/let [loaded (gen/vector-distinct (gen/elements coin-pool) {:min-elements 1 :max-elements 4})
            missing (gen/frequency [[2 (gen/return [])]
                                    [1 (gen/vector-distinct (gen/elements ["APT" "SUI" "TIA"])
                                                            {:min-elements 1 :max-elements 2})]])
            status (gen/elements [nil :idle :loading :succeeded :failed])
            loaded-at (gen/one-of [(gen/return nil) (gen/large-integer* {:min 1})])]
    {:loaded-coins loaded
     :universe-coins (into loaded missing)
     :missing? (boolean (seq missing))
     :load-status status
     :loaded-at-ms loaded-at}))

(defn- surfaces
  [c]
  (let [readiness (setup-readiness/build-readiness (history-load-state c))
        load-state (when (:load-status c) {:status (:load-status c)})
        panel (setup-vm/readiness-panel-model readiness load-state)
        verdict (setup-vm/run-verdict readiness load-state)]
    {:readiness readiness
     :panel panel
     :verdict verdict
     :run (setup-actions/run-status {:run-triggerable? true
                                     :running? false
                                     :readiness readiness
                                     :asset-count (count (:universe-coins c))
                                     :verdict verdict})
     :icon (#'setup-context/verdict-value verdict)}))

(deftest history-load-status-gates-readiness-only-on-cold-load-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [c history-load-case-gen]
                  (let [{:keys [readiness]} (surfaces c)
                        loading? (= :loading (:load-status c))
                        refreshing? (and loading? (some? (:loaded-at-ms c)))]
                    (and (= refreshing? (:refreshing? readiness))
                         (cond
                           (and loading? (not refreshing?))
                           (and (false? (:runnable? readiness))
                                (= :history-loading (:reason readiness)))

                           (:missing? c)
                           (and (false? (:runnable? readiness))
                                (= :incomplete-history (:reason readiness)))

                           :else
                           (and (true? (:runnable? readiness))
                                (nil? (:reason readiness))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest refresh-over-loaded-history-reads-refreshing-never-loading-across-surfaces-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [c history-load-case-gen]
                  (let [{:keys [panel verdict run icon]} (surfaces c)
                        loading? (= :loading (:load-status c))
                        refreshing? (and loading? (some? (:loaded-at-ms c)))
                        spinner? (hiccup/contains-class? icon "animate-spin")]
                    (cond
                      (and loading? (not refreshing?))
                      (and (= :loading (get-in panel [:status :level]))
                           (= :loading (:level verdict))
                           (false? (:ready? run))
                           spinner?)

                      (:missing? c)
                      (and (= :blocked (:level verdict))
                           (not= refresh-copy (:copy panel))
                           (false? (:ready? run))
                           (not spinner?))

                      refreshing?
                      (and (= :refreshing (get-in panel [:status :level]))
                           (= {:level :refreshing :label "Refreshing…" :warning-count 0} verdict)
                           (= refresh-copy (:copy panel))
                           (= {:ready? true :tone :ready :label "Refreshing…"} run)
                           spinner?
                           (not (hiccup/contains-class? icon "text-success")))

                      :else
                      (and (= :ready (:level verdict))
                           (not= refresh-copy (:copy panel))
                           (= {:ready? true :tone :ready :label "Ready to run"} run)
                           (not spinner?)
                           (hiccup/contains-class? icon "text-success"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
