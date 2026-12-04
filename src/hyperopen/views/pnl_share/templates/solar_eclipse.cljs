(ns hyperopen.views.pnl-share.templates.solar-eclipse
  "Solar Eclipse: a full-bleed space plate with the trade set in Space Grotesk
   down the dark left side.

   Coordinates are the designer's, on the 1600x900 grid, from
   specs/solar-eclipse.md in the handoff kit."
  (:require [hyperopen.views.pnl-share.templates.solar-stage :as stage]
            [hyperopen.views.pnl-share.templates.solar-wordmark :as wordmark]
            [hyperopen.views.pnl-share.type :as type]))

(def ^:private space "#050806")
(def ^:private ivory "#F8EBD2")
(def ^:private caption "#E5DCC6")
(def ^:private footer-rule "#C4BDA9")

(def ^:private accent-by-outcome
  {:profit "#66F3AD" :loss "#FF795E" :flat "#BECCC4"})

(def ^:private wordmark-accent
  {:profit "#66F3AD" :loss "#FF795E" :flat "#66F3AD"})

(defn- backdrop
  [{:keys [outcome]}]
  [:g (cond-> {:data-role "pnl-share-art"}
        (= :flat outcome) (assoc :filter stage/neutral-filter))
   [:rect {:width stage/design-width :height stage/design-height :fill space}]
   [:image {:x 0 :y 0 :width stage/design-width :height stage/design-height
            :href (stage/art-href "solar-eclipse" outcome)
            :preserveAspectRatio "none"
            :aria-hidden true}]
   (wordmark/wordmark {:x 64 :y 45 :width 273 :body ivory
                       :accent (get wordmark-accent outcome)})])

(defn- chip
  [{:keys [x width stroke-width text-x text-y size min-size max-width tracking accent]}
   label]
  [:g
   [:rect {:x x :y 188 :width width :height 65 :rx 11
           :fill space :fill-opacity 0.78 :stroke accent :stroke-width stroke-width}]
   (type/text {:font :grotesk-bold :x text-x :y text-y :size size :min-size min-size
               :max-width max-width :tracking tracking :anchor "middle" :fill accent}
              label)])

(defn- instrument
  [{:keys [coin-label position-label dex-label]} accent]
  [:g
   (type/text {:font :grotesk-bold :x 61 :y 257 :size 127 :min-size 36 :max-width 328
               :tracking -2.4 :fill ivory}
              coin-label)
   (when position-label
     (chip {:x 414 :width 266 :stroke-width 2.5 :text-x 547 :text-y 237 :size 46
            :min-size 30 :max-width 238 :tracking 0.8 :accent accent}
           position-label))
   (when dex-label
     [:g {:data-role "pnl-share-venue"}
      (chip {:x 699 :width 158 :stroke-width 2 :text-x 778 :text-y 232 :size 33
             :min-size 24 :max-width 136 :accent accent}
            dex-label)])])

(defn- performance
  [{:keys [outcome] :as card} accent]
  [:g
   (type/text {:font :grotesk-bold :x 59 :y 503 :size 251 :min-size 106 :max-width 821
               :tracking -8 :fill ivory}
              (stage/return-text card))
   (type/text {:font :grotesk-bold :x 65 :y 564 :size 39 :min-size 30 :max-width 780
               :tracking 12 :fill accent}
              (stage/status-text outcome))])

(defn- price
  [{:keys [label-x value-x max-width]} label value]
  [:g
   (type/text {:font :grotesk-bold :x label-x :y 650 :size 28 :tracking 3.5 :fill caption}
              label)
   (type/text {:font :grotesk-regular :x value-x :y 717 :size 58 :min-size 28
               :max-width max-width :tracking -0.8 :fill ivory}
              value)])

(defn- prices
  [{:keys [entry-price-text mark-price-text]} accent]
  (when (or entry-price-text mark-price-text)
    [:g {:data-role "pnl-share-prices"}
     (when entry-price-text
       (price {:label-x 65 :value-x 64 :max-width 331} "ENTRY" entry-price-text))
     (when (and entry-price-text mark-price-text)
       [:line {:x1 423 :y1 626 :x2 423 :y2 724
               :stroke accent :stroke-opacity 0.64 :stroke-width 2}])
     (when mark-price-text
       (price {:label-x 486 :value-x 485 :max-width 335} "MARK" mark-price-text))]))

(defn- footer
  [{:keys [site-label] :as card}]
  (let [held (stage/held-label card)]
    [:g
     (type/text {:font :grotesk-regular :x 65 :y 830 :size 34 :min-size 20 :max-width 300
                 :tracking 1.2 :fill ivory}
                site-label)
     (when held
       [:line {:x1 383 :y1 820 :x2 609 :y2 820 :stroke footer-rule :stroke-width 2}])
     (when held
       (type/text {:font :grotesk-bold :x 649 :y 830 :size 31 :min-size 24 :max-width 310
                   :tracking 1.4 :fill ivory}
                  held))]))

(defn render
  [{:keys [outcome] :as card}]
  (let [accent (get accent-by-outcome outcome)]
    (stage/stage {:card card :backdrop space}
                 [(backdrop card)
                  (instrument card accent)
                  (performance card accent)
                  (prices card accent)
                  (footer card)])))
