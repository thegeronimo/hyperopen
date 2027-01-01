(ns hyperopen.views.active-asset.statistics)

(def ^:private wheel-line-px 16)

(defn desktop-stat-cell
  ([content]
   (desktop-stat-cell content nil))
  ([content classes]
   [:div {:class (into ["asset-stat-cell" "flex" "min-w-max" "justify-center"] classes)
          :data-role "active-asset-stat-cell"}
    content]))

(defn wheel-target
  "Where a turn of an upright wheel by `dy` px scrolls the numbers from `left`,
  out of `most` px. Nil leaves the turn to the page: the wheel was turned
  sideways, or there is nothing more that way."
  [{:keys [left most dx dy]}]
  (when (< (js/Math.abs dx) (js/Math.abs dy))
    (let [target (max 0 (min most (+ left dy)))]
      (when (<= 1 (js/Math.abs (- target left)))
        target))))

(defn- wheel-px
  [^js event ^js scroller delta]
  (* delta (case (.-deltaMode event)
             1 wheel-line-px
             2 (.-clientWidth scroller)
             1)))

(defn- over-the-numbers?
  "Not over a panel that one of them opened, which has its own scrolling."
  [^js event ^js scroller]
  (->> (.-target event)
       (iterate #(.-parentElement ^js %))
       (take-while #(and % (not (identical? scroller %))))
       (not-any? #(= "fixed" (.-position (js/getComputedStyle %))))))

(defn- scroll-by-wheel!
  [^js event]
  (let [^js scroller (.-currentTarget event)]
    (when (and (not (.-ctrlKey event)) (over-the-numbers? event scroller))
      (when-let [target (wheel-target {:left (.-scrollLeft scroller)
                                       :most (- (.-scrollWidth scroller) (.-clientWidth scroller))
                                       :dx (wheel-px event scroller (.-deltaX event))
                                       :dy (wheel-px event scroller (.-deltaY event))})]
        (.preventDefault event)
        (set! (.-scrollLeft scroller) target)))))

(defn desktop-statistics-scroll-region
  ([content]
   (desktop-statistics-scroll-region content nil))
  ([content tooltip-id]
   [:div {:class ["market-stats"
                  "min-w-0"
                  "overflow-x-auto"
                  "scrollbar-hide"
                  "focus:outline-none"
                  "focus-visible:ring-1"
                  "focus-visible:ring-inset"
                  "focus-visible:ring-primary"]
          :tabindex 0
          :aria-label "Market statistics"
          :data-role "active-asset-statistics-scroll"
          :on (cond-> {:wheel scroll-by-wheel!}
                (seq tooltip-id)
                (assoc :scroll [[:actions/set-funding-tooltip-pinned tooltip-id false]
                                [:actions/set-funding-tooltip-visible tooltip-id false]]))}
    content]))
