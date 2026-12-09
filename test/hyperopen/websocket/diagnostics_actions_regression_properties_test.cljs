(ns hyperopen.websocket.diagnostics-actions-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.footer.diagnostics-drawer :as diagnostics-drawer]
            [hyperopen.views.l2-orderbook-view :as l2-orderbook-view]
            [hyperopen.views.l2-orderbook.panel :as panel]
            [hyperopen.views.trade-view :as trade-view]
            [hyperopen.views.trading-chart.toolbar :as toolbar]
            [hyperopen.websocket.diagnostics-actions :as diagnostics-actions]
            [hyperopen.websocket.diagnostics.view-model :as diagnostics-vm]))

(def ^:private flag-path
  [:websocket-ui :show-surface-freshness-cues?])

(def ^:private stored-flag-gen
  (gen/one-of [(gen/return ::absent)
               (gen/elements [nil true false 0 1 "" "on" :yes])]))

(defn- state-with-flag
  [flag]
  (if (= ::absent flag)
    {:websocket-ui {}}
    (assoc-in {} flag-path flag)))

(defn- saved-flag
  [effects]
  (when (and (= 1 (count effects))
             (= :effects/save (ffirst effects))
             (= flag-path (second (first effects))))
    (nth (first effects) 2)))

(deftest toggle-freshness-cues-saves-the-boolean-negation-of-the-stored-flag-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [flag stored-flag-gen]
                  (let [effects (diagnostics-actions/toggle-show-surface-freshness-cues (state-with-flag flag))
                        enabled? (and (not= ::absent flag) (boolean flag))
                        saved (saved-flag effects)
                        toggled-back (saved-flag (diagnostics-actions/toggle-show-surface-freshness-cues
                                                  (assoc-in {} flag-path saved)))]
                    (and (identical? (not enabled?) saved)
                         (identical? enabled? toggled-back)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest set-freshness-cues-saves-the-checked-value-as-boolean-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [flag stored-flag-gen
                               checked (gen/one-of [gen/boolean (gen/elements [nil 0 1 "" "true" :on])])]
                  (identical? (boolean checked)
                              (saved-flag (diagnostics-actions/set-show-surface-freshness-cues
                                           (state-with-flag flag)
                                           checked)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest diagnostics-freshness-switch-reflects-preference-and-dispatches-toggle-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [flag stored-flag-gen]
                  (let [enabled? (and (not= ::absent flag) (boolean flag))
                        state (-> (state-with-flag flag)
                                  (assoc-in [:websocket-ui :diagnostics-open?] true)
                                  (assoc :websocket {:health {:generated-at-ms 1000
                                                              :transport {:state :connected
                                                                          :freshness :live}}}))
                        vm (diagnostics-vm/footer-view-model state {:wall-now-ms 1000})
                        switch (hiccup/find-first-node (diagnostics-drawer/render (:diagnostics vm))
                                                       #(= "surface-freshness-toggle"
                                                           (:data-role (hiccup/node-attrs %))))
                        attrs (hiccup/node-attrs switch)]
                    (and (identical? enabled? (get-in vm [:diagnostics :show-surface-freshness-cues?]))
                         (= (if enabled? "true" "false") (:aria-checked attrs))
                         (= [[:actions/toggle-show-surface-freshness-cues]] (get-in attrs [:on :click]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private coin-gen
  (gen/elements ["BTC" "ETH" "SOL"]))

(def ^:private stream-health-gen
  (gen/let [stream-coin coin-gen
            status (gen/elements [:live :delayed :idle :n-a])
            age-ms (gen/choose 0 30000)]
    {:generated-at-ms 40000
     :streams {["l2Book" stream-coin nil nil nil]
               {:topic "l2Book"
                :status status
                :subscribed? true
                :last-payload-at-ms (- 40000 age-ms)
                :stale-threshold-ms 5000}
               ["trades" stream-coin nil nil nil]
               {:topic "trades"
                :status status
                :subscribed? true
                :last-payload-at-ms (- 40000 age-ms)
                :stale-threshold-ms 5000}}}))

(def ^:private orderbook-ui
  {:size-unit :base
   :size-unit-dropdown-visible? false
   :price-aggregation-dropdown-visible? false})

(defn- market-for
  [coin]
  {:market-type :perp :base coin :quote "USDC" :szDecimals 4})

(def ^:private orderbook-data
  {:bids [{:px "99" :sz "2"}] :asks [{:px "101" :sz "1"}]})

(defn- node-with-role
  [tree role]
  (hiccup/find-first-node tree #(= role (:data-role (hiccup/node-attrs %)))))

(defn- depth-dimmed?
  [tree]
  (contains? (hiccup/node-class-set (node-with-role tree "orderbook-depth-body")) "opacity-90"))

(defn- sole-l2-book-stream-delayed?
  [health]
  (= [:delayed] (keep (fn [[_ stream]] (when (= "l2Book" (:topic stream)) (:status stream)))
                      (:streams health))))

(deftest orderbook-panel-mounts-freshness-cue-and-dimming-only-when-enabled-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [coin coin-gen
                               health stream-health-gen
                               show? gen/boolean]
                  (let [tree (panel/l2-orderbook-panel coin (market-for coin) orderbook-data
                                                       (assoc orderbook-ui :price-aggregation-by-coin {coin :full})
                                                       health show?)]
                    (and (some? (node-with-role tree "orderbook-depth-body"))
                         (= show? (some? (node-with-role tree "orderbook-freshness-cue")))
                         (= (and show? (sole-l2-book-stream-delayed? health)) (depth-dimmed? tree))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest orderbook-view-and-trade-view-state-forward-the-freshness-preference-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [coin coin-gen
                               health stream-health-gen
                               flag stored-flag-gen]
                  (let [enabled? (and (not= ::absent flag) (boolean flag))
                        state (merge (state-with-flag flag)
                                     {:active-market (market-for coin)
                                      :orderbook-ui (assoc orderbook-ui :active-tab :orderbook)})
                        derived-enabled? (#'trade-view/surface-freshness-cues-enabled? state)
                        view-state (#'trade-view/orderbook-view-state
                                    state coin orderbook-data derived-enabled? health)
                        tree (l2-orderbook-view/l2-orderbook-view (assoc view-state :desktop-layout? true))]
                    (and (identical? enabled? derived-enabled?)
                         (identical? enabled? (:show-surface-freshness-cues? view-state))
                         (= enabled? (some? (node-with-role tree "orderbook-freshness-cue")))
                         (or enabled? (not (depth-dimmed? tree)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest chart-toolbar-mounts-freshness-cue-only-when-enabled-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [coin coin-gen
                               health stream-health-gen
                               flag stored-flag-gen]
                  (let [state (merge (state-with-flag flag)
                                     {:active-asset coin
                                      :websocket {:health health}})
                        enabled? (and (not= ::absent flag) (boolean flag))
                        tree (toolbar/chart-top-menu state)]
                    (= enabled? (some? (node-with-role tree "chart-freshness-cue"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
