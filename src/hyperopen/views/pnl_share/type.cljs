(ns hyperopen.views.pnl-share.type
  "Proportional type for the Solar share cards.

   Widths come from the generated advance table rather than the DOM, so a run
   can be fitted to its box in a pure function and the node suite can assert the
   result. Fitting counts glyph advances and positive tracking only: negative
   tracking is not credited, which reproduces the sizes the designer's browser
   proof measured to within about two percent, always on the smaller side."
  (:require [hyperopen.views.pnl-share.font-metrics :as font-metrics]))

(def fonts
  {:barlow-black {:family "Barlow Condensed" :weight 900}
   :barlow-black-italic {:family "Barlow Condensed" :weight 900 :style "italic"}
   :barlow-bold {:family "Barlow Condensed" :weight 700}
   :grotesk-bold {:family "Space Grotesk" :weight 700}
   :grotesk-regular {:family "Space Grotesk" :weight 400}})

(def ^:private family-fallbacks
  {"Barlow Condensed" "'Barlow Condensed', 'Arial Narrow', sans-serif"
   "Space Grotesk" "'Space Grotesk', system-ui, sans-serif"})

(defn- em-width
  [font text]
  (let [{:keys [advances fallback]} (get font-metrics/advances-by-font font)]
    (reduce (fn [total ch] (+ total (get advances (str ch) fallback)))
            0
            (or text ""))))

(defn text-width
  "Width in px of `text` set in `font` at `size`, with `tracking` px of letter
   spacing between glyphs."
  ([font text size] (text-width font text size 0))
  ([font text size tracking]
   (let [n (count (or text ""))]
     (if (zero? n)
       0
       (+ (* (em-width font text) size)
          (* (dec n) (or tracking 0)))))))

(defn- floor-hundredths
  [value]
  (/ (js/Math.floor (* value 100)) 100))

(defn fit
  "Largest size at or below `base` at which the whole run fits in `max-width`.

   Returns {:size :compress?}. When the run still overflows at `min` the size
   stays at `min` and `:compress?` asks the caller to squeeze the run to the box
   rather than drop a character: a share card never shortens a ticker or a
   return."
  [font text {:keys [base min max-width tracking]}]
  (let [tracking* (max 0 (or tracking 0))
        n (count (or text ""))
        em (em-width font text)]
    (cond
      (or (nil? max-width) (zero? n) (zero? em)
          (<= (text-width font text base tracking*) max-width))
      {:size base :compress? false}

      :else
      (let [ideal (floor-hundredths (/ (- max-width (* (dec n) tracking*)) em))
            floor-size (or min base)]
        (if (< ideal floor-size)
          {:size floor-size :compress? true}
          {:size ideal :compress? false})))))

(defn text
  "A `<text>` node in one of the Solar faces. With `:max-width` the run is
   fitted between `:size` and `:min-size`."
  [{:keys [font x y size min-size max-width tracking fill anchor opacity]} content]
  (let [{:keys [family weight style]} (get fonts font)
        fitted (fit font content {:base size :min min-size :max-width max-width
                                  :tracking tracking})]
    [:text (cond-> {:x x
                    :y y
                    :font-family (get family-fallbacks family)
                    :font-size (:size fitted)
                    :font-weight weight
                    :fill fill}
             style (assoc :font-style style)
             anchor (assoc :text-anchor anchor)
             opacity (assoc :fill-opacity opacity)
             (and tracking (not (zero? tracking))) (assoc :letter-spacing tracking)
             (:compress? fitted) (assoc :textLength max-width
                                        :lengthAdjust "spacingAndGlyphs"))
     content]))
