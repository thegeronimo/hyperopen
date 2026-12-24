(ns hyperopen.views.strategies-view-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [hyperopen.views.strategies.current-run :as current-run]
            [hyperopen.views.strategies.home :as home]
            [hyperopen.views.strategies.run-detail :as run-detail]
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
    (is (= 1 (count (nodes-with-role view "strategies-gate-status"))))
    (is (str/includes? (text-of view) "Not a number"))))

(deftest settings-says-which-run-a-new-account-applies-to
  (let [text "The open run stays on Main account. A change here applies to the next run."
        shown (fn [model] (nodes-with-role (sleeve-settings/settings-panel model) "strategies-account-note"))]
    (is (str/includes? (text-of (shown (assoc settings-model :account-note text))) text))
    (is (empty? (shown settings-model)))))

(deftest settings-says-why-a-sleeve-stays
  (let [text "This run is still open and may hold positions."
        shown (fn [model] (nodes-with-role (sleeve-settings/settings-panel model) "strategies-remove-error"))]
    (is (str/includes? (text-of (shown (assoc settings-model :remove-error text))) text))
    (is (empty? (shown settings-model)))))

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

(deftest settings-gate-status-and-flatten
  (let [view (sleeve-settings/settings-panel (assoc settings-model :gate-status :not-armed :can-flatten? true))
        flatten (first (nodes-with-role view "strategies-flatten"))]
    (is (str/includes? (text-of (nodes-with-role view "strategies-gate-status")) "Placement not armed in this browser"))
    (is (false? (:disabled (second flatten))))
    (is (= [[:actions/strategies-flatten "s1"]] (get-in flatten [1 :on :click])))
    (is (str/includes? (text-of view) "Never waits for the execution gate."))
    (is (str/includes? (text-of (nodes-with-role (sleeve-settings/settings-panel (assoc settings-model :gate-status :on))
                                                 "strategies-gate-status"))
                       "Placement on"))
    (is (str/includes? (text-of (nodes-with-role (sleeve-settings/settings-panel settings-model) "strategies-gate-status"))
                       "Placement off in this build"))))

(def live-run-model
  (-> run-model
      (assoc-in [:header :mode] :live)
      (assoc-in [:header :gate-status] :not-armed)
      (assoc :sleeve-id "s1" :run-state :entry-pending
             :approval {:state :pending :orders-count 4 :long-usd 5000 :short-usd 4000
                        :projected-margin-usd 1800 :window-end-clock "Sat 12:30 ET" :answered 0 :total 4})))

(deftest live-run-shows-approval-and-gate-chip
  (let [view (current-run/current-run-view live-run-model {})
        approve (first (nodes-with-role view "strategies-approve-entry"))
        text (text-of (nodes-with-role view "strategies-entry-approval"))]
    (is (= 1 (count (nodes-with-role view "strategies-entry-approval"))))
    (is (= [[:actions/strategies-approve-entry "s1"]] (get-in approve [1 :on :click])))
    (is (str/includes? text "4 orders"))
    (is (str/includes? text "$5,000"))
    (is (str/includes? text "$4,000"))
    (is (str/includes? text "$1,800"))
    (is (str/includes? text "Sat 12:30 ET"))
    (is (str/includes? (text-of (nodes-with-role view "strategies-gate-chip")) "Placement not armed in this browser"))
    (is (str/includes? (text-of (nodes-with-role view "strategies-run-state")) "Awaiting approval"))))

(deftest an-entry-that-cannot-be-approved-says-why
  (let [text "Placing orders is switched off. This entry cannot be approved."
        view (current-run/current-run-view (assoc-in live-run-model [:approval :refusal] text) {})
        approve (first (nodes-with-role view "strategies-approve-entry"))]
    (is (true? (:disabled (second approve))))
    (is (nil? (get-in approve [1 :on])))
    (is (str/includes? (text-of (nodes-with-role view "strategies-approval-refusal")) text))
    (is (empty? (nodes-with-role (current-run/current-run-view live-run-model {}) "strategies-approval-refusal")))))

(deftest a-send-that-did-not-happen-has-a-name
  (let [chip (fn [health]
               (first (nodes-with-role (current-run/current-run-view (assoc-in live-run-model [:header :runner-health] health) {})
                                       "strategies-runner-health-chip")))
        look (fn [health] (set (:class (second (chip health)))))]
    (doseq [[health label] [[:send-refused "Orders not sent"]
                            [:send-error "Runner send error"]
                            [:fills-lost "Runner stopped"]]]
      (is (= label (last (chip health))))
      (is (= (look :read-error) (look health))))
    (is (not= (look :read-error) (look :ok)))))

(deftest settings-say-what-going-live-means
  (let [view (sleeve-settings/settings-panel settings-model)]
    (is (str/includes? (text-of (nodes-with-role view "strategies-live-note"))
                       "Give a live strategy an account of its own."))
    (is (str/includes? (text-of view) "closes every position in the strategy's markets"))))

(deftest approved-run-shows-progress-without-button
  (let [model (assoc live-run-model :run-state :entering
                     :approval {:state :approved :orders-count 4 :answered 3 :total 4})
        view (current-run/current-run-view model {})]
    (is (empty? (nodes-with-role view "strategies-approve-entry")))
    (is (= "Approved" (peek (first (nodes-with-role view "strategies-approval-state")))))
    (is (= "3 of 4 orders answered" (peek (first (nodes-with-role view "strategies-approval-progress")))))))

(deftest paper-run-has-no-approval-or-gate-chip
  (let [view (current-run/current-run-view run-model {})]
    (is (empty? (nodes-with-role view "strategies-entry-approval")))
    (is (empty? (nodes-with-role view "strategies-gate-chip")))
    (is (empty? (nodes-with-role view "strategies-residual-alert")))
    (is (empty? (nodes-with-role view "strategies-open-run-detail")))))

(deftest gate-chip-texts
  (doseq [[status expected] [[:off-in-build "Placement off in this build"] [:on "Placement on"]]]
    (is (str/includes? (text-of (nodes-with-role (current-run/current-run-view
                                                  (assoc-in live-run-model [:header :gate-status] status) {})
                                                 "strategies-gate-chip"))
                       expected))))

(deftest order-columns-appear-after-entry
  (let [model (-> live-run-model
                  (assoc :show-orders? true :approval nil :run-state :entering)
                  (assoc-in [:table 0] {:coin "xyz:AAPL" :ticker "AAPL" :eligible? true :trade-href "/t"
                                        :order-filled -2 :order-avg-px 99.5 :order-cost-bps 50 :order-status :resting})
                  (assoc-in [:table 1 :trade-href] "/t2"))
        view (current-run/current-run-view model {})
        rows (nodes-with-role view "strategies-signal-row")
        text (text-of view)]
    (is (= 2 (count rows)))
    (is (str/includes? text "Filled"))
    (is (str/includes? text "Avg px"))
    (is (str/includes? text "Slippage (bps)"))
    (is (str/includes? (text-of (first rows)) "resting"))
    (is (str/includes? (text-of (first rows)) "+50.0"))
    (is (str/includes? (text-of (second rows)) "Thin book"))
    (is (not (str/includes? (text-of (current-run/current-run-view run-model {})) "Slippage")))))

(deftest residual-alert-and-run-detail-link
  (let [view (current-run/current-run-view (assoc live-run-model :residual-count 2 :approval nil
                                                  :run-detail-path "/strategies/x/runs/r1")
                                           {})]
    (is (str/includes? (text-of (nodes-with-role view "strategies-residual-alert"))
                       "2 positions still open after the exit window"))
    (is (= [[:actions/navigate "/strategies/x/runs/r1"]]
           (get-in (first (nodes-with-role view "strategies-open-run-detail")) [1 :on :click])))))

(deftest run-state-labels
  (doseq [[state label] [[:entry-pending "Awaiting approval"] [:entry-approved "Approved"] [:entering "Entering"]
                         [:exit-submitted "Closing"] [:flat "Flat"] [:aborted "Flattened"]
                         [:holding "Holding"] [nil "No run yet"]]]
    (is (= label (peek (shared/run-state-chip state "x"))) (str state)))
  (is (str/includes? (str (shared/run-state-chip :entry-pending "x")) "text-ho-warn")))

(deftest home-last-run-link
  (let [with-last (assoc-in home-model [:strategies 0 :sleeves 0 :last-run-summary] {:run-id "r1" :href "/strategies/x/runs/r1"})
        view (home/home-view with-last)]
    (is (= [[:actions/navigate "/strategies/x/runs/r1"]]
           (get-in (first (nodes-with-role view "strategies-open-last-run")) [1 :on :click])))
    (is (empty? (nodes-with-role (home/home-view home-model) "strategies-open-last-run")))))

(def run-detail-model
  {:run-id "r1" :strategy-name "Weekend relative reversal" :cycle-id "2027-W02" :provenance-label "live"
   :state :reconciled :back-href "/strategies/x"
   :result {:net-bps 7.7 :gross-bps 8 :cost-bps 0.3 :result-usd 77}
   :decomposition [{:key :paper-pnl :label "Paper basket P&L" :usd 120}
                   {:key :funding :label "Funding (not yet read)" :usd 0}
                   {:key :net :label "Net" :usd 77}]
   :orders [{:cloid "c1" :ticker "NVDA" :kind "entry" :side :buy :size 10 :limit-px 101 :filled 10 :avg-px 100.5
             :cost-bps 50 :fee 1.75 :fill-clock "Sat 12:00 local" :oracle-session "after hand-over" :unfilled 0
             :status "filled"}
            {:cloid "c2" :ticker "TSLA" :kind "entry" :side :sell :size 4 :unfilled 4 :status "rejected"
             :error "Insufficient margin" :oracle-session "-"}]
   :snapshots [{:step-id :reference :label "Reference snapshot" :provenance "live" :zone-clock "Fri 16:00 ET" :local-clock "x"}
               {:step-id :signal :label "Signal snapshot" :provenance "reconstructed" :zone-clock "Sat 11:00 ET" :local-clock "y"}]})

(deftest run-detail-renders-sections
  (let [view (run-detail/run-detail-view run-detail-model)]
    (doseq [role ["strategies-run-detail" "strategies-run-decomposition" "strategies-run-orders" "strategies-run-snapshots"]]
      (is (= 1 (count (nodes-with-role view role))) role))
    (is (= 3 (count (nodes-with-role view "strategies-run-decomposition-row"))))
    (is (= 2 (count (nodes-with-role view "strategies-run-order-row"))))
    (let [text (text-of view)]
      (is (str/includes? text "2027-W02"))
      (is (str/includes? text "Funding (not yet read)"))
      (is (str/includes? text "after hand-over"))
      (is (str/includes? text "Insufficient margin"))
      (is (str/includes? text "$1.75"))
      (is (str/includes? text "reconstructed"))
      (is (str/includes? text "Fri 16:00 ET"))
      (is (str/includes? text "+$77")))))

(deftest run-detail-missing-run
  (let [view (run-detail/run-detail-view nil)]
    (is (= 1 (count (nodes-with-role view "strategies-run-detail-missing"))))
    (is (empty? (nodes-with-role view "strategies-run-detail")))))
