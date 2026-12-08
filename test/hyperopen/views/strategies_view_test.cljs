(ns hyperopen.views.strategies-view-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [hyperopen.views.strategies.current-run :as current-run]
            [hyperopen.views.strategies.home :as home]
            [hyperopen.views.strategies.shared :as shared]
            [hyperopen.views.strategies.sleeve-settings :as sleeve-settings]))

(defn- nodes-with-role
  [tree role]
  (let [found (atom [])]
    (walk/postwalk
     (fn [x]
       (when (and (vector? x) (map? (second x)) (= role (:data-role (second x))))
         (swap! found conj x))
       x)
     tree)
    @found))

(defn- text-of
  [tree]
  (let [out (atom [])]
    (walk/postwalk (fn [x] (when (string? x) (swap! out conj x)) x) tree)
    (str/join " " @out)))

(def home-model
  {:strategies [{:id :weekend-relative-reversal
                 :name "Weekend relative reversal"
                 :version 1
                 :description "Trades the weekend gap."
                 :sleeves [{:id "s1" :mode :paper :armed? false :allocated-usd 12000
                            :account-label "Main account"
                            :next-step {:id :signal :label "Signal snapshot" :at-ms 1 :countdown-ms 3600000}}]}]
   :load-error nil})

(deftest home-renders-roles-and-copy
  (let [view (home/home-view home-model)]
    (is (= 1 (count (nodes-with-role view "strategies-home"))))
    (is (= 1 (count (nodes-with-role view "strategies-strategy-card"))))
    (is (= 1 (count (nodes-with-role view "strategies-sleeve-row"))))
    (is (= 1 (count (nodes-with-role view "strategies-add-sleeve"))))
    (is (= 1 (count (nodes-with-role view "strategies-paper-note"))))
    (is (empty? (nodes-with-role view "strategies-load-error")))
    (is (str/includes? (text-of view) "$12,000"))
    (is (str/includes? (text-of view) "Paused"))))

(deftest home-shows-load-error
  (is (= 1 (count (nodes-with-role (home/home-view (assoc home-model :load-error "boom"))
                                   "strategies-load-error")))))

(def run-model
  {:strategy-name "Weekend relative reversal"
   :header {:account-label "Main account" :mode :paper :armed? true
            :long-usd 5000 :short-usd 5000 :gross-usd 10000 :projected-margin-usd 2000
            :runner-health :not-started :paper-only-warning? true
            :next-step {:id :entry :label "Entry"}
            :countdown-label "01:00:00" :zone-clock "Sat 12:00 ET" :local-clock "Sat 17:00 local"}
   :table [{:coin "xyz:AAPL" :ticker "AAPL" :reference-mid 100.12345 :signal-mid 101 :own-move-bps 12.34
            :relative-move-bps -5 :target-usd -2500 :size 3 :executable-size 2.5 :eligible? true
            :trade-href "/trade/xyz:AAPL"}
           {:coin "xyz:TSLA" :ticker "TSLA" :eligible? false :exclusion-reason "Thin book"
            :trade-href "/trade/xyz:TSLA"}]
   :empty-reason nil})

(deftest current-run-renders-table-and-header
  (let [view (current-run/current-run-view run-model {})]
    (is (= 1 (count (nodes-with-role view "strategies-current-run"))))
    (is (= 1 (count (nodes-with-role view "strategies-signal-table"))))
    (is (= 2 (count (nodes-with-role view "strategies-trade-link"))))
    (is (= 1 (count (nodes-with-role view "strategies-countdown"))))
    (is (= 1 (count (nodes-with-role view "strategies-operating-model-warning"))))
    (is (= 1 (count (nodes-with-role view "strategies-open-settings"))))
    (doseq [role ["strategies-stat-long" "strategies-stat-short" "strategies-stat-gross" "strategies-stat-margin"]]
      (is (= 1 (count (nodes-with-role view role))) role))
    (let [text (text-of view)]
      (is (str/includes? text "-$2,500"))
      (is (str/includes? text "+12.3"))
      (is (str/includes? text "Thin book"))
      (is (str/includes? text "100.1235")))))

(def full-run-model
  (assoc run-model
         :sleeve-id "s1" :run-state :reconciled :cycle-id "2026-W01" :runner-note "journal slow"
         :step-log [{:step-label "Reference snapshot" :outcome "live" :note "ok" :zone-clock "Fri 16:00 ET" :local-clock "Fri 21:00 local"}
                    {:step-label "Reconcile" :outcome "reconciled" :zone-clock "Sun 20:30 ET" :local-clock "x"}]
         :result {:net-bps 12.5 :gross-bps 15 :cost-bps 2.5 :result-usd 125}
         :replay {:status :done :label "2 replay runs" :busy? false
                  :rows [{:id "a" :cycle-id "a" :eligible-count 6 :net-bps 5 :result-usd 50}]}
         :dev-clock {:enabled? true :label "system" :next-at-ms 42}))

(deftest current-run-renders-run-detail
  (let [view (current-run/current-run-view full-run-model {})]
    (is (= 1 (count (nodes-with-role view "strategies-run-state"))))
    (is (= 1 (count (nodes-with-role view "strategies-runner-health"))))
    (is (= 1 (count (nodes-with-role view "strategies-step-log"))))
    (is (= 2 (count (nodes-with-role view "strategies-step-log-row"))))
    (is (= 1 (count (nodes-with-role view "strategies-run-result"))))
    (is (= 1 (count (nodes-with-role view "strategies-replay"))))
    (is (= 1 (count (nodes-with-role view "strategies-replay-status"))))
    (is (= 1 (count (nodes-with-role view "strategies-replay-row"))))
    (is (str/includes? (text-of view) "journal slow"))
    (is (str/includes? (text-of view) "+$125"))
    (is (= [[:actions/strategies-start-replay "s1" 8]]
           (get-in (first (nodes-with-role view "strategies-replay-start")) [1 :on :click])))
    (is (false? (:disabled (second (first (nodes-with-role view "strategies-replay-start"))))))))

(deftest replay-button-disabled-while-busy
  (let [view (current-run/current-run-view (assoc-in full-run-model [:replay :busy?] true) {})]
    (is (true? (:disabled (second (first (nodes-with-role view "strategies-replay-start"))))))))

(deftest dev-clock-panel-only-when-enabled
  (let [view (current-run/current-run-view full-run-model {})]
    (is (= 1 (count (nodes-with-role view "strategies-dev-clock"))))
    (is (= [[:actions/strategies-set-dev-clock 42] [:actions/strategies-tick]]
           (get-in (first (nodes-with-role view "strategies-dev-jump")) [1 :on :click])))
    (is (= [[:actions/strategies-tick]]
           (get-in (first (nodes-with-role view "strategies-dev-tick")) [1 :on :click])))
    (is (= [[:actions/strategies-set-dev-clock nil] [:actions/strategies-tick]]
           (get-in (first (nodes-with-role view "strategies-dev-system")) [1 :on :click]))))
  (is (empty? (nodes-with-role (current-run/current-run-view (assoc-in full-run-model [:dev-clock :enabled?] false) {})
                               "strategies-dev-clock"))))

(deftest home-sleeve-run-state-chip
  (let [with-state (assoc-in home-model [:strategies 0 :sleeves 0 :run-state] :signal-taken)]
    (is (= 1 (count (nodes-with-role (home/home-view with-state) "strategies-sleeve-run-state"))))
    (is (empty? (nodes-with-role (home/home-view home-model) "strategies-sleeve-run-state")))))

(deftest current-run-empty-table-shows-reason
  (let [view (current-run/current-run-view (assoc run-model :table [] :empty-reason "No snapshot yet") {})]
    (is (= 1 (count (nodes-with-role view "strategies-empty-reason"))))
    (is (empty? (nodes-with-role view "strategies-trade-link")))))

(def settings-model
  {:sleeve {:id "s1" :account {:address "0xabc"}}
   :account-options [{:address "0xabc" :label "Main account" :kind :main}
                     {:address "0xdef" :label "Sub" :kind :sub}]
   :parameters [{:key :coins :label "Coins" :kind :coin-list :basis :backtest :value ["A" "B"]}
                {:key :reverse? :label "Reverse" :kind :boolean :basis :suggested :value true}
                {:key :threshold :label "Threshold" :kind :number :basis :backtest :value 5
                 :draft "x" :error "Not a number" :min 0 :max 10}]
   :allocated-usd 1000 :allocated-error nil :mode :live :armed? false :can-arm? false})

(deftest settings-panel-renders-controls
  (let [view (sleeve-settings/settings-panel settings-model)]
    (is (= 1 (count (nodes-with-role view "strategies-sleeve-settings"))))
    (is (= 1 (count (nodes-with-role view "strategies-account-select"))))
    (is (= 1 (count (nodes-with-role view "strategies-mode-paper"))))
    (is (= 1 (count (nodes-with-role view "strategies-mode-live"))))
    (is (= 1 (count (nodes-with-role view "strategies-allocated-input"))))
    (is (= 1 (count (nodes-with-role view "strategies-remove-sleeve"))))
    (is (= 3 (count (nodes-with-role view "strategies-parameter-basis"))))
    (is (= 1 (count (nodes-with-role view "strategies-parameter-threshold"))))
    (is (= "x" (:value (second (first (nodes-with-role view "strategies-parameter-threshold"))))))
    (is (:disabled (second (first (nodes-with-role view "strategies-arm-toggle")))))
    (is (:disabled (second (first (nodes-with-role view "strategies-flatten")))))
    (is (str/includes? (text-of view) "Live placement is not built in this release"))
    (is (str/includes? (text-of view) "Not a number"))))

(deftest settings-selects-the-sleeve-account
  (let [select (first (nodes-with-role (sleeve-settings/settings-panel settings-model) "strategies-account-select"))
        options (filter vector? (rest select))]
    (is (= [true false] (mapv #(boolean (:selected (second %))) options)))))

(deftest formatting-helpers
  (is (= "$1,234,568" (shared/format-usd 1234567.8)))
  (is (= "+$100" (shared/format-signed-usd 100)))
  (is (= "-4.0" (shared/format-bps -4)))
  (is (= "1.5" (shared/format-mid 1.5)))
  (is (= "-" (shared/format-usd nil))))
