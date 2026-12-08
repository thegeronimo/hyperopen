(ns hyperopen.views.trade-view-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.account-tab-modules :as account-tab-modules]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.tab-registry :as tab-registry]
            [hyperopen.views.account-info.test-support.fixtures :as fixtures]
            [hyperopen.views.account-info-view :as account-info-view]
            [hyperopen.views.asset-selector-view :as asset-selector-view]
            [hyperopen.views.chart.d3.hover-state :as chart-hover-state]
            [hyperopen.views.portfolio.test-support :as portfolio-support]
            [hyperopen.views.portfolio-view :as portfolio-view]
            [hyperopen.views.trade-view :as trade-view]
            [hyperopen.views.trade.test-support :as support]))

(def ^:private lazy-tabs
  (filterv account-tab-modules/lazy-tab? tab-registry/available-tabs))

(def ^:private module-op-gen
  (gen/tuple (gen/elements [:loading :loaded :failed])
             (gen/elements lazy-tabs)))

(def ^:private module-ops-gen
  (gen/vector module-op-gen 0 8))

(defn- apply-module-op
  [state [op tab]]
  (case op
    :loading (account-tab-modules/mark-account-tab-module-loading state tab)
    :loaded (account-tab-modules/mark-account-tab-module-loaded state tab)
    :failed (account-tab-modules/mark-account-tab-module-failed state tab (js/Error. "chunk"))
    :unrelated (assoc-in state [:account-info :unrelated-scratch] tab)))

(defn- state-after
  [ops]
  (reduce apply-module-op
          (assoc (support/active-asset-state)
                 :account-tab-modules (account-tab-modules/default-state))
          ops))

(deftest account-info-slice-distinguishes-every-lazy-module-state-property-test
  (let [select-state @#'trade-view/account-info-view-state
        result (tc/quick-check
                200
                (prop/for-all [ops-a module-ops-gen
                               ops-b module-ops-gen]
                  (let [state-a (state-after ops-a)
                        state-b (state-after ops-b)]
                    (= (= (:account-tab-modules state-a) (:account-tab-modules state-b))
                       (= (select-state state-a) (select-state state-b))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-info-slice-carries-lazy-module-state-verbatim-property-test
  (let [select-state @#'trade-view/account-info-view-state
        result (tc/quick-check
                100
                (prop/for-all [ops module-ops-gen]
                  (let [state (state-after ops)]
                    (= (:account-tab-modules state)
                       (:account-tab-modules (select-state state))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private call-gen
  (gen/tuple gen/boolean (gen/elements [:a :b :c])))

(deftest selector-scroll-snapshot-freezes-only-while-invalidation-key-is-unchanged-property-test
  (let [snapshot-fn @#'trade-view/selector-scroll-snapshot
        result (tc/quick-check
                200
                (prop/for-all [calls (gen/vector call-gen 1 12)]
                  (let [snapshot* (atom nil)
                        counter (atom 0)
                        compute! #(swap! counter inc)
                        outcome (reduce
                                 (fn [{:keys [last-key last-value ok?]} [freeze? invalidate-on]]
                                   (let [before @counter
                                         result (snapshot-fn snapshot* freeze? invalidate-on compute!)
                                         recomputed? (> @counter before)
                                         must-reuse? (and freeze?
                                                          (some? last-value)
                                                          (= invalidate-on last-key))]
                                     {:last-key (if recomputed? invalidate-on last-key)
                                      :last-value (if recomputed? result last-value)
                                      :ok? (and ok?
                                                (if must-reuse?
                                                  (and (not recomputed?)
                                                       (= result last-value))
                                                  (and recomputed?
                                                       (= result @counter))))}))
                                 {:last-key nil :last-value nil :ok? true}
                                 calls)]
                    (:ok? outcome))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private frozen-op-gen
  (gen/one-of [module-op-gen
               (gen/tuple (gen/return :unrelated) (gen/choose 0 1000000))]))

(def ^:private frozen-ops-gen
  (gen/vector frozen-op-gen 1 6))

(defn- observed-while-frozen
  [render! base-state ops observed-fn]
  (reduce (fn [{:keys [state expected-scratch ok?]} op]
            (let [next-state (apply-module-op state op)
                  modules-changed? (not= (:account-tab-modules state)
                                         (:account-tab-modules next-state))
                  expected-scratch* (if modules-changed?
                                      (get-in next-state [:account-info :unrelated-scratch])
                                      expected-scratch)
                  _ (render! next-state)
                  observed (observed-fn)]
              {:state next-state
               :expected-scratch expected-scratch*
               :ok? (and ok?
                         (= (:account-tab-modules next-state)
                            (:account-tab-modules observed))
                         (= expected-scratch*
                            (get-in observed [:account-info :unrelated-scratch])))}))
          {:state base-state
           :expected-scratch (get-in base-state [:account-info :unrelated-scratch])
           :ok? true}
          ops))

(deftest trade-view-selector-freeze-lets-every-lazy-module-change-through-and-nothing-else-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [ops frozen-ops-gen
                               tab (gen/elements lazy-tabs)
                               trial-id gen/uuid]
                  (let [seen (atom nil)
                        freeze?* (atom false)
                        base-state (-> (support/active-asset-state)
                                       (assoc-in [:account-info :selected-tab] tab)
                                       (assoc-in [:account-info :unrelated-scratch] trial-id)
                                       (assoc-in [:asset-selector :visible-dropdown] :asset-selector)
                                       (assoc :account-tab-modules (account-tab-modules/default-state)))]
                    (support/with-viewport-width
                      1280
                      (fn []
                        (with-redefs [asset-selector-view/asset-list-freeze-active? (fn [] @freeze?*)]
                          (support/with-account-surface-exports
                            {:account-info-view (fn [view-state & _]
                                                  (reset! seen view-state)
                                                  [:div {:data-role "stub-account-info"}])}
                            (fn []
                              (trade-view/trade-view base-state)
                              (reset! freeze?* true)
                              (:ok? (observed-while-frozen trade-view/trade-view
                                                           base-state
                                                           ops
                                                           #(deref seen)))))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest portfolio-hover-cache-lets-every-lazy-module-change-through-and-nothing-else-property-test
  (let [result (tc/quick-check
                40
                (prop/for-all [ops frozen-ops-gen
                               trial-id gen/uuid]
                  (let [seen (atom nil)
                        base-state (-> portfolio-support/sample-state
                                       (assoc :router {:path "/portfolio-hover-module-property"})
                                       (assoc-in [:account-info :unrelated-scratch] trial-id)
                                       (assoc :account-tab-modules (account-tab-modules/default-state)))
                        record! (fn [state & _]
                                  (reset! seen state)
                                  [:div {:data-role "stub-account-info"}])]
                    (chart-hover-state/clear-hover-state!)
                    (try
                      (with-redefs [account-info-view/account-info-view
                                    (fn
                                      ([state] (record! state))
                                      ([state options] (record! state options)))]
                        (portfolio-view/portfolio-view base-state)
                        (chart-hover-state/set-surface-hover-active! :portfolio true)
                        (:ok? (observed-while-frozen portfolio-view/portfolio-view
                                                     base-state
                                                     ops
                                                     #(deref seen))))
                      (finally
                        (chart-hover-state/clear-hover-state!))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private label-override-gen
  (gen/one-of [(gen/return nil)
               (gen/elements ["Interest" "Fills Ledger" "My Orders"])]))

(defn- lazy-tab-panel
  [tab label-override module-state]
  (with-redefs [account-tab-modules/resolved-tab-renderer (constantly nil)
                account-tab-modules/tab-ready? (constantly false)]
    (account-info-view/account-info-panel
     (-> fixtures/sample-account-info-state
         (assoc-in [:account-info :selected-tab] tab)
         (assoc :account-tab-modules module-state))
     (if label-override
       {:tab-label-overrides {tab label-override}}
       {}))))

(deftest pending-lazy-tab-names-its-route-label-and-failed-tab-offers-reselect-retry-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [tab (gen/elements lazy-tabs)
                               label-override label-override-gen
                               failure-message (gen/elements ["network error" "Timed out" "chunk 404"])
                               failed? gen/boolean]
                  (let [base-modules {:account-tab-modules (account-tab-modules/default-state)}
                        module-state (:account-tab-modules
                                      (if failed?
                                        (account-tab-modules/mark-account-tab-module-failed
                                         base-modules tab (js/Error. failure-message))
                                        (account-tab-modules/mark-account-tab-module-loading
                                         base-modules tab)))
                        label (or label-override (get tab-registry/tab-labels tab))
                        panel (lazy-tab-panel tab label-override module-state)
                        strings (set (hiccup/collect-strings panel))]
                    (if failed?
                      (let [failure (hiccup/find-by-data-role panel "account-tab-error")
                            retry (hiccup/find-by-data-role panel "account-tab-error-retry")]
                        (and (some? failure)
                             (contains? strings (str "Couldn't load " label "."))
                             (contains? strings failure-message)
                             (= [[:actions/select-account-info-tab tab]]
                                (get-in retry [1 :on :click]))))
                      (let [pending (hiccup/find-by-data-role panel "account-tab-loading")]
                        (and (some? pending)
                             (= "status" (get-in pending [1 :role]))
                             (contains? strings (str "Loading " label "..."))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- spinner-node?
  [node]
  (contains? (hiccup/node-class-set node) "animate-spin"))

(deftest legacy-account-info-loading-flag-never-replaces-an-eager-tab-property-test
  (let [result (tc/quick-check
                60
                (prop/for-all [tab (gen/elements [:balances :earn])
                               loading-flag (gen/elements [true false nil])]
                  (let [state (assoc-in fixtures/sample-account-info-state
                                        [:account-info :selected-tab] tab)
                        flagged (account-info-view/account-info-panel
                                 (assoc-in state [:account-info :loading] loading-flag))
                        plain (account-info-view/account-info-panel
                               (update state :account-info dissoc :loading))]
                    (and (= (hiccup/collect-strings plain)
                            (hiccup/collect-strings flagged))
                         (nil? (hiccup/find-first-node flagged spinner-node?))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
