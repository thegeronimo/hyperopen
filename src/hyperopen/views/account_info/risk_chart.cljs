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

(defn- band [paths id tone edge zero top bottom]
  (let [clip-id (str id "-clip")]
    [:g {:class [tone]}
     [:defs
      (area/gradient id tone edge zero 0.36)
      [:clipPath {:id clip-id}
       [:rect {:width 480 :y top :height (- bottom top)}]]]
     [:g {:clip-path (str "url(#" clip-id ")")}
      (area/fill id paths)
      (for [{:keys [line estimated?]} paths]
        [:path {:d line :fill "none" :stroke "currentColor" :stroke-linejoin "round"
                :stroke-width 2 :stroke-linecap "round" :stroke-dasharray (when estimated? "5 4")}])]]))

(defn- curve [points x y gaps hi lo]
  (let [paths (segments points x y gaps)
        zero (y 0)]
    (when (seq paths)
      [:g
       (when (or (pos? hi) (zero? lo))
         (band paths "position-risk-gain" "text-success" (y hi) zero 0 (if (neg? lo) zero 198)))
       (when (neg? lo)
         (band paths "position-risk-loss" "text-error" (y lo) zero (if (pos? hi) zero 0) 198))])))

(defn- marker [money point field x y]
  (let [v (field point)
        start (x (:from point))
        end (x (:at point))
        estimate? (not (#{:open :mark} (:source point)))
        peak-time (if (= (= field :best) (pos? (:q point))) :high-at :low-at)
        px (cond estimate? (/ (+ start end) 2)
                 (:summary? point) (x (peak-time point))
                 :else end)
        py (y v)]
    [:g {:class [(f/tone v)]}
     [:title (str (money v) " · " (source point))]
     (when estimate?
       [:path {:d (str "M" start " " py " H" end) :stroke "currentColor" :stroke-width 2}])
     [:circle {:cx px :cy py :r 3.6 :fill "currentColor"}]
     [:text {:x (max 96 (min px 424)) :y (+ py (if (= field :best) -9 17))
             :text-anchor "middle" :class ["font-semibold" "num" "text-xs"] :fill "currentColor"}
      (money v)]]))

(defn chart [{:keys [points peak trough opened-at fills as-of gaps quote spot? coverage coverage-start]} inspection]
  (when (and (seq points) (or (not= :partial coverage) coverage-start))
    (let [start (if (= :partial coverage) coverage-start opened-at)
          axis-label (if (>= (- as-of start) 86400000) #(subs (f/utc %) 0 10) f/clock)
          money (f/formatter quote)
          lo (min 0 (:worst trough)) hi (max 0 (:best peak))
          span (max 0.01 (- hi lo))
          x #(+ 64 (* 402 (/ (- % start) (max 1 (- as-of start)))))
          y #(- 150 (* 124 (/ (- % lo) span)))
          index (min (dec (count points)) (max 0 (or (trade/decimal inspection) (dec (count points)))))
          current (nth points index)
          select-point (fn [i] [[:actions/position-risk :inspect i]])]
      [:div {:class ["min-w-0" "flex-1"] :data-role "risk-chart"}
       [:svg {:viewBox "0 0 480 198" :class ["w-full" "max-h-60" "overflow-visible"]
              :role "img" :aria-label (str (if spot? "Holding P&L. Best " "Gross trade P&L. Best ") (money hi) ", worst " (money lo))}
        (for [v (distinct [lo hi 0]) :when (or (zero? v) (> (abs (- (y v) (y 0))) 13))]
          [:g
           [:path {:d (str "M64 " (y v) " H466") :stroke "currentColor"
                   :class [(if (zero? v) "opacity-35" "opacity-10")]}]
           [:text {:x 55 :y (+ 4 (y v)) :text-anchor "end" :fill "currentColor"
                   :class ["text-trading-text-secondary" "num" "text-xs"]} (short-amount v quote)]])
        (for [t (take 100 (filter #(<= start % as-of) fills))]
          [:path {:d (str "M" (x t) " 26V154") :stroke "currentColor" :stroke-dasharray "2 4"
                  :class ["opacity-30"]} [:title (str "Fill · " (f/utc t))]])
        (curve points x y gaps hi lo)
        (when (pos? hi) (marker money peak :best x y))
        (when (neg? lo) (marker money trough :worst x y))
        (for [[px label anchor] [[64 (axis-label start) "start"] [466 (axis-label as-of) "end"]]]
          [:text {:x px :y 192 :text-anchor anchor :fill "currentColor"
                  :class ["text-trading-text-secondary" "num" "text-xs"]} label])
        [:path {:d (str "M" (x (:at current)) " 26V153") :stroke "currentColor" :class ["opacity-30"]}]
        [:circle {:cx (x (:at current)) :cy (y (:p current)) :r 4 :fill "currentColor" :class ["text-ho-accent"]}]
        (for [[i p] (map-indexed vector points)]
          (let [a (x (:at p)) prev (x (:at (get points (dec i) p))) after (x (:at (get points (inc i) p)))]
            [:rect {:x (/ (+ a prev) 2) :y 20 :width (max 1 (/ (- after prev) 2))
                    :height 148 :fill "transparent" :on {:mouseenter (select-point i)}}]))]
       [:input {:type "range" :min 0 :max (dec (count points)) :step 1 :value (str index)
                :replicant/on-render (fn [{:keys [replicant/node]}]
                                       (when (and node (not= (str index) (.-value node)))
                                         (set! (.-value node) (str index))))
                :aria-label (if spot? "Inspect holding history" "Inspect trade history") :aria-valuetext (point-label money current)
                :class ["w-full" "h-1" "accent-current" "text-ho-accent" "cursor-pointer"]
                :on {:input (select-point [:event.target/value])}}]
       [:div {:class ["mt-2" "text-xs" "tabular-nums" "text-trading-text-secondary"]} (point-label money current)]])))
