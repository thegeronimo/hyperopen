(ns hyperopen.views.pnl-share.templates.solar-courier
  "Solar Courier: a screen-printed courier, condensed poster type, and a jacket
   patch that names the outcome.

   Coordinates are the designer's, on the 1600x900 grid, from
   specs/solar-courier.md in the handoff kit."
  (:require [hyperopen.views.pnl-share.templates.solar-stage :as stage]
            [hyperopen.views.pnl-share.templates.solar-wordmark :as wordmark]
            [hyperopen.views.pnl-share.type :as type]))

(def ^:private ink "#13120F")
(def ^:private paper "#FFDEAD")
(def ^:private cream "#FFE8BF")
(def ^:private patch-base "#131B16")

(def ^:private tones-by-outcome
  {:profit {:band "#11512D" :patch "#FFDB83" :patch-label "PRINTED"}
   :loss {:band "#A72C1A" :patch "#FF9971" :patch-label "CERTIFIED L"}
   :flat {:band "#3A4340"}})

(def ^:private wordmark-accent
  {:profit "#11512D" :loss "#A72C1A" :flat "#11512D"})

(defn- backdrop
  [{:keys [outcome]}]
  [:g (cond-> {:data-role "pnl-share-art"}
        (= :flat outcome) (assoc :filter stage/neutral-filter))
   [:rect {:width stage/design-width :height stage/design-height :fill paper}]
   [:image {:x 0 :y 0 :width stage/design-width :height stage/design-height
            :href (stage/art-href "solar-courier" outcome)
            :preserveAspectRatio "xMidYMid slice"
            :aria-hidden true}]
   (wordmark/wordmark {:x 49 :y 25 :width 315 :body ink
                       :accent (get wordmark-accent outcome)})])

(defn- instrument
  [{:keys [coin-label position-label dex-label]}]
  [:g
   (type/text {:font :barlow-black :x 45 :y 293 :size 248 :min-size 72 :max-width 655
               :tracking -3 :fill ink}
              coin-label)
   (when position-label
     [:g
      [:path {:d "M63 313H441L424 393H46Z" :fill ink}]
      (type/text {:font :barlow-black-italic :x 74 :y 377 :size 80 :min-size 38
                  :max-width 340 :tracking 0.2 :fill cream}
                 position-label)])
   (when dex-label
     [:g {:data-role "pnl-share-venue"}
      [:rect {:x 459 :y 323 :width 206 :height 60 :rx 5
              :fill cream :stroke ink :stroke-width 3}]
      (type/text {:font :barlow-bold :x 562 :y 366 :size 41 :min-size 22 :max-width 174
                  :tracking 0.6 :anchor "middle" :fill ink}
                 dex-label)])])

(defn- performance
  [{:keys [outcome] :as card}]
  [:g
   (type/text {:font :barlow-black :x 42 :y 623 :size 235 :min-size 88 :max-width 666
               :tracking -4.2 :fill ink}
              (stage/return-text card))
   [:path {:d "M59 645H702L687 720H44Z" :fill (get-in tones-by-outcome [outcome :band])}]
   (type/text {:font :barlow-black-italic :x 75 :y 706 :size 73 :min-size 40
               :max-width 602 :tracking 0.15 :fill cream}
              (stage/status-text card))])

(defn- prices
  [{:keys [entry-price-text mark-price-text close-price-label]}]
  (when (or entry-price-text mark-price-text)
    [:g {:data-role "pnl-share-prices"}
     (when entry-price-text
       [:g
        (type/text {:font :barlow-bold :x 49 :y 791 :size 38 :fill ink} "ENTRY")
        (type/text {:font :barlow-bold :x 147 :y 791 :size 48 :min-size 28 :max-width 181
                    :fill ink}
                   entry-price-text)])
     (when (and entry-price-text mark-price-text)
       [:line {:x1 350 :y1 756 :x2 350 :y2 799 :stroke ink :stroke-width 2}])
     (when mark-price-text
       [:g
        (type/text {:font :barlow-bold :x 378 :y 791 :size 38 :fill ink} close-price-label)
        (type/text {:font :barlow-bold :x 470 :y 791 :size 48 :min-size 28 :max-width 221
                    :fill ink}
                   mark-price-text)])]))

(defn- patch
  [{:keys [outcome]}]
  (when-let [label (get-in tones-by-outcome [outcome :patch-label])]
    (let [tone (get-in tones-by-outcome [outcome :patch])]
      [:g {:data-role "pnl-share-patch" :transform "rotate(-9 1350 703)"}
       [:g {:transform "translate(1198 651)"}
        [:rect {:x 7 :y 7 :width 290 :height 84 :rx 8
                :fill patch-base :stroke patch-base :stroke-width 14}]
        [:rect {:x 7 :y 7 :width 290 :height 84 :rx 8
                :fill "none" :stroke tone :stroke-width 5}]
        [:rect {:x 14 :y 14 :width 276 :height 70 :rx 4
                :fill "none" :stroke tone :stroke-width 1.25 :stroke-dasharray "4 4"}]]
       (type/text {:font :barlow-black-italic :x 1350 :y 720 :size 59 :min-size 34
                   :max-width 251 :tracking 1.5 :anchor "middle" :fill tone}
                  label)])))

(defn- footer-held
  [card]
  (when-let [held (stage/held-label card)]
    (type/text {:font :barlow-bold :x 1551 :y 875 :size 39 :min-size 24 :max-width 240
                :tracking 0.6 :anchor "end" :fill cream}
               held)))

(defn- footer
  "The ink band. Ticked fields sit between the link and the held time, which is
   the one stretch of the card with room to spare; the link gives up width to
   them rather than the artwork giving up height."
  [card]
  (let [entries (stage/detail-entries card)]
    [:g
     [:rect {:x 0 :y 823 :width stage/design-width :height 77 :fill ink}]
     (type/text {:font :grotesk-bold :x 49 :y 875 :size 40 :min-size 18
                 :max-width (if (seq entries) 330 900) :tracking -1.9 :fill cream}
                (stage/footer-link card))
     (stage/detail-cells
      {:x 410 :pitch 225
       :label {:font :barlow-bold :y 847 :size 19 :tracking 1.2 :fill cream :opacity 0.72}
       :value {:font :barlow-bold :y 881 :size 33 :min-size 20 :max-width 205
               :tracking 0.4 :fill cream}}
      entries)
     (footer-held card)]))

(defn render
  [card]
  (stage/stage {:card card :backdrop ink}
               [(backdrop card)
                (instrument card)
                (performance card)
                (prices card)
                (patch card)
                (footer card)]))
