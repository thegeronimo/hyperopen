(ns hyperopen.views.account-info.risk-chart
  (:require [hyperopen.position-risk.trade :as trade]
            [hyperopen.utils.formatting :as fmt]
            [hyperopen.views.chart.soft-area :as area]
            [hyperopen.views.account-info.risk-format :as f]))

(defn- source [{:keys [source summary? from at]}]
  (case source
    :open "Opening fill"
    :mark (if summary? "Minute of marks" "Mark")
    (str (name source) " trade candle · " (f/clock from) "–" (f/clock at))))

(defn- point-label [money {:keys [at q p] :as point}]
  (str (f/utc at) " · " (money p) " · " (fmt/format-intl-number q {:maximumFractionDigits 8})
       (if (= 1 (abs q)) " unit · " " units · ") (source point)))

(defn- short-amount [v quote]
  (let [a (abs v)]
    (str (when (neg? v) "−") (when (or (nil? quote) (= quote "USDC")) "$")
         (cond (>= a 1000000) (str (.toFixed (/ a 1000000) 1) "m")
               (>= a 1000) (str (.toFixed (/ a 1000) 1) "k")
               :else (.toFixed a (if (< a 10) 2 0))))))

(defn- segments [points x y gaps]
  (let [coords (fn [{:keys [at p]}] [(x at) (y p)])
        kind (fn [[a b]]
               (cond
                 (some (fn [[start end]] (and (< (:at a) end) (> (:at b) start))) gaps) :gap
                 (= :mark (:source b)) :mark
                 :else :estimate))]
    (for [edges (partition-by kind (partition 2 1 points))
          :let [source (kind (first edges))]
          :when (not= source :gap)]
      (assoc (area/paths (map coords (cons (ffirst edges) (map second edges))) (y 0))
             :estimated? (= source :estimate)))))

(defn- pct [v] (str v "%"))

(defn- band [paths id tone edge zero top bottom]
  (let [clip-id (str id "-clip")]
    [:g {:class [tone]}
     [:defs
      (area/gradient id tone edge zero 0.36)
      [:clipPath {:id clip-id}
       [:rect {:width 100 :y top :height (- bottom top)}]]]
     [:g {:clip-path (str "url(#" clip-id ")")}
      (area/fill id paths)
      (for [{:keys [line estimated?]} paths]
        [:path {:d line :fill "none" :stroke "currentColor" :stroke-linejoin "round"
                :vector-effect "non-scaling-stroke" :stroke-width 2 :stroke-linecap "round"
                :stroke-dasharray (when estimated? "5 4")}])]]))

(defn- curve [points x y gaps hi lo]
  (let [paths (segments points x y gaps)
        zero (y 0)]
    (when (seq paths)
      [:svg {:viewBox "0 0 100 100" :preserveAspectRatio "none" :width "100%" :height "100%"
             :class ["overflow-visible"] :data-role "risk-curve" :aria-hidden true}
       (when (or (pos? hi) (zero? lo))
         (band paths "position-risk-gain" "text-success" (y hi) zero 0 (if (neg? lo) zero 100)))
       (when (neg? lo)
         (band paths "position-risk-loss" "text-error" (y lo) zero (if (pos? hi) zero 0) 100))])))

(defn- marker [money point field x y]
  (let [v (field point)
        start (x (:from point))
        end (x (:at point))
        estimate? (not (#{:open :mark} (:source point)))
        peak-time (if (= (= field :best) (pos? (:q point))) :high-at :low-at)
        px (cond estimate? (/ (+ start end) 2)
                 (:summary? point) (x (peak-time point))
                 :else end)
        py (pct (y v))]
    [:g {:class [(f/tone v)]}
     [:title (str (money v) " · " (source point))]
     (when estimate?
       [:line {:x1 (pct start) :x2 (pct end) :y1 py :y2 py :stroke "currentColor" :stroke-width 2}])
     [:circle {:cx (pct px) :cy py :r 3.5 :fill "currentColor"}]
     [:text {:x (pct px) :y py :dy (if (= field :best) -10 19)
             :text-anchor (cond (< px 20) "start" (> px 80) "end" :else "middle")
             :class ["font-semibold" "num" "text-xs"] :fill "currentColor"}
      (money v)]]))

(defn- time-axis [start duration]
  (let [days? (>= duration 86400000)
        ticks (if (or (>= duration (* 4 86400000)) (<= 240000 duration 86399999)) [0 25 50 75 100] [0 100])]
    (for [t ticks
          :let [at (+ start (* duration (/ t 100)))
                inner? (< 0 t 100)]]
      [:g {:class [(when inner? "hidden") (when inner? "lg:block")]}
       (when inner?
         [:line {:x1 (pct t) :x2 (pct t) :y1 0 :y2 "100%" :stroke "currentColor" :class ["opacity-10"]}])
       [:text {:x (pct t) :y "100%" :dy 40
               :text-anchor (case t 0 "start" 100 "end" "middle") :fill "currentColor"
               :class ["text-trading-text-secondary" "num" "text-xs"]}
        (cond days? (subs (f/utc at) 0 10)
              (< duration 60000) (subs (f/utc at) 11 19)
              :else (f/clock at))]])))

(defn- step-inspection! [event points index start]
  (when-let [step (case (.-key event) ("ArrowLeft" "ArrowDown") -1 ("ArrowRight" "ArrowUp") 1 nil)]
    (.preventDefault event)
    (loop [i (+ index step)]
      (when-let [point (get points i)]
        (if (= (:at point) (:at (nth points index)))
          (recur (+ i step))
          (let [node (.-currentTarget event)]
            (set! (.-value node) (str (- (:at point) start)))
            (.dispatchEvent node (js/Event. "input" #js {:bubbles true}))))))))

(defn chart [{:keys [points peak trough opened-at fills as-of gaps quote spot? coverage coverage-start]} inspection]
  (when (and (seq points) (or (not= :partial coverage) coverage-start))
    (let [start (if (= :partial coverage) coverage-start opened-at)
          duration (max 1 (- as-of start))
          money (f/formatter quote)
          lo (min 0 (:worst trough)) hi (max 0 (:best peak))
          span (max 0.01 (- hi lo))
          x #(* 100 (/ (- % start) duration))
          y #(* 100 (/ (- hi %) span))
          index (if-let [ms (trade/decimal inspection)]
                  (apply min-key #(abs (- (:at (nth points %)) start ms)) (range (count points)))
                  (dec (count points)))
          current (nth points index)
          elapsed (if (zero? index) 0 (- (:at current) start))
          cursor (pct (x (:at current)))
          select-time (fn [ms] [[:actions/position-risk :inspect ms]])]
      [:div {:class ["min-w-0" "flex-1"] :data-role "risk-chart"}
       [:div {:class ["ml-14" "sm:ml-16" "mr-3" "pt-7"]}
        [:svg {:class ["block" "w-full" "h-28" "sm:h-36" "lg:h-40" "2xl:h-48" "overflow-visible"]
               :role "img" :aria-label (str (if spot? "Holding P&L. Best " "Gross trade P&L. Best ") (money hi) ", worst " (money lo))}
         (time-axis start duration)
         (for [v (distinct [lo hi 0]) :when (or (zero? v) (> (abs (- (y v) (y 0))) 12))
               :let [py (pct (y v))]]
           [:g
            [:line {:x1 0 :x2 "100%" :y1 py :y2 py :stroke "currentColor"
                    :class [(if (zero? v) "opacity-35" "opacity-10")]}]
            [:text {:x -8 :y py :dy 4 :text-anchor "end" :fill "currentColor"
                    :class ["text-trading-text-secondary" "num" "text-xs"]} (short-amount v quote)]])
         (for [t (take 100 (filter #(<= start % as-of) fills))]
           [:line {:x1 (pct (x t)) :x2 (pct (x t)) :y1 0 :y2 "100%" :stroke "currentColor" :stroke-dasharray "2 4"
                   :class ["opacity-30"]} [:title (str "Fill · " (f/utc t))]])
         (curve points x y gaps hi lo)
         (when (pos? hi) (marker money peak :best x y))
         (when (neg? lo) (marker money trough :worst x y))
         [:line {:x1 cursor :x2 cursor :y1 0 :y2 "100%" :stroke "currentColor" :class ["opacity-30"]}]
         [:circle {:cx cursor :cy (pct (y (:p current))) :r 4 :fill "currentColor" :class ["text-ho-accent"]
                   :data-role "risk-cursor"}]
         (for [[i p] (map-indexed vector points)]
           (let [a (x (:at p))
                 left (if (zero? i) 0 (/ (+ a (x (:at (nth points (dec i))))) 2))
                 right (if-let [next-point (get points (inc i))] (/ (+ a (x (:at next-point))) 2) 100)]
             [:rect {:x (pct left) :width (pct (- right left)) :height "100%" :fill "transparent"
                     :on {:mouseenter (select-time (- (:at p) start))}}]))]
        [:div {:class ["-mx-2" "pt-14"]}
         [:input {:type "range" :min 0 :max duration :step 1 :value (str elapsed)
                  :replicant/on-render (fn [{:keys [replicant/node]}]
                                         (when (and node (not= (str elapsed) (.-value node)))
                                           (set! (.-value node) (str elapsed))))
                  :aria-label (if spot? "Inspect holding history" "Inspect trade history")
                  :aria-valuetext (point-label money current)
                  :class ["block" "w-full" "h-1" "accent-current" "text-ho-accent" "cursor-pointer"]
                  :on {:input (select-time [:event.target/value])
                       :keydown #(step-inspection! % points index start)}}]]]
       [:div {:class ["mt-3" "text-xs" "tabular-nums" "text-trading-text-secondary"]} (point-label money current)]])))
