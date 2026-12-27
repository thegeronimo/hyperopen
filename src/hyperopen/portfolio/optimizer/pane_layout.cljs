(ns hyperopen.portfolio.optimizer.pane-layout
  "Width of the allocation table on the optimizer's results page. The charts
  beside it get the rest.

  `panes` is what gets saved: `:table-width` in px, missing at the default.
  `geometry` is the `:width` of the results and the `:viewport-width`.
  `sizes` is what is on screen: the `:table-width`."
  (:require [hyperopen.ui.pane-line-steps :as steps]))

(def storage-key
  "hyperopen:optimizer-panes:v1")

(def ^:private charts-beside-viewport-px 1280)
(def ^:private rail-beside-viewport-px 1536)
(def ^:private rail-px 320)
(def ^:private charts-min-px 560)
(def ^:private table-min-px 420)
(def ^:private table-default-px 500)
(def ^:private table-wide-px 640)
(def ^:private change-bars-from-px 493)

(defn normalize
  "Only a usable width."
  [panes]
  (let [{:keys [table-width]} (when (map? panes) panes)]
    (if (and (steps/usable-number? table-width) (pos? table-width))
      {:table-width (max table-min-px (steps/round table-width))}
      {})))

(defn restore
  [raw]
  (steps/restore normalize raw))

(defn measured?
  [geometry]
  (steps/measured? geometry [:width :viewport-width]))

(defn charts-beside?
  "Whether the charts stand beside the table, so its width can change."
  [{:keys [viewport-width]}]
  (>= (or viewport-width 0) charts-beside-viewport-px))

(defn- limits
  [{:keys [width viewport-width]}]
  (let [beside-table (if (>= viewport-width rail-beside-viewport-px)
                       (+ charts-min-px rail-px)
                       charts-min-px)]
    {:least table-min-px
     :most (max table-min-px (- width beside-table))}))

(defn- fit
  [geometry width]
  (let [{:keys [least most]} (limits geometry)]
    (steps/clamp least (steps/round width) most)))

(defn sizes
  "What `panes` come to in a measured window."
  [geometry {:keys [table-width]}]
  {:table-width (fit geometry (or table-width table-default-px))})

(defn drag
  "The sizes once the pointer is `dx` px from where it picked up the line, with
  `from` on screen at the time."
  [geometry from _line dx _dy]
  {:table-width (fit geometry (steps/snap (+ (:table-width from) dx)
                                          [table-default-px table-wide-px]))})

(defn press
  "The sizes after `key-name`, or nil when that key does not move the line."
  [geometry {:keys [table-width]} _line key-name shift?]
  (let [step (steps/key-step shift?)
        {:keys [least most]} (limits geometry)
        width (case key-name
                "ArrowLeft" (fit geometry (- table-width step))
                "ArrowRight" (fit geometry (+ table-width step))
                "Home" least
                "End" most
                nil)]
    (when width
      {:table-width width})))

(defn- width-patch
  [width]
  {:table-width (when-not (= table-default-px width) width)})

(def default-patch
  "What to save to go back to the default."
  (width-patch table-default-px))

(defn patch
  "What to save when the size on screen went `from` one `to` another."
  [from to]
  (if (= from to)
    {}
    (width-patch (:table-width to))))

(defn label
  "The two lines of text beside the line while it moves."
  [geometry {:keys [table-width]}]
  {:title (str "Table " table-width " px")
   :detail (cond
             (= table-default-px table-width) "Default"
             (= (:most (limits geometry)) table-width) "Charts are at their narrowest"
             (= table-min-px table-width) "Narrowest"
             (< table-width change-bars-from-px) "Too narrow for the change bars"
             :else "Allocation table width")})

(defn- fitting-sizes
  [geometry named-sizes]
  (filter (fn [[_ _ width]] (<= width (:most (limits geometry))))
          named-sizes))

(defn guides
  "The widths that the line catches on while it moves."
  [geometry {:keys [table-width]}]
  (for [[_ text width] (fitting-sizes geometry [[:default "Default" table-default-px]
                                                [:wide "Wide" table-wide-px]])]
    {:text text
     :size width
     :active? (= width table-width)}))

(defn menu
  "The set widths on offer; each item's `:patch` is what it saves."
  [geometry {:keys [table-width]}]
  {:title "Allocation table width"
   :items (vec (for [[id text width] (fitting-sizes geometry [[:narrow "Narrow" table-min-px]
                                                              [:default "Default" table-default-px]
                                                              [:wide "Wide" table-wide-px]])]
                 {:id id
                  :text text
                  :detail (str width " px")
                  :selected? (= width table-width)
                  :patch (width-patch width)}))})

(defn separator-values
  "The aria values of the line."
  [geometry {:keys [table-width]}]
  (assoc (limits geometry)
         :now table-width
         :text (str table-width " pixels")))

(defn grid-style
  "The CSS variable that carries the saved width to the page. Empty at the
  default."
  [{:keys [table-width]}]
  (if table-width
    {:--optimizer-table-width (str table-width "px")}
    {}))
