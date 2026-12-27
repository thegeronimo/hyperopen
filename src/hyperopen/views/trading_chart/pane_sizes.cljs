(ns hyperopen.views.trading-chart.pane-sizes
  "How the price and volume areas share the chart's height, and keeping what is
  drawn over them in place when their heights change."
  (:require [hyperopen.trade.pane-layout :as pane-layout]
            [hyperopen.views.trading-chart.runtime-state :as chart-runtime]
            [hyperopen.views.trading-chart.utils.chart-interop :as ci]))

(def ^:private release-events ["pointerup" "pointercancel"])

(defn- chart-panes
  [^js chart-obj]
  (let [^js chart (.-chart chart-obj)]
    (if (fn? (.-panes chart))
      (vec (.panes chart))
      [])))

(defn- price-and-volume
  "The chart's price and volume panes, or nil while the volume area is hidden."
  [^js chart-obj]
  (let [volume-index (.-volumePaneIndex chart-obj)
        panes (if volume-index (chart-panes chart-obj) [])]
    (when (contains? panes volume-index)
      [(first panes) (nth panes volume-index)])))

(defn- volume-stretch
  [chart-obj]
  (when-let [[_ ^js volume] (price-and-volume chart-obj)]
    (.getStretchFactor volume)))

(defn- share-on-chart
  [chart-obj]
  (when-let [[^js price ^js volume] (price-and-volume chart-obj)]
    (let [volume-part (.getStretchFactor volume)]
      (/ volume-part (+ volume-part (.getStretchFactor price))))))

(defn- set-share!
  [chart-obj share]
  (when-let [[^js price ^js volume] (price-and-volume chart-obj)]
    (let [both (+ (.getStretchFactor price) (.getStretchFactor volume))]
      (.setStretchFactor price (* both (- 1 share)))
      (.setStretchFactor volume (* both share)))))

(defn sync-share!
  "Give the volume area its saved share of the two, or the default one."
  [node chart-obj {:keys [volume-share on-volume-share-change]}]
  (let [share (or volume-share pane-layout/default-volume-share)
        unchanged? (= share (:volume-share (chart-runtime/get-state node)))]
    (chart-runtime/assoc-state! node
                                :volume-share share
                                :on-volume-share-change on-volume-share-change)
    (when-not unchanged?
      (set-share! chart-obj share))))

(defn- save-dragged-share!
  "The chart library moves the line between the two itself; keep where it was
  left."
  [node chart-obj]
  (let [{:keys [volume-share on-volume-share-change]} (chart-runtime/get-state node)
        share (:volume-share (pane-layout/normalize {:volume-share (share-on-chart chart-obj)}))]
    (when (and share
               volume-share
               (< 0.0005 (js/Math.abs (- share volume-share))))
      (chart-runtime/assoc-state! node :volume-share share)
      (when on-volume-share-change
        (on-volume-share-change share)))))

(defn- watch-drags!
  "Only a drag that moved the volume area's own edge changes the split, not one
  between the price and an added indicator."
  [node chart-obj]
  (let [pressed* (atom nil)
        on-release (fn [_]
                     (when-not (= @pressed* (volume-stretch chart-obj))
                       (save-dragged-share! node chart-obj)))
        on-press (fn [_]
                   (reset! pressed* (volume-stretch chart-obj))
                   (doseq [event-name release-events]
                     (.addEventListener js/window event-name on-release #js {:once true})))]
    (.addEventListener node "pointerdown" on-press true)
    (fn []
      (.removeEventListener node "pointerdown" on-press true)
      (doseq [event-name release-events]
        (.removeEventListener js/window event-name on-release)))))

(defn- watch-heights!
  [^js node chart-obj]
  (let [observer (js/ResizeObserver. (fn [_ ^js observer]
                                       (if (.-isConnected node)
                                         (ci/reposition-chart-overlays! chart-obj)
                                         (.disconnect observer))))
        frame (js/requestAnimationFrame
               (fn [_]
                 (doseq [^js pane (chart-panes chart-obj)]
                   (when-let [canvas (some-> (.getHTMLElement pane) (.querySelector "canvas"))]
                     (.observe observer canvas)))))]
    (fn []
      (js/cancelAnimationFrame frame)
      (.disconnect observer))))

(defn start!
  [node chart-obj context]
  (sync-share! node chart-obj context)
  (when (exists? js/ResizeObserver)
    (chart-runtime/assoc-state! node :pane-size-watchers [(watch-drags! node chart-obj)
                                                          (watch-heights! node chart-obj)])))

(defn stop!
  [node]
  (doseq [stop-watching! (:pane-size-watchers (chart-runtime/get-state node))]
    (stop-watching!)))
