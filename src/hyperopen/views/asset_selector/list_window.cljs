(ns hyperopen.views.asset-selector.list-window
  "Which rows of the desktop market list are mounted, as pure functions.

   A normal-sized list settles with every row mounted, because a fast scroll can
   outrun a partly mounted one for a frame. It starts with the rows on screen and
   gains the others in steps, so opening the selector or typing a search does not
   wait for rows nobody sees yet."
  (:require [hyperopen.asset-selector.list-metrics :as list-metrics]
            [hyperopen.asset-selector.query :as query]))

(def asset-list-full-render-threshold
  1000)

(def asset-list-max-active-scroll-overscan-rows
  120)

(def fill-step-overscan-rows
  60)

(def ^:private mounted-at-once-rows
  150)

(defn asset-list-full-render?
  [assets]
  (<= (count assets) asset-list-full-render-threshold))

(defn asset-list-window
  "`overscan-rows` limits how many rows beyond the viewport are mounted; without
   it a normal-sized list mounts them all."
  [limit scroll-top full-render? overscan-rows]
  (query/virtual-window limit
                        scroll-top
                        (or overscan-rows
                            (if full-render? limit query/default-overscan-rows))))

(defn asset-list-window-state
  ([props scroll-top]
   (asset-list-window-state props scroll-top nil))
  ([{:keys [assets]} scroll-top overscan-rows]
   (let [assets* (if (vector? assets) assets (vec assets))
         total (count assets*)
         limit total
         full-render? (asset-list-full-render? assets*)
         scroll-top* (query/normalize-scroll-top scroll-top)
         visible-row-count (-> (/ list-metrics/viewport-height-px
                                  list-metrics/row-height-px)
                               js/Math.ceil
                               int)
         first-visible-row (-> (/ scroll-top* list-metrics/row-height-px)
                               js/Math.floor
                               int)
         last-visible-row (-> (+ first-visible-row visible-row-count)
                              (min limit)
                              (max first-visible-row))]
     {:total total
      :limit limit
      :scroll-top scroll-top*
      :overscan-rows (or overscan-rows
                         (if full-render? total query/default-overscan-rows))
      :first-visible-row first-visible-row
      :last-visible-row last-visible-row
      :window (when (pos? total)
                (asset-list-window limit scroll-top* full-render? overscan-rows))})))

(defn asset-list-viewport-covered?
  [current-window-state next-window-state]
  (let [{:keys [start-index end-index]} (:window current-window-state)]
    (and start-index
         end-index
         (<= start-index (:first-visible-row next-window-state))
         (>= end-index (:last-visible-row next-window-state)))))

(defn asset-list-window-covered?
  [current-window-state next-window-state]
  (let [current-start-index (get-in current-window-state [:window :start-index])
        current-end-index (get-in current-window-state [:window :end-index])
        next-start-index (get-in next-window-state [:window :start-index])
        next-end-index (get-in next-window-state [:window :end-index])]
    (and (number? current-start-index)
         (number? current-end-index)
         (number? next-start-index)
         (number? next-end-index)
         (<= current-start-index next-start-index)
         (>= current-end-index next-end-index))))

(defn asset-list-dynamic-overscan-rows
  [current-window-state next-scroll-top]
  (let [previous-scroll-top (or (:scroll-top current-window-state) 0)
        delta-px (-> (- (query/normalize-scroll-top next-scroll-top)
                        previous-scroll-top)
                     js/Math.abs)
        delta-rows (-> (/ delta-px list-metrics/row-height-px)
                       js/Math.ceil
                       int)]
    (-> (+ query/default-overscan-rows
           (* 2 delta-rows))
        (max query/default-overscan-rows)
        (min asset-list-max-active-scroll-overscan-rows))))

(defn- filled-in-steps?
  [assets]
  (< mounted-at-once-rows (count assets) (inc asset-list-full-render-threshold)))

(defn first-overscan-rows
  "Overscan for the first paint of a list; nil when it is short enough to mount
   at once, so long that it always stays windowed, or not opened at its top."
  [assets scroll-top]
  (when (and (filled-in-steps? assets)
             (zero? (query/normalize-scroll-top scroll-top)))
    query/default-overscan-rows))

(defn next-overscan-rows
  "One step wider than `overscan-rows`; nil once that mounts the whole list."
  [assets overscan-rows]
  (let [wider (+ overscan-rows fill-step-overscan-rows)]
    (when (< (* 2 wider) (count assets))
      wider)))

(defn overscan-rows-after-update
  "A fully mounted list that gains many rows at once, as when all markets arrive
   after the startup list, goes back to steps from the rows it already shows. A
   list that becomes too long to mount whole stops its steps."
  [overscan-rows previous-assets assets]
  (when (filled-in-steps? assets)
    (if (and (nil? overscan-rows)
             (> (- (count assets) (count previous-assets)) mounted-at-once-rows))
      (max query/default-overscan-rows (quot (count previous-assets) 2))
      overscan-rows)))
