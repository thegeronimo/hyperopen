(ns hyperopen.views.pnl-share.templates.solar-stage
  "What the two Solar cards share: the 1600x900 design grid fitted into the
   1080x608 card, the outcome wording, and the optional detail strip.

   The designer's coordinates are kept verbatim inside a scaled group, so every
   number in a Solar template can be checked against the handoff sheets."
  (:require [clojure.string :as str]
            [hyperopen.views.pnl-share.svg :as svg]
            [hyperopen.views.pnl-share.type :as type]))

(def design-width 1600)
(def design-height 900)

(def ^:private card-width 1080)
(def ^:private card-height 608)

(def ^:private fit-transform
  "translate(0 0.25) scale(0.675)")

(def ^:private detail-base-transform
  "translate(144 0) scale(0.82)")

(def ^:private neutral-filter-id
  "ho-pnl-solar-neutral")

(def neutral-filter
  (str "url(#" neutral-filter-id ")"))

(def ^:private detail-tones
  {:matte "#101311"
   :rule "#626B63"
   :label "#CDD4C8"
   :value "#FFF3D8"})

(defn art-href
  "Same-origin path of a text-free plate. The exporter inlines it before the card
   is rasterized; a flat position reuses the profit plate, desaturated."
  [theme outcome]
  (str "/share-cards/" theme "-" (if (= :loss outcome) "loss" "profit") ".webp"))

(defn return-text
  "The return as the Solar cards print it: a true minus for a loss, and no sign
   at all on a return that rounds to zero."
  [{:keys [roe-text outcome]}]
  (let [digits (some-> roe-text (str/replace #"^[+-]" ""))]
    (cond
      (nil? digits) "--"
      (= :flat outcome) digits
      (= :loss outcome) (str "−" digits)
      :else (str "+" digits))))

(defn status-text
  [outcome]
  (case outcome
    :profit "UNREALIZED PROFIT"
    :loss "UNREALIZED LOSS"
    "UNREALIZED P&L"))

(defn held-label
  [{:keys [held-text]}]
  (when held-text
    (str "HELD " held-text)))

(defn detail-entries
  "The [label value] pairs of the detail strip, in the designer's order, or nil
   when the trader has asked for none of them. The timestamp and referral link
   ride along once the strip exists but never summon it on their own, so an
   untouched card stays the full-size illustration."
  [{:keys [funding-text size-text handle-text pnl-text timestamp-text join-label
           has-referral-code?]}]
  (let [chosen (filterv second [["FUNDING" funding-text]
                                ["POSITION SIZE" size-text]
                                ["WALLET" handle-text]
                                ["DOLLAR P&L" pnl-text]])]
    (when (seq chosen)
      (into chosen
            (filter second)
            [["AS OF" timestamp-text]
             ["REFERRAL" (when has-referral-code? join-label)]]))))

(defn- detail-strip
  [entries]
  (into [:g {:data-role "pnl-share-detail-strip"}
         [:line {:x1 48 :y1 738 :x2 1552 :y2 738
                 :stroke (:rule detail-tones) :stroke-width 2}]]
        (map-indexed
         (fn [index [label value]]
           (let [x (+ 48 (* (mod index 3) 509))
                 y (+ 764 (* (quot index 3) 74))]
             [:g
              (type/text {:font :grotesk-bold :x x :y y :size 19 :tracking 1.1
                          :fill (:label detail-tones)}
                         label)
              (type/text {:font :grotesk-bold :x x :y (+ y 33) :size 30 :min-size 24
                          :max-width 470 :fill (:value detail-tones)}
                         value)]))
         entries)))

(defn- neutral-filter-def
  []
  [:defs
   [:filter {:id neutral-filter-id :color-interpolation-filters "sRGB"}
    [:feColorMatrix {:type "saturate" :values "0"}]]])

(defn stage
  "Wraps a Solar card's design-grid layers in the 1080x608 root. With detail
   entries the card shrinks to 82% and the strip takes the freed band."
  [{:keys [card backdrop]} layers]
  (let [entries (detail-entries card)
        base (into [:g {:data-role "pnl-share-solar-base"
                        :transform (if entries detail-base-transform "scale(1)")}]
                   (remove nil?)
                   layers)]
    (svg/card-root
     {:width card-width :height card-height :title (:alt-text card)}
     (when (= :flat (:outcome card))
       (neutral-filter-def))
     [:rect {:width card-width :height card-height
             :fill (if entries (:matte detail-tones) backdrop)}]
     (into [:g {:transform fit-transform}]
           (remove nil?)
           [(when entries
              [:rect {:width design-width :height design-height
                      :fill (:matte detail-tones)}])
            base
            (when entries
              (detail-strip entries))]))))
