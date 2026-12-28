(ns hyperopen.views.portfolio-view-hover-freeze-test
  (:require [cljs.test :refer-macros [deftest is use-fixtures]]
            [hyperopen.account-tab-modules :as account-tab-modules]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info-view :as account-info-view]
            [hyperopen.views.chart.d3.hover-state :as chart-hover-state]
            [hyperopen.views.portfolio-view :as portfolio-view]
            [hyperopen.views.portfolio.test-support :refer [sample-state]]))

(defn- node-children [node]
  (if (map? (second node))
    (drop 2 node)
    (drop 1 node)))

(defn- collect-strings [node]
  (cond
    (string? node) [node]
    (vector? node) (mapcat collect-strings (node-children node))
    (seq? node) (mapcat collect-strings node)
    :else []))

(defn- find-first-node [node pred]
  (cond
    (vector? node)
    (let [children (node-children node)]
      (or (when (pred node) node)
          (some #(find-first-node % pred) children)))

    (seq? node)
    (some #(find-first-node % pred) node)

    :else nil))

(use-fixtures :each
  (fn [f]
    (chart-hover-state/clear-hover-state!)
    (f)
    (chart-hover-state/clear-hover-state!)))

(deftest portfolio-view-freezes-shared-sections-while-chart-hover-is-active-test
  (let [route "/portfolio-hover-cache-test"
        base-state (assoc sample-state :router {:path route})
        initial-state (assoc-in base-state [:portfolio-ui :chart-tab] :account-value)
        updated-state (assoc-in base-state [:portfolio-ui :chart-tab] :pnl)
        tab-pressed? (fn [view data-role]
                       (true? (get-in (find-first-node view #(= data-role (get-in % [1 :data-role])))
                                      [1 :aria-pressed])))]
    (let [initial-view (portfolio-view/portfolio-view initial-state)]
      (is (true? (tab-pressed? initial-view "portfolio-chart-tab-account-value")))
      (is (not (true? (tab-pressed? initial-view "portfolio-chart-tab-pnl")))))
    (chart-hover-state/set-surface-hover-active! :portfolio true)
    (let [hover-view (portfolio-view/portfolio-view updated-state)
          hover-text (set (collect-strings hover-view))]
      (is (true? (tab-pressed? hover-view "portfolio-chart-tab-account-value")))
      (is (not (true? (tab-pressed? hover-view "portfolio-chart-tab-pnl"))))
      (is (contains? hover-text "Account Value")))
    (chart-hover-state/set-surface-hover-active! :portfolio false)
    (let [updated-view (portfolio-view/portfolio-view updated-state)]
      (is (true? (tab-pressed? updated-view "portfolio-chart-tab-pnl")))
      (is (not (true? (tab-pressed? updated-view "portfolio-chart-tab-account-value")))))))

(deftest portfolio-view-repaints-account-table-when-lazy-tab-chunk-lands-during-hover-test
  (let [route "/portfolio-hover-lazy-tab-test"
        base-state (-> sample-state
                       (assoc :router {:path route})
                       (assoc :account-tab-modules (account-tab-modules/default-state)))
        loading (account-tab-modules/mark-account-tab-module-loading base-state :open-orders)
        loaded (account-tab-modules/mark-account-tab-module-loaded loading :open-orders)
        calls (atom 0)]
    (with-redefs [account-info-view/account-info-view
                  (fn
                    ([_state]
                     (swap! calls inc)
                     [:div {:data-role "stub-account-info"}])
                    ([_state _options]
                     (swap! calls inc)
                     [:div {:data-role "stub-account-info"}]))]
      (portfolio-view/portfolio-view loading)
      (is (= 1 @calls) "first render should build the account table exactly once")
      (chart-hover-state/set-surface-hover-active! :portfolio true)
      (portfolio-view/portfolio-view loaded)
      (is (= 2 @calls)
          "hover cache must not hold back an account tab chunk that just arrived"))))

(deftest portfolio-view-repaints-when-vault-attribution-lands-during-hover-test
  (let [route "/portfolio-hover-vault-attribution-test"
        loading (-> sample-state
                    (assoc :router {:path route})
                    (assoc-in [:portfolio :vault-attribution] {:status :loading}))
        ready (assoc-in loading [:portfolio :vault-attribution] {:status :ready})
        calls (atom 0)]
    (with-redefs [account-info-view/account-info-view
                  (fn
                    ([_state] (swap! calls inc) [:div])
                    ([_state _options] (swap! calls inc) [:div]))]
      (portfolio-view/portfolio-view loading)
      (chart-hover-state/set-surface-hover-active! :portfolio true)
      (portfolio-view/portfolio-view ready)
      (is (= 2 @calls) "hover must not freeze the vault attribution loading state"))))

(deftest portfolio-view-follows-the-window-layout-size-during-hover-test
  (let [state (assoc sample-state :router {:path "/portfolio-hover-layout-size-test"})
        calls (atom 0)
        calls-at (fn [width]
                   (hiccup/with-viewport-width width #(portfolio-view/portfolio-view state))
                   @calls)]
    (with-redefs [account-info-view/account-info-view
                  (fn
                    ([_state] (swap! calls inc) [:div])
                    ([_state _options] (swap! calls inc) [:div]))]
      (is (= 1 (calls-at 1440)))
      (chart-hover-state/set-surface-hover-active! :portfolio true)
      (is (= 1 (calls-at 1300)) "sections stay while the layout size does")
      (is (= 2 (calls-at 1000)) "hover must not hold back the layout of another size")
      (is (= 2 (calls-at 1000)) "and they are kept again at the new size")
      (is (= 3 (calls-at 1440)) "also on the way back"))))
