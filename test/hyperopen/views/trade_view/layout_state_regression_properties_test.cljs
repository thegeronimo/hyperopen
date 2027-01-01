(ns hyperopen.views.trade-view.layout-state-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.asset-selector.list-metrics :as list-metrics]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.active-asset.row :as row]
            [hyperopen.views.asset-selector.runtime :as asset-selector-runtime]
            [hyperopen.views.trade.order-form.test-support :as order-form-support]
            [hyperopen.views.trade.order-form-component-primitives :as primitives]
            [hyperopen.views.trade.order-form-component-sections :as sections]
            [hyperopen.views.trade.order-form-controls :as controls]
            [hyperopen.views.trade.order-form-footer :as footer]
            [hyperopen.views.trade.order-form-handlers :as handlers]
            [hyperopen.views.trade.test-support :as trade-support]
            [hyperopen.views.trade-view :as trade-view]
            [hyperopen.views.trade-view.layout-state :as layout-state]
            [hyperopen.views.trade-view.loading-shell :as loading-shell]
            [hyperopen.views.trading-chart.answers-chart :as answers-chart]
            [hyperopen.views.trading-chart.chart-type-dropdown :as chart-type-dropdown]
            [hyperopen.views.trading-chart.core :as chart-core]
            [hyperopen.views.trading-chart.timeframe-dropdown :as timeframe-dropdown]))

(def ^:private gen-viewport-width
  (gen/one-of [(gen/choose 320 2000)
               (gen/elements [1023 1024 1025 1280])]))

(def ^:private gen-mobile-surface
  (gen/elements [:chart :ticket :orderbook :account nil]))

(def ^:private gen-dropdown
  (gen/elements [nil :asset-selector :other]))

(def ^:private gen-chart-menu
  (gen/elements [nil :timeframes-dropdown-visible :chart-type-dropdown-visible :indicators-dropdown-visible]))

(def ^:private gen-market-type
  (gen/elements [:perp :outcome]))

(def ^:private gen-layout-input
  (gen/hash-map :width gen-viewport-width
                :surface gen-mobile-surface
                :funding-open? gen/boolean
                :dropdown gen-dropdown
                :chart-menu gen-chart-menu
                :market-type gen-market-type))

(defn- layout-for
  [{:keys [width surface funding-open? dropdown chart-menu market-type]}]
  (layout-state/trade-layout-state
   {:trade-ui {:mobile-surface surface}
    :asset-selector {:visible-dropdown dropdown}
    :chart-options (cond-> {:timeframes-dropdown-visible false} chart-menu (assoc chart-menu true))
    :active-market {:market-type market-type}}
   width
   funding-open?))

(deftest chart-panel-lifts-above-neighbours-only-for-what-opens-over-it-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [input gen-layout-input]
                  (let [layout (layout-for input)
                        classes (set (:chart-panel-classes layout))
                        desktop? (>= (:width input) 1024)
                        menu-open? (and desktop? (some? (:chart-menu input)))
                        lifted? (if desktop? menu-open? (:funding-open? input))]
                    (and (= menu-open? (:chart-menu-open? layout))
                         (if lifted?
                           (and (contains? classes "z-[159]")
                                (contains? classes "overflow-visible")
                                (not (contains? classes "overflow-hidden"))
                                (not (contains? classes "lg:overflow-clip")))
                           (and (not (contains? classes "z-[159]"))
                                (not (contains? classes "overflow-visible"))
                                (contains? classes "overflow-hidden")
                                (contains? classes "lg:overflow-clip")))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest open-asset-selector-lifts-the-market-bar-in-every-desktop-window-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [width (gen/choose 1024 2000)
                               surface gen-mobile-surface
                               market-type gen-market-type]
                  (let [classes (set (:desktop-active-asset-shell-classes
                                      (layout-for {:width width
                                                   :surface surface
                                                   :funding-open? false
                                                   :dropdown :asset-selector
                                                   :market-type market-type})))]
                    (and (contains? classes "lg:z-[160]")
                         (contains? classes "overflow-visible")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest asset-selector-alone-never-lifts-chart-panel-below-desktop-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [width (gen/choose 320 1023)
                               surface gen-mobile-surface
                               market-type gen-market-type]
                  (let [classes (set (:chart-panel-classes
                                      (layout-for {:width width
                                                   :surface surface
                                                   :funding-open? false
                                                   :dropdown :asset-selector
                                                   :market-type market-type})))]
                    (not (contains? classes "z-[159]")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest desktop-active-asset-shell-sticks-and-stacks-by-what-is-open-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [input gen-layout-input]
                  (let [classes (set (:desktop-active-asset-shell-classes (layout-for input)))
                        desktop? (>= (:width input) 1024)]
                    (and (contains? classes "lg:sticky")
                         (contains? classes "lg:top-0")
                         (if (or (:funding-open? input)
                                 (and desktop?
                                      (or (some? (:chart-menu input))
                                          (= :asset-selector (:dropdown input)))))
                           (and (contains? classes "lg:z-[160]")
                                (contains? classes "overflow-visible")
                                (not (contains? classes "lg:z-[130]")))
                           (and (contains? classes "lg:z-[130]")
                                (not (contains? classes "lg:z-[160]"))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest desktop-order-entry-panel-scrolls-vertically-without-horizontal-overflow-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [input gen-layout-input]
                  (let [layout (layout-for input)
                        classes (set (:order-entry-panel-classes layout))]
                    (or (:outcome-sheet? layout)
                        (and (contains? classes "lg:overflow-y-auto")
                             (contains? classes "lg:overflow-x-hidden")
                             (contains? classes "lg:[scrollbar-width:thin]"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest desktop-grid-minimums-leave-room-for-the-market-strip-on-laptops-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [input gen-layout-input]
                  (let [grid-style (:grid-style (layout-for input))]
                    (if (>= (:width input) 1024)
                      (and (= "12rem" (:--trade-chart-canvas-min-height grid-style))
                           (= "clamp(12rem, 30vh, 23rem)" (:--trade-account-panel-height grid-style))
                           (= "calc(var(--trade-chart-row-min-height) + var(--trade-account-panel-height))"
                              (:min-height grid-style)))
                      (nil? grid-style)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))


(def ^:private gen-label
  (gen/fmap #(str/join %) (gen/vector gen/char-alphanumeric 1 10)))

(def ^:private gen-price
  (gen/double* {:min 0.0001 :max 100000 :NaN? false :infinite? false}))

(def ^:private gen-timeframe
  (gen/elements [:1m :5m :15m :1h :4h :1d :1w]))

(def ^:private gen-chart-type
  (gen/elements (mapv :key chart-type-dropdown/supported-chart-types)))

(def ^:private dropdown-max-height
  "max-h-[max(8rem,calc(100vh_-_clamp(12rem,30vh,23rem)_-_17rem))]")

(defn- classes
  [node]
  (hiccup/node-class-set node))

(def ^:private gen-active-asset-input
  (gen/let [coin (gen/elements ["SOL" "BTC" "ETH" "HYPE"])
            mark gen-price
            change-pct (gen/double* {:min -50 :max 50 :NaN? false :infinite? false})
            volume (gen/choose 0 10000000)
            open-interest (gen/choose 0 1000000)
            funding (gen/double* {:min -0.01 :max 0.01 :NaN? false :infinite? false})]
    {:ctx {:coin coin :mark mark :oracle mark :change24h (* mark change-pct 0.01)
           :change24hPct change-pct :volume24h volume :openInterest open-interest :fundingRate funding}
     :market {:coin coin :symbol coin :base coin :market-type :perp}}))

(defn- statistics-scroll
  [{:keys [ctx market]}]
  (hiccup/find-by-data-role (row/active-asset-row ctx market {:visible-dropdown nil}
                                                  {:asset-selector {:missing-icons #{}}})
                            "active-asset-statistics-scroll"))

(deftest active-asset-selector-cell-stays-pinned-left-inside-statistics-scroller-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [input gen-active-asset-input]
                  (let [cell (hiccup/find-by-data-role (statistics-scroll input) "active-asset-selector-cell")
                        cell-classes (classes cell)]
                    (and (some? cell)
                         (every? cell-classes ["asset-strip-pinned-cell" "sticky" "left-0" "z-[1]" "self-stretch" "bg-base-200"])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest statistics-scroller-shows-focus-ring-only-for-keyboard-focus-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [input gen-active-asset-input]
                  (let [scroll-classes (classes (statistics-scroll input))]
                    (and (contains? scroll-classes "focus-visible:ring-1")
                         (not-any? #(str/starts-with? % "focus:ring") scroll-classes)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest asset-selector-list-height-tracks-viewport-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [render-limit (gen/choose 1 500)
                               scroll-top (gen/choose 0 5000)
                               suppress-empty? gen/boolean
                               reset-key (gen/one-of [(gen/return nil) gen-label])]
                  (let [container-classes (classes (asset-selector-runtime/asset-list
                                                    [] nil nil #{} #{} #{} render-limit scroll-top
                                                    suppress-empty? reset-key))]
                    (and (contains? container-classes
                                    (str "max-h-[clamp(6rem,calc(100vh-25rem),"
                                         (/ list-metrics/viewport-height-px 16)
                                         "rem)]"))
                         (contains? container-classes "overflow-y-auto")
                         (not (contains? container-classes "max-h-64"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- close-backdrops
  [node]
  (hiccup/find-all-nodes node #(and (= :button (first %))
                                    (contains? (classes %) "cursor-default")
                                    (some-> (:aria-label (hiccup/node-attrs %)) (str/starts-with? "Close ")))))

(defn- viewport-backdrop?
  [backdrop]
  (let [attrs (hiccup/node-attrs backdrop)]
    (and (contains? (classes backdrop) "fixed")
         (contains? (classes backdrop) "inset-0")
         (not (contains? (classes backdrop) "absolute"))
         (empty? (select-keys (:style attrs) [:left :top :width :height])))))

(def ^:private select-handler (fn [value] [[:actions/noop value]]))

(def ^:private gen-order-form-menu-input
  (gen/hash-map :tpsl-unit (gen/elements [:usd :roe-percent :position-percent "usd" nil])
                :tif (gen/elements [:gtc :ioc :alo nil])
                :margin-mode (gen/elements [:cross :isolated])
                :size-mode (gen/elements [:base :quote])
                :quote-symbol gen-label
                :base-symbol gen-label
                :ui-leverage (gen/choose 1 50)
                :max-leverage (gen/choose 1 100)
                :draft (gen/choose 1 100)))

(defn- open-order-form-menus
  [{:keys [tpsl-unit tif margin-mode size-mode quote-symbol base-symbol ui-leverage max-leverage draft]}]
  (let [leverage-handlers (:leverage (handlers/build-handlers))
        state (order-form-support/base-state {:type :limit}
                                             {:margin-mode-dropdown-open? true
                                              :leverage-popover-open? true
                                              :leverage-draft draft})]
    {:tpsl (#'sections/tpsl-unit-accessory tpsl-unit {:interactive? true :dropdown-open? true :menu-enabled? true
                                                      :on-select-tpsl-unit select-handler})
     :tif (sections/tif-inline-control {:tif tif} {:dropdown-open? true :on-select-tif select-handler})
     :size (#'controls/size-unit-accessory {:size-input-mode size-mode :quote-symbol quote-symbol
                                            :base-symbol base-symbol}
                                           {:dropdown-open? true :on-select-mode select-handler})
     :leverage (controls/leverage-row state margin-mode true true true ui-leverage draft max-leverage
                                      leverage-handlers)}))

(deftest order-form-menu-backdrops-cover-the-viewport-not-a-vmax-square-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [input gen-order-form-menu-input]
                  (let [backdrops (mapcat close-backdrops (vals (open-order-form-menus input)))
                        labels (set (map #(:aria-label (hiccup/node-attrs %)) backdrops))]
                    (and (= #{"Close TP/SL unit menu" "Close TIF menu" "Close size unit menu"
                              "Close margin mode menu" "Close leverage menu"}
                            labels)
                         (every? viewport-backdrop? backdrops)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest leverage-panel-is-centred-inside-the-ticket-column-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [input gen-order-form-menu-input]
                  (let [panel (hiccup/find-first-node (:leverage (open-order-form-menus input))
                                                      #(= "Adjust Leverage" (:aria-label (hiccup/node-attrs %))))
                        panel-classes (classes panel)]
                    (and (contains? panel-classes "left-[calc(50%-8.75rem)]")
                         (contains? panel-classes "w-[17.5rem]")
                         (not (contains? panel-classes "right-0"))
                         (not (contains? panel-classes "w-[320px]"))
                         (= "top center" (get-in (hiccup/node-attrs panel) [:style :--ui-dropdown-origin]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- tooltip-layers
  [node]
  (let [popup (hiccup/find-first-node node #(let [c (classes %)]
                                              (and (contains? c "pointer-events-none")
                                                   (contains? c "absolute")
                                                   (contains? c "bottom-full"))))
        arrow (hiccup/find-first-node popup #(let [c (classes %)]
                                               (and (contains? c "absolute") (contains? c "top-full"))))]
    {:popup popup :arrow arrow}))

(defn- left-anchored-tooltip?
  [node]
  (let [{:keys [popup arrow]} (tooltip-layers node)
        popup-classes (classes popup)
        arrow-classes (classes arrow)]
    (and (contains? popup-classes "left-0")
         (contains? popup-classes "w-[18rem]")
         (not-any? popup-classes ["right-0" "w-[400px]" "w-max"])
         (contains? arrow-classes "left-4")
         (not-any? arrow-classes ["left-1/2" "-translate-x-1/2"]))))

(deftest order-form-label-tooltips-open-rightward-inside-the-ticket-column-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [title gen-label
                               value gen-label
                               tooltip gen-label]
                  (let [metric (primitives/metric-row title value nil tooltip)
                        fees (#'footer/fees-label tooltip)
                        fees-body-classes (-> (tooltip-layers fees) :popup hiccup/node-children first classes)]
                    (and (left-anchored-tooltip? metric)
                         (left-anchored-tooltip? fees)
                         (not (contains? fees-body-classes "whitespace-nowrap"))
                         (some #{tooltip} (hiccup/collect-strings fees))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- chart-menu
  [view]
  (hiccup/find-first-node view #(let [c (classes %)]
                                  (and (contains? c "isolate") (contains? c "absolute")))))

(defn- scrollable-chart-menu?
  [menu]
  (let [menu-classes (classes menu)]
    (and (contains? menu-classes dropdown-max-height)
         (contains? menu-classes "overflow-y-auto")
         (contains? menu-classes "overscroll-contain")
         (not (contains? menu-classes "overflow-hidden")))))

(deftest chart-toolbar-menus-scroll-within-the-chart-panel-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [timeframe gen-timeframe
                               chart-type gen-chart-type
                               timeframe-open? gen/boolean
                               chart-type-open? gen/boolean]
                  (and (scrollable-chart-menu?
                        (chart-menu (timeframe-dropdown/timeframe-dropdown
                                     {:selected-timeframe timeframe
                                      :timeframes-dropdown-visible timeframe-open?})))
                       (scrollable-chart-menu?
                        (chart-menu (chart-type-dropdown/chart-type-dropdown
                                     {:selected-chart-type chart-type
                                      :chart-type-dropdown-visible chart-type-open?}))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- takes-what-the-row-leaves?
  [node]
  (let [host-classes (classes node)]
    (and (contains? host-classes "flex-1")
         (contains? host-classes "lg:min-h-0"))))

(deftest chart-canvas-hosts-never-outgrow-the-desktop-row-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [timeframe gen-timeframe
                               chart-type gen-chart-type
                               backfill-loading? gen/boolean
                               event-key gen-label
                               title gen-label
                               answers-loading? gen/boolean
                               route (gen/elements ["/trade" "/trade/BTC" "/trade/ETH"])]
                  (let [canvas (chart-core/chart-canvas [] chart-type {}
                                                        {:symbol "BTC" :timeframe-label "1D"
                                                         :venue "Hyperopen" :candle-data []}
                                                        timeframe
                                                        {:history-backfill-loading? backfill-loading?})
                        answers (hiccup/find-by-data-role
                                 (answers-chart/answers-chart {:event-key event-key :title title :lines []
                                                               :notes [] :loading? answers-loading?})
                                 "outcome-answers-canvas")
                        shell-host (hiccup/find-first-node
                                    (loading-shell/trade-chart-loading-shell
                                     {:router {:path route} :chart-options {:selected-timeframe timeframe}})
                                    #(contains? (classes %) "trading-chart-host"))]
                    (and (takes-what-the-row-leaves? canvas)
                         (takes-what-the-row-leaves? answers)
                         (takes-what-the-row-leaves? shell-host)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest trade-scroll-shell-shows-its-scrollbar-at-desktop-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [surface gen-mobile-surface
                               dropdown (gen/elements [nil :asset-selector])]
                  (let [state (-> (trade-support/base-state)
                                  (assoc-in [:trade-ui :mobile-surface] surface)
                                  (assoc-in [:asset-selector :visible-dropdown] dropdown))
                        shell-classes (classes (hiccup/find-by-data-role (trade-view/trade-view state)
                                                                         "trade-scroll-shell"))]
                    (and (contains? shell-classes "max-lg:scrollbar-hide")
                         (contains? shell-classes "overflow-y-auto")
                         (not (contains? shell-classes "scrollbar-hide"))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private fs (js/require "fs"))

(def ^:private institutional-css
  (delay (.readFileSync fs "src/styles/surfaces/institutional.css" "utf8")))

(defn- institutional-surface-painted?
  [selector]
  (some (fn [chunk]
          (let [[selectors body] (str/split chunk #"\{" 2)]
            (and body
                 (str/includes? selectors (str ":root[data-theme=\"institutional\"] " selector))
                 (str/includes? body "background-color: rgb(var(--ho-surface))"))))
        (str/split @institutional-css #"\}")))

(deftest institutional-theme-paints-pinned-selector-cell-like-the-strip-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [selector (gen/elements [".asset-strip-row" ".asset-strip-pinned-cell"])]
                  (boolean (institutional-surface-painted? selector))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
