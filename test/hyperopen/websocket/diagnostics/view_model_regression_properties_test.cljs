(ns hyperopen.websocket.diagnostics.view-model-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.trade.layout-actions :as layout-actions]
            [hyperopen.views.footer-view :as footer-view]
            [hyperopen.views.footer.connection-meter :as connection-meter]
            [hyperopen.views.l2-orderbook-view :as l2-orderbook-view]
            [hyperopen.views.trade-view :as trade-view]
            [hyperopen.views.trade-view.layout-state :as layout-state]
            [hyperopen.views.trade-view.shell :as trade-shell]
            [hyperopen.views.trade.test-support :as trade-support]
            [hyperopen.websocket.diagnostics.view-model :as diagnostics-vm]
            [hyperopen.websocket.health :as health]))

(def ^:private canonical-surfaces
  [:chart :orderbook :trades :ticket :account])

(def ^:private market-surfaces
  #{:chart :orderbook :trades})

(defn- mangle-case
  [text flips]
  (apply str (map (fn [ch upper?] (if upper? (str/upper-case ch) ch))
                  text
                  (concat flips (repeat false)))))

(def ^:private surface-input-gen
  (gen/one-of
   [(gen/fmap (fn [surface] {:input surface :canonical surface})
              (gen/elements canonical-surfaces))
    (gen/let [surface (gen/elements canonical-surfaces)
              flips (gen/vector gen/boolean 0 10)
              left (gen/elements ["" " " "  " "\t"])
              right (gen/elements ["" " " "\n"])]
      {:input (str left (mangle-case (name surface) flips) right)
       :canonical surface})
    (gen/fmap (fn [junk] {:input junk :canonical :chart})
              (gen/elements [nil "" "   " "trade" "book" :orderbooks :TRADES 42 "chart-x"]))]))

(deftest mobile-surface-normalization-keeps-every-canonical-surface-including-trades-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [input canonical]} surface-input-gen]
                  (let [normalized (layout-actions/normalize-trade-mobile-surface input)]
                    (and (= canonical normalized)
                         (= normalized (layout-actions/normalize-trade-mobile-surface normalized))
                         (= [[:effects/save [:trade-ui :mobile-surface] canonical]]
                            (layout-actions/select-trade-mobile-surface {} input))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private route-gen
  (gen/elements ["/trade" "/trade/BTC" "/portfolio" "/portfolio/history" "/vaults" "/optimize"]))

(defn- active-labels
  [vm]
  (set (keep #(when (:active? %) (:label %)) (get-in vm [:mobile-nav :items]))))

(deftest mobile-nav-highlights-markets-for-every-market-surface-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [input canonical]} surface-input-gen
                               route route-gen]
                  (let [vm (diagnostics-vm/footer-view-model {:router {:path route}
                                                              :trade-ui {:mobile-surface input}})
                        active (active-labels vm)]
                    (cond
                      (str/starts-with? route "/trade")
                      (= #{(cond
                             (contains? market-surfaces canonical) "Markets"
                             (= :ticket canonical) "Trade"
                             :else "Account")}
                         active)

                      (str/starts-with? route "/portfolio")
                      (= #{"Account"} active)

                      :else
                      (empty? active)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest mobile-trade-layout-shows-orderbook-panel-for-trades-surface-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [canonical]} surface-input-gen
                               funding-tooltip-open? gen/boolean]
                  (let [layout (layout-state/trade-layout false canonical funding-tooltip-open?)
                        orderbook-surface? (contains? #{:orderbook :trades} canonical)
                        panel-classes (set (:orderbook-panel-classes layout))]
                    (and (= orderbook-surface?
                            (:orderbook-panel-visible? layout)
                            (:mobile-orderbook-surface? layout))
                         (= orderbook-surface? (contains? panel-classes "block"))
                         (= (not orderbook-surface?) (contains? panel-classes "hidden"))
                         (= (contains? market-surfaces canonical)
                            (:mobile-market-surface? layout))
                         (= (= :chart canonical) (:chart-panel-visible? layout))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- has-data-role?
  [tree role]
  (some? (hiccup/find-first-node tree #(= role (:data-role (hiccup/node-attrs %))))))

(deftest mobile-surface-tabs-offer-chart-orderbook-and-trades-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [canonical]} surface-input-gen]
                  (let [tree (trade-shell/render-mobile-surface-tabs canonical {:layout {}})
                        buttons (hiccup/find-all-nodes tree #(= :button (first %)))
                        selected (filter #(contains? (hiccup/node-class-set %) "border-primary") buttons)]
                    (and (= [[[:actions/select-trade-mobile-surface :chart]]
                             [[:actions/select-trade-mobile-surface :orderbook]]
                             [[:actions/select-trade-mobile-surface :trades]]]
                            (mapv #(get-in (hiccup/node-attrs %) [:on :click]) buttons))
                         (= (if (contains? market-surfaces canonical)
                              [(str "trade-mobile-surface-button-" (name canonical))]
                              [])
                            (mapv #(:data-role (hiccup/node-attrs %)) selected))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- trades-tab-rendered?
  [tree]
  (or (has-data-role? tree "trades-column-headers-row")
      (str/includes? (hiccup/node-text tree) "No Trades Yet")))

(deftest mobile-orderbook-panel-opens-trades-tab-only-on-trades-surface-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [canonical]} surface-input-gen
                               stored-tab (gen/elements [:orderbook :trades nil])]
                  (let [panel-state (#'trade-view/mobile-orderbook-view-state
                                     {:coin "BTC"
                                      :orderbook-ui {:active-tab stored-tab}
                                      :loading true}
                                     canonical)
                        tree (l2-orderbook-view/l2-orderbook-view panel-state)
                        trades? (= :trades canonical)]
                    (and (false? (:show-tabs? panel-state))
                         (= (if trades? :trades :orderbook) (:active-tab-override panel-state))
                         (not (has-data-role? tree "orderbook-tabs-row"))
                         (= trades? (trades-tab-rendered? tree))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- trade-panel-context
  [viewport-width state]
  (trade-support/with-viewport-width
    viewport-width
    #(#'trade-view/trade-view-panel-context
      state
      (#'trade-view/trade-view-layout-context state))))

(deftest trade-view-wires-mobile-orderbook-panel-to-surface-specific-tab-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [input canonical]} surface-input-gen
                               stored-tab (gen/elements [:orderbook :trades nil])
                               viewport-width (gen/elements [375 430 1280 1600])]
                  (let [state (-> (trade-support/base-state)
                                  (assoc-in [:trade-ui :mobile-surface] input)
                                  (assoc-in [:orderbook-ui :active-tab] stored-tab))
                        desktop? (>= viewport-width 1024)
                        context (trade-panel-context viewport-width state)
                        desktop-state (:orderbook-panel-state context)
                        mobile-state (:mobile-orderbook-panel-state context)]
                    (and (= stored-tab (get-in desktop-state [:orderbook-ui :active-tab]))
                         (not (contains? desktop-state :active-tab-override))
                         (if desktop?
                           (nil? mobile-state)
                           (and (false? (:show-tabs? mobile-state))
                                (= (if (= :trades canonical) :trades :orderbook)
                                   (:active-tab-override mobile-state))
                                (= (dissoc desktop-state :websocket-health)
                                   (dissoc mobile-state :show-tabs? :active-tab-override :websocket-health))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- wrapper-with-class
  [tree class-name]
  (hiccup/find-first-node tree #(and (= :div (first %))
                                     (contains? (hiccup/node-class-set %) class-name))))

(deftest orderbook-panel-shell-renders-surface-specific-state-in-mobile-slot-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [surface (gen/elements [:orderbook :trades])
                               stored-tab (gen/elements [:orderbook :trades nil])
                               viewport-width (gen/elements [375 430 1280 1600])]
                  (let [state (-> (trade-support/base-state)
                                  (assoc-in [:trade-ui :mobile-surface] surface)
                                  (assoc-in [:orderbook-ui :active-tab] stored-tab))
                        desktop? (>= viewport-width 1024)
                        layout-context (trade-support/with-viewport-width
                                         viewport-width
                                         #(#'trade-view/trade-view-layout-context state))
                        panel-context (trade-panel-context viewport-width state)
                        tree (trade-shell/render-orderbook-panel-shell
                              desktop?
                              layout-context
                              panel-context
                              {:render-orderbook-panel l2-orderbook-view/l2-orderbook-view})
                        mobile-slot (wrapper-with-class tree "lg:hidden")
                        desktop-slot (wrapper-with-class tree "lg:block")]
                    (if desktop?
                      (and (not (trades-tab-rendered? mobile-slot))
                           (not (has-data-role? mobile-slot "orderbook-tabs-row"))
                           (has-data-role? desktop-slot "orderbook-tabs-row")
                           (= (= :trades stored-tab) (trades-tab-rendered? desktop-slot)))
                      (and (nil? (hiccup/find-first-node desktop-slot #(= :button (first %))))
                           (not (has-data-role? mobile-slot "orderbook-tabs-row"))
                           (= (= :trades surface) (trades-tab-rendered? mobile-slot)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private event-kinds
  [:connected :disconnected :reconnecting :gap-detected :reset])

(defn- open-diagnostics-state
  [timeline streams flag]
  {:router {:path "/trade"}
   :websocket {:health {:generated-at-ms 1700000000000
                        :transport {:state :connected
                                    :freshness :live
                                    :last-recv-at-ms 1699999999500}
                        :streams streams}}
   :websocket-ui (cond-> {:diagnostics-open? true
                          :diagnostics-timeline timeline}
                   (not= ::absent flag) (assoc :show-surface-freshness-cues? flag))})

(deftest diagnostics-timeline-previews-only-the-latest-three-events-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [kinds (gen/vector (gen/elements event-kinds) 0 30)
                               timeline-limit (gen/choose 1 40)]
                  (let [timeline (vec (map-indexed (fn [idx kind] {:event kind :at-ms (+ 1699999000000 idx)})
                                                   kinds))
                        vm (diagnostics-vm/footer-view-model
                            (open-diagnostics-state timeline {} ::absent)
                            {:wall-now-ms 1700000000000
                             :diagnostics-timeline-limit timeline-limit})
                        rows (get-in vm [:diagnostics :support :events])
                        expected (take-last (min 3 timeline-limit) timeline)]
                    (= (mapv (fn [{:keys [event at-ms]}] (str event "|" at-ms)) expected)
                       (mapv :key rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- stream-entries
  ([n] (stream-entries n (constantly :live)))
  ([n status-fn]
   (into {}
         (map (fn [idx]
                (let [topic (nth ["l2Book" "trades" "openOrders" "userFills" "clearinghouseState"] (mod idx 5))
                      group (case topic
                              ("l2Book" "trades") :market_data
                              ("openOrders" "userFills") :orders_oms
                              :account)
                      sub-key [topic (str "C" idx) nil nil nil]]
                  [sub-key {:group group
                            :topic topic
                            :subscribed? true
                            :status (status-fn idx)
                            :last-payload-at-ms 1699999999000}])))
         (range n))))

(deftest diagnostics-lists-every-problem-feed-up-to-the-cap-and-counts-the-rest-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [delayed-flags (gen/vector gen/boolean 0 30)]
                  (let [total (count delayed-flags)
                        delayed-count (count (filter true? delayed-flags))
                        streams (stream-entries total #(if (nth delayed-flags %) :delayed :live))
                        state (assoc-in (open-diagnostics-state [] streams ::absent)
                                        [:websocket :health :groups :market_data :worst-status]
                                        (if (pos? delayed-count) :delayed :live))
                        vm (diagnostics-vm/footer-view-model state {:wall-now-ms 1700000000000})
                        {:keys [more problems summary]} (get-in vm [:diagnostics :support :feeds])
                        leading-number #(js/parseInt % 10)]
                    (and (= (min 5 delayed-count) (count problems))
                         (= (max 0 (- delayed-count 5)) (if more (leading-number more) 0))
                         (cond
                           (zero? total) (= "No feeds in use" (:label summary))
                           (= total delayed-count) (nil? summary)
                           :else (= (- total delayed-count)
                                    (leading-number (:label summary))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- feeds-with-statuses
  [now-ms statuses]
  (into {}
        (map (fn [[group topic status]]
               [[topic "BTC" nil nil nil]
                {:group group
                 :topic topic
                 :subscribed? (not= :rejected status)
                 :status status
                 :last-payload-at-ms (- now-ms 12000)
                 :stale-threshold-ms (get {"l2Book" 5000 "trades" 10000} topic)
                 :descriptor {:type topic :coin "BTC"}}]))
        statuses))

(deftest footer-and-panel-never-disagree-about-the-connection-property-test
  (let [now-ms 1700000000000
        result (tc/quick-check
                400
                (prop/for-all [transport-state (gen/elements [:connected :connecting :reconnecting :disconnected])
                               freshness (gen/elements [:live :delayed :reconnecting :offline])
                               silence-ms (gen/elements [nil 200 7000 30000])
                               orders (gen/elements [:idle :n-a :rejected])
                               market (gen/elements [:idle :n-a :live :delayed :rejected])
                               trades (gen/elements [:idle :live :delayed :rejected])
                               trade-after-book? gen/boolean
                               account (gen/elements [:idle :n-a :rejected])]
                  (let [state (update-in (open-diagnostics-state [] {} ::absent)
                                         [:websocket :health]
                                         merge
                                         {:transport {:state transport-state
                                                      :freshness freshness
                                                      :last-recv-at-ms (when silence-ms (- now-ms silence-ms))}
                                          :streams (cond-> (feeds-with-statuses now-ms
                                                                                [[:orders_oms "openOrders" orders]
                                                                                 [:market_data "l2Book" market]
                                                                                 [:market_data "trades" trades]
                                                                                 [:account "clearinghouseState" account]])
                                                     trade-after-book?
                                                     (assoc-in [["trades" "BTC" nil nil nil] :last-payload-at-ms]
                                                               (- now-ms 300)))
                                          :groups {:orders_oms {:worst-status orders}
                                                   :market_data {:worst-status (health/worst-status market trades)}
                                                   :account {:worst-status account}}})
                        {:keys [connection-meter diagnostics]} (diagnostics-vm/footer-view-model state {:wall-now-ms now-ms})
                        {:keys [reason support title]} diagnostics
                        online? (= :online (:state diagnostics))
                        receiving? (and (= :connected transport-state)
                                        (= 200 silence-ms))
                        healthy-otherwise? (and receiving?
                                                (= :live freshness)
                                                (not-any? #{:rejected} [orders account]))
                        expected-online? (when healthy-otherwise?
                                           (case [market trades]
                                             ([:live :live] [:live :delayed] [:delayed :delayed]) true
                                             [:delayed :live] (not trade-after-book?)
                                             nil))]
                    (and (or (nil? expected-online?)
                             (= expected-online? online?))
                         (= ((juxt :label :tone) connection-meter)
                            (get {:online ["Online" :success]
                                  :delayed ["Delayed" :warning]
                                  :reconnecting ["Reconnecting" :warning]
                                  :offline ["Offline" :error]}
                                 (:state diagnostics)))
                         (= online? (= "Connected" title))
                         (= online? (nil? reason))
                         (or online?
                             receiving?
                             (and (not (str/includes? reason "still connected"))
                                  (not= "No problems" (get-in support [:feeds :summary :value]))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private flag-gen
  (gen/elements [::absent nil true false 1 "yes"]))

(deftest connection-meter-carries-freshness-cue-preference-as-boolean-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [flag flag-gen
                               open? gen/boolean]
                  (let [state (assoc-in (open-diagnostics-state [] {} flag)
                                        [:websocket-ui :diagnostics-open?] open?)
                        vm (diagnostics-vm/footer-view-model state {:wall-now-ms 1700000000000})
                        expected (and (not= ::absent flag) (boolean flag))]
                    (identical? expected
                                (get-in vm [:connection-meter :show-surface-freshness-cues?])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- latency-node
  [tree]
  (hiccup/find-first-node tree #(contains? (hiccup/node-class-set %) "hx-trigger-latency")))

(deftest connection-meter-shows-latency-only-when-freshness-cues-enabled-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [status (gen/elements [:live :delayed :reconnecting :offline])
                               latency-ms (gen/one-of [(gen/return nil) (gen/choose 1 2000)])
                               flag gen/boolean
                               active-bars (gen/choose 0 4)]
                  (let [latency-label (some-> latency-ms (str "ms"))
                        tree (connection-meter/render {:status status
                                                       :tone :success
                                                       :label "Live"
                                                       :bar-count 4
                                                       :active-bars active-bars
                                                       :latency-label latency-label
                                                       :show-surface-freshness-cues? flag})
                        node (latency-node tree)]
                    (if (and flag (= :live status) latency-label)
                      (str/includes? (hiccup/node-text node) latency-label)
                      (and (nil? node)
                           (or (nil? latency-label)
                               (not (str/includes? (hiccup/node-text tree) latency-label))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest diagnostics-popover-renders-inside-connection-slot-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [open? gen/boolean
                               stream-count (gen/choose 0 6)]
                  (let [state (assoc-in (open-diagnostics-state [] (stream-entries stream-count) false)
                                        [:websocket-ui :diagnostics-open?] open?)
                        tree (footer-view/footer-view state)
                        slot (hiccup/find-first-node tree #(= "footer-connection-slot"
                                                              (:data-role (hiccup/node-attrs %))))]
                    (and (some? slot)
                         (= open? (has-data-role? slot "connection-diagnostics-layer"))
                         (= open? (has-data-role? tree "connection-diagnostics-layer"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
