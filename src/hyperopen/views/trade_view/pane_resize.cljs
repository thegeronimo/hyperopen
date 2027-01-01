(ns hyperopen.views.trade-view.pane-resize
  "What the trade page's pane lines measure, move and save."
  (:require [hyperopen.system :as app-system]
            [hyperopen.trade.pane-layout :as pane-layout]
            [hyperopen.views.trade-view.pane-marks :as pane-marks]
            [hyperopen.views.ui.pane-line-drag :as pane-line-drag]))

(def ^:private market-bar-selector "[data-role='trade-market-bar']")

(defn- panel-rect
  [^js grid parity-id]
  (some-> (.querySelector grid (str "[data-parity-id='" parity-id "']"))
          (.getBoundingClientRect)))

(defn- market-bar-geometry
  [^js grid]
  (when-let [bar (some-> (.querySelector grid market-bar-selector) (.getBoundingClientRect))]
    {:market-bar-height (js/Math.round (.-height bar))
     :market-bar-bottom (js/Math.round (- (.-bottom bar) (.-top (.getBoundingClientRect grid))))}))

(defn- grid-geometry
  [^js grid]
  (pane-layout/on-page (merge (pane-line-drag/box-geometry (.-parentElement grid))
                              (market-bar-geometry grid))
                       (some-> app-system/store deref)))

(defn- on-screen-sizes
  [grid geometry saved]
  (let [^js book (panel-rect grid "trade-orderbook-panel")
        ^js account (panel-rect grid "trade-account-tables-panel")]
    (cond-> (pane-layout/sizes geometry saved)
      (and book (pane-layout/wide? geometry)) (assoc :book-width (js/Math.round (.-width book)))
      account (assoc :account-height (js/Math.round (.-height account))))))

(defn- live-sizes
  [{:keys [book-width account-height]}]
  {"--trade-live-book" (str book-width "px")
   "--trade-live-account" (str account-height "px")})

(def handlers
  (pane-line-drag/handlers
   {:grid "[data-role='trade-grid']"
    :marks "[data-role='trade-pane-marks']"
    :drag-attribute "data-trade-pane-drag"
    :geometry grid-geometry
    :box-geometry pane-line-drag/box-geometry
    :saved #(get-in % [:trade-ui :panes])
    :on-screen on-screen-sizes
    :sizes pane-layout/sizes
    :drag pane-layout/drag
    :press pane-layout/press
    :modes pane-layout/modes-on-screen
    :live-sizes live-sizes
    :draw pane-marks/marks
    :save (fn [geometry from to] [[:actions/set-trade-panes (pane-layout/patch geometry from to)]])
    :save-default (fn [line] [[:actions/set-trade-panes (pane-layout/default-patch line)]])
    :preview (fn [modes] [[:actions/preview-trade-panes modes]])
    :open-menu (fn [line] [[:actions/open-trade-pane-menu line]])
    :close-menu [[:actions/close-trade-pane-menu]]
    :measured (fn [geometry] [[:actions/measure-trade-panes geometry]])}))

(def on-box-mount
  (:on-box-mount handlers))

(defn on-market-bar-mount
  "Keep the market bar's height on the grid, where the panes below it read it."
  [{:replicant/keys [^js node]}]
  (when (exists? js/ResizeObserver)
    (.observe (js/ResizeObserver.
               (fn [_ ^js observer]
                 (if-let [^js grid (when (.-isConnected node) (.closest node "[data-role='trade-grid']"))]
                   (.setProperty (.-style grid) "--trade-market-bar-height" (str (.-height (.getBoundingClientRect node)) "px"))
                   (.disconnect observer))))
              node)))
