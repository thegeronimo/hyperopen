(ns hyperopen.views.trade-view.pane-resize
  "Moves the trade page's pane lines. While a line is dragged the grid follows
  CSS variables set here, so nothing re-renders; letting go saves the size
  once."
  (:require [hyperopen.system :as app-system]
            [hyperopen.trade.pane-layout :as pane-layout]
            [hyperopen.views.trade-view.pane-marks :as pane-marks]
            [nexus.registry :as nxr]
            [replicant.dom :as r]))

(def ^:private drag-threshold-px 3)
(def ^:private menu-delay-ms 220)
(def ^:private key-label-ms 1200)
(def ^:private measure-delay-ms 120)

(defonce ^:private drag* (atom nil))
(defonce ^:private press-moved?* (atom false))
(defonce ^:private line-clicked-last?* (atom false))
(defonce ^:private menu-timer* (atom nil))
(defonce ^:private label-timer* (atom nil))
(defonce ^:private measure-timer* (atom nil))

(defn- dispatch!
  [actions]
  (when app-system/store
    (nxr/dispatch app-system/store nil actions)))

(defn- saved-panes
  []
  (get-in @app-system/store [:trade-ui :panes]))

(defn- start-timer!
  [timer* f delay-ms]
  (js/clearTimeout @timer*)
  (reset! timer* (js/setTimeout f delay-ms)))

(defn- stop-timer!
  [timer*]
  (js/clearTimeout @timer*)
  (reset! timer* nil))

(defn- text-scale
  []
  (/ (js/parseFloat (.-fontSize (js/getComputedStyle (.-documentElement js/document))))
     16))

(defn- box-geometry
  [^js box]
  (let [rect (.getBoundingClientRect box)]
    {:width (js/Math.round (.-width rect))
     :height (js/Math.round (.-height rect))
     :viewport-width (.-innerWidth js/window)
     :viewport-height (.-innerHeight js/window)
     :text-scale (text-scale)}))

(defn- grid-of
  [^js line-node]
  (.closest line-node "[data-role='trade-grid']"))

(defn- grid-geometry
  [^js grid]
  (box-geometry (.-parentElement grid)))

(defn- line-of
  [^js line-node]
  (keyword (.getAttribute line-node "data-line")))

(defn- panel-rect
  [^js grid parity-id]
  (some-> (.querySelector grid (str "[data-parity-id='" parity-id "']"))
          (.getBoundingClientRect)))

(defn- on-screen-sizes
  [grid geometry]
  (let [saved (saved-panes)
        ^js book (panel-rect grid "trade-orderbook-panel")
        ^js account (panel-rect grid "trade-account-tables-panel")]
    (cond-> (pane-layout/sizes geometry saved)
      (and book (pane-layout/wide? geometry)) (assoc :book-width (js/Math.round (.-width book)))
      account (assoc :account-height (js/Math.round (.-height account))))))

(defn- marks-host
  [^js grid]
  (.querySelector grid "[data-role='trade-pane-marks']"))

(defn- draw-marks!
  [grid geometry line on-screen pointer]
  (stop-timer! label-timer*)
  (some-> (marks-host grid)
          (r/render (pane-marks/marks geometry line on-screen pointer))))

(defn- clear-marks!
  [grid]
  (stop-timer! label-timer*)
  (some-> (marks-host grid) r/unmount))

(defn- set-live-sizes!
  [^js grid line {:keys [book-width account-height]}]
  (let [^js style (.-style grid)]
    (.setProperty style "--trade-live-book" (str book-width "px"))
    (.setProperty style "--trade-live-account" (str account-height "px"))
    (.setAttribute grid "data-trade-pane-drag" (name line))))

(defn- clear-live-sizes!
  [^js grid]
  (let [^js style (.-style grid)]
    (.removeAttribute grid "data-trade-pane-drag")
    (.removeProperty style "--trade-live-book")
    (.removeProperty style "--trade-live-account")))

(defn- after-next-render!
  [f]
  (js/requestAnimationFrame (fn [_] (js/requestAnimationFrame (fn [_] (f))))))

(declare drag-listeners)

(defn- start-drag!
  [drag]
  (doseq [[event-name listener] drag-listeners]
    (.addEventListener js/window event-name listener true))
  (reset! drag* drag))

(defn- take-drag!
  []
  (let [drag @drag*]
    (doseq [[event-name listener] drag-listeners]
      (.removeEventListener js/window event-name listener true))
    (reset! drag* nil)
    drag))

(defn- release-pointer!
  [{:keys [^js node pointer-id]}]
  (when (.hasPointerCapture node pointer-id)
    (.releasePointerCapture node pointer-id)))

(defn- cancel-drag!
  []
  (when-let [{:keys [grid moved?] :as drag} (take-drag!)]
    (reset! press-moved?* true)
    (release-pointer! drag)
    (clear-live-sizes! grid)
    (when moved?
      (clear-marks! grid)
      (dispatch! [[:actions/preview-trade-panes nil]]))))

(defn- finish-drag!
  []
  (when-let [{:keys [grid geometry from on-screen moved?]} (take-drag!)]
    (if moved?
      (do (clear-marks! grid)
          (dispatch! [[:actions/set-trade-panes (pane-layout/patch geometry from on-screen)]])
          (after-next-render! #(when-not @drag* (clear-live-sizes! grid))))
      (clear-live-sizes! grid))))

(defn- move-drag!
  [{:keys [^js grid geometry line from modes]} dx dy client-x client-y]
  (let [on-screen (pane-layout/drag geometry from line dx dy)
        next-modes (pane-layout/modes-on-screen geometry on-screen)
        rect (.getBoundingClientRect grid)]
    (reset! press-moved?* true)
    (swap! drag* assoc :moved? true :on-screen on-screen :modes next-modes)
    (set-live-sizes! grid line on-screen)
    (draw-marks! grid geometry line on-screen {:x (- client-x (.-left rect))
                                               :y (- client-y (.-top rect))})
    (when-not (= modes next-modes)
      (dispatch! [[:actions/preview-trade-panes next-modes]]))))

(defn- dragging-pointer?
  [^js event]
  (= (.-pointerId event) (:pointer-id @drag*)))

(defn- on-drag-move
  [^js event]
  (when (dragging-pointer? event)
    (let [{:keys [x y moved?] :as drag} @drag*
          dx (- (.-clientX event) x)
          dy (- (.-clientY event) y)]
      (cond
        (zero? (.-buttons event))
        (finish-drag!)

        (or moved?
            (<= drag-threshold-px (+ (js/Math.abs dx) (js/Math.abs dy))))
        (move-drag! drag dx dy (.-clientX event) (.-clientY event))))))

(defn- on-drag-release
  [^js event]
  (when (dragging-pointer? event)
    (finish-drag!)))

(defn- on-drag-lost
  [^js event]
  (when (dragging-pointer? event)
    (cancel-drag!)))

(defn- on-drag-key
  [^js event]
  (when (= "Escape" (.-key event))
    (.preventDefault event)
    (.stopPropagation event)
    (cancel-drag!)))

(def ^:private drag-listeners
  "On the window while a line is held, so that a drag ends even when its line
  is gone by then."
  {"pointermove" on-drag-move
   "pointerup" on-drag-release
   "pointercancel" on-drag-lost
   "lostpointercapture" on-drag-lost
   "keydown" on-drag-key
   "resize" (fn [_] (cancel-drag!))})

(defn on-pointer-down
  [^js event]
  (when (and (zero? (.-button event)) (.-isPrimary event))
    (cancel-drag!)
    (stop-timer! menu-timer*)
    (let [node (.-currentTarget event)
          ^js grid (grid-of node)
          geometry (grid-geometry grid)
          from (on-screen-sizes grid geometry)]
      (.setPointerCapture node (.-pointerId event))
      (reset! press-moved?* false)
      (start-drag! {:node node
                    :grid grid
                    :line (line-of node)
                    :pointer-id (.-pointerId event)
                    :x (.-clientX event)
                    :y (.-clientY event)
                    :geometry geometry
                    :from from
                    :on-screen from
                    :modes (pane-layout/modes-on-screen geometry from)
                    :moved? false}))))

(defn- open-menu!
  [line-node]
  (clear-marks! (grid-of line-node))
  (dispatch! [[:actions/open-trade-pane-menu (line-of line-node)]]))

(defn on-line-click
  "Opens the menu, unless the click is the end of a drag. One made without a
  pointer, by a screen reader, has no `detail`."
  [^js event]
  (reset! line-clicked-last?* true)
  (when (or (zero? (.-detail event)) (not @press-moved?*))
    (let [line-node (.-currentTarget event)]
      (start-timer! menu-timer* #(open-menu! line-node) menu-delay-ms))))

(defn- set-default!
  [line-node]
  (dispatch! [[:actions/set-trade-panes (pane-layout/default-patch (line-of line-node))]]))

(defn on-double-click
  [^js event]
  (stop-timer! menu-timer*)
  (set-default! (.-currentTarget event)))

(defn on-menu-click
  "The second click of a slow double-click on a line lands on the menu that the
  first one opened. It still means the default."
  [^js event]
  (let [[line-clicked-last?] (reset-vals! line-clicked-last?* false)]
    (when (and line-clicked-last? (< 1 (.-detail event)))
      (.stopPropagation event)
      (set-default! (.-currentTarget event)))))

(defn- press-key!
  [^js event line]
  (let [grid (grid-of (.-currentTarget event))
        geometry (grid-geometry grid)
        from (pane-layout/sizes geometry (saved-panes))]
    (when-let [on-screen (pane-layout/press geometry from line (.-key event) (.-shiftKey event))]
      (.preventDefault event)
      (dispatch! [[:actions/set-trade-panes (pane-layout/patch geometry from on-screen)]])
      (draw-marks! grid geometry line on-screen nil)
      (start-timer! label-timer* #(clear-marks! grid) key-label-ms))))

(defn on-key-down
  [^js event]
  (let [line-node (.-currentTarget event)
        line (line-of line-node)]
    (cond
      (or @drag* (.-metaKey event) (.-ctrlKey event) (.-altKey event))
      nil

      (and (not= :both line) (contains? #{"Enter" " "} (.-key event)))
      (do (.preventDefault event)
          (open-menu! line-node))

      :else
      (press-key! event line))))

(defn- menu-items
  [^js menu]
  (vec (array-seq (.querySelectorAll menu "button"))))

(defn- focus!
  [^js node]
  (some-> node (.focus #js {:preventScroll true})))

(defn on-menu-key-down
  [^js event]
  (let [items (menu-items (.-currentTarget event))
        last-index (dec (count items))
        index (.indexOf items (.-activeElement js/document))
        target (case (.-key event)
                 "ArrowDown" (if (< index last-index) (inc index) 0)
                 "ArrowUp" (if (pos? index) (dec index) last-index)
                 "Home" 0
                 "End" last-index
                 nil)]
    (cond
      target
      (do (.preventDefault event)
          (focus! (nth items target nil)))

      (contains? #{"Escape" "Tab"} (.-key event))
      (do (.preventDefault event)
          (.stopPropagation event)
          (dispatch! [[:actions/close-trade-pane-menu]])))))

(defn on-menu-mount
  [{:replicant/keys [node]}]
  (focus! (or (.querySelector ^js node "[aria-checked='true']")
              (.querySelector ^js node "button"))))

(defn on-menu-unmount
  [{:replicant/keys [node]}]
  (focus! (.querySelector js/document
                          (str "[data-role='trade-grid'] > [role='separator'][data-line='"
                               (.getAttribute ^js node "data-line")
                               "']"))))

(defn- measure!
  [box]
  (dispatch! [[:actions/measure-trade-panes (box-geometry box)]]))

(defn on-box-mount
  "Keep the page's measured size in state while `node` is on the page."
  [{:replicant/keys [^js node]}]
  (cancel-drag!)
  (when (exists? js/ResizeObserver)
    (let [measured?* (atom false)]
      (.observe (js/ResizeObserver.
                 (fn [_ ^js observer]
                   (cond
                     (not (.-isConnected node)) (.disconnect observer)
                     (compare-and-set! measured?* false true) (measure! node)
                     :else (start-timer! measure-timer* #(measure! node) measure-delay-ms))))
                node))))
