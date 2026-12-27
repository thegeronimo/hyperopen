(ns hyperopen.views.ui.pane-line-drag
  "Moves the lines between a page's panes. While a line is dragged the page's
  grid follows CSS variables set here, so nothing re-renders; letting go saves
  the size once.

  `handlers` makes the event handlers for a `page`, a map of:

  - `:grid` and `:marks`, selectors for the grid and for the box in it that
    the label and guides are drawn in, and `:drag-attribute`, which names the
    line being dragged on the grid
  - `:geometry` of a grid node and `:box-geometry` of the measured node,
    `:saved` sizes in the app's state, and the `:on-screen` sizes that a line
    is picked up from, given the grid node, its geometry and the saved sizes
  - the page's size rules `:sizes`, `:drag` and `:press`, and `:modes`, the
    forms its panes take, if they take any
  - `:live-sizes`, the CSS variables for the sizes on screen, and `:draw`, the
    label and guides for them
  - `:save`, `:save-default`, `:open-menu`, `:measured` and, with `:modes`,
    `:preview`, which return the actions to dispatch, and `:close-menu`, which
    is those actions"
  (:require [hyperopen.system :as app-system]
            [nexus.registry :as nxr]
            [replicant.dom :as r]))

(def ^:private drag-threshold-px 3)
(def ^:private menu-delay-ms 220)
(def ^:private key-label-ms 1200)
(def ^:private measure-delay-ms 120)
(def ^:private dragged-attribute "data-pane-dragged")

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

(defn- saved-sizes
  [page]
  ((:saved page) @app-system/store))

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

(defn box-geometry
  "The size of `box` and of the window, and how much larger than usual the
  browser's text is."
  [^js box]
  (let [rect (.getBoundingClientRect box)]
    {:width (js/Math.round (.-width rect))
     :height (js/Math.round (.-height rect))
     :viewport-width (.-innerWidth js/window)
     :viewport-height (.-innerHeight js/window)
     :text-scale (text-scale)}))

(defn- grid-of
  [page ^js line-node]
  (.closest line-node (:grid page)))

(defn- line-of
  [^js line-node]
  (keyword (.getAttribute line-node "data-line")))

(defn- marks-host
  [page ^js grid]
  (.querySelector grid (:marks page)))

(defn- draw-marks!
  [page grid geometry line on-screen pointer]
  (stop-timer! label-timer*)
  (some-> (marks-host page grid)
          (r/render ((:draw page) geometry line on-screen pointer))))

(defn- clear-marks!
  [page grid]
  (stop-timer! label-timer*)
  (some-> (marks-host page grid) r/unmount))

(defn- set-live-sizes!
  [{:keys [page ^js grid ^js node line]} on-screen]
  (let [^js style (.-style grid)]
    (doseq [[variable value] ((:live-sizes page) on-screen)]
      (.setProperty style variable value))
    (.setAttribute grid (:drag-attribute page) (name line))
    (.setAttribute node dragged-attribute "")))

(defn- clear-live-sizes!
  [{:keys [page ^js grid on-screen]}]
  (let [^js style (.-style grid)]
    (.removeAttribute grid (:drag-attribute page))
    (doseq [[variable] ((:live-sizes page) on-screen)]
      (.removeProperty style variable))))

(defn- modes
  [page geometry on-screen]
  (when-let [page-modes (:modes page)]
    (page-modes geometry on-screen)))

(defn- preview!
  [page next-modes]
  (when-let [preview (:preview page)]
    (dispatch! (preview next-modes))))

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
  (let [{:keys [^js node] :as drag} @drag*]
    (doseq [[event-name listener] drag-listeners]
      (.removeEventListener js/window event-name listener true))
    (some-> node (.removeAttribute dragged-attribute))
    (reset! drag* nil)
    drag))

(defn- release-pointer!
  [{:keys [^js node pointer-id]}]
  (when (.hasPointerCapture node pointer-id)
    (.releasePointerCapture node pointer-id)))

(defn- cancel-drag!
  []
  (when-let [{:keys [page grid moved?] :as drag} (take-drag!)]
    (reset! press-moved?* true)
    (release-pointer! drag)
    (clear-live-sizes! drag)
    (when moved?
      (clear-marks! page grid)
      (preview! page nil))))

(defn- finish-drag!
  []
  (when-let [{:keys [page grid geometry from on-screen moved?] :as drag} (take-drag!)]
    (if moved?
      (do (clear-marks! page grid)
          (dispatch! ((:save page) geometry from on-screen))
          (after-next-render! #(when-not @drag* (clear-live-sizes! drag))))
      (clear-live-sizes! drag))))

(defn- move-drag!
  [{:keys [page ^js grid geometry line from] :as drag} dx dy client-x client-y]
  (let [on-screen ((:drag page) geometry from line dx dy)
        next-modes (modes page geometry on-screen)
        ^js marks-node (or (marks-host page grid) grid)
        rect (.getBoundingClientRect marks-node)]
    (reset! press-moved?* true)
    (swap! drag* assoc :moved? true :on-screen on-screen :modes next-modes)
    (set-live-sizes! drag on-screen)
    (draw-marks! page grid geometry line on-screen {:x (- client-x (.-left rect))
                                                    :y (- client-y (.-top rect))})
    (when-not (= (:modes drag) next-modes)
      (preview! page next-modes))))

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

(defn- on-pointer-down
  [page ^js event]
  (when (and (zero? (.-button event)) (.-isPrimary event))
    (cancel-drag!)
    (stop-timer! menu-timer*)
    (let [node (.-currentTarget event)
          grid (grid-of page node)
          geometry ((:geometry page) grid)
          from ((:on-screen page) grid geometry (saved-sizes page))]
      (.setPointerCapture node (.-pointerId event))
      (reset! press-moved?* false)
      (start-drag! {:page page
                    :node node
                    :grid grid
                    :line (line-of node)
                    :pointer-id (.-pointerId event)
                    :x (.-clientX event)
                    :y (.-clientY event)
                    :geometry geometry
                    :from from
                    :on-screen from
                    :modes (modes page geometry from)
                    :moved? false}))))

(defn- open-menu!
  [page line-node]
  (clear-marks! page (grid-of page line-node))
  (dispatch! ((:open-menu page) (line-of line-node))))

(defn- on-line-click
  "Opens the menu, unless the click is the end of a drag. One made without a
  pointer, by a screen reader, has no `detail`."
  [page ^js event]
  (reset! line-clicked-last?* true)
  (when (or (zero? (.-detail event)) (not @press-moved?*))
    (let [line-node (.-currentTarget event)]
      (start-timer! menu-timer* #(open-menu! page line-node) menu-delay-ms))))

(defn- set-default!
  [page line-node]
  (dispatch! ((:save-default page) (line-of line-node))))

(defn- on-double-click
  [page ^js event]
  (stop-timer! menu-timer*)
  (set-default! page (.-currentTarget event)))

(defn- on-menu-click
  "The second click of a slow double-click on a line lands on the menu that the
  first one opened. It still means the default."
  [page ^js event]
  (let [[line-clicked-last?] (reset-vals! line-clicked-last?* false)]
    (when (and line-clicked-last? (< 1 (.-detail event)))
      (.stopPropagation event)
      (set-default! page (.-currentTarget event)))))

(defn- plain-key?
  [^js event]
  (not (or @drag* (.-metaKey event) (.-ctrlKey event) (.-altKey event))))

(defn- press-key!
  [page ^js event]
  (when (plain-key? event)
    (let [line (line-of (.-currentTarget event))
          grid (grid-of page (.-currentTarget event))
          geometry ((:geometry page) grid)
          from ((:sizes page) geometry (saved-sizes page))]
      (when-let [on-screen ((:press page) geometry from line (.-key event) (.-shiftKey event))]
        (.preventDefault event)
        (dispatch! ((:save page) geometry from on-screen))
        (draw-marks! page grid geometry line on-screen nil)
        (start-timer! label-timer* #(clear-marks! page grid) key-label-ms)))))

(defn- on-line-key-down
  [page ^js event]
  (if (and (plain-key? event) (contains? #{"Enter" " "} (.-key event)))
    (do (.preventDefault event)
        (open-menu! page (.-currentTarget event)))
    (press-key! page event)))

(defn- menu-items
  [^js menu]
  (vec (array-seq (.querySelectorAll menu "button"))))

(defn- focus!
  [^js node]
  (some-> node (.focus #js {:preventScroll true})))

(defn- on-menu-key-down
  [page ^js event]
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
          (dispatch! (:close-menu page))))))

(defn- on-menu-mount
  [{:replicant/keys [node]}]
  (focus! (or (.querySelector ^js node "[aria-checked='true']")
              (.querySelector ^js node "button"))))

(defn- on-menu-unmount
  [page {:replicant/keys [node]}]
  (focus! (.querySelector js/document
                          (str (:grid page) " > [role='separator'][data-line='"
                               (.getAttribute ^js node "data-line")
                               "']"))))

(defn- measure!
  "Report the size of `box`, unless it is the one in `measured*` already."
  [page box measured*]
  (let [geometry ((:box-geometry page) box)
        [before] (reset-vals! measured* geometry)]
    (when-not (= before geometry)
      (dispatch! ((:measured page) geometry)))))

(defn- on-box-mount
  "Keep the page's measured size in state while `node` is on the page."
  [page {:replicant/keys [^js node]}]
  (cancel-drag!)
  (when (exists? js/ResizeObserver)
    (let [measured* (atom nil)]
      (.observe (js/ResizeObserver.
                 (fn [_ ^js observer]
                   (cond
                     (not (.-isConnected node)) (.disconnect observer)
                     (nil? @measured*) (measure! page node measured*)
                     :else (start-timer! measure-timer* #(measure! page node measured*) measure-delay-ms))))
                node))))

(defn handlers
  "The handlers for the lines of `page`, their menus, and the box it is
  measured by. Make them once, not on every render."
  [page]
  (let [corner {:pointerdown #(on-pointer-down page %)
                :dblclick #(on-double-click page %)
                :keydown #(press-key! page %)}]
    {:corner corner
     :line (assoc corner
                  :click #(on-line-click page %)
                  :keydown #(on-line-key-down page %))
     :menu-click #(on-menu-click page %)
     :menu-key-down #(on-menu-key-down page %)
     :on-menu-mount on-menu-mount
     :on-menu-unmount #(on-menu-unmount page %)
     :on-box-mount #(on-box-mount page %)}))
