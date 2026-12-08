(ns hyperopen.views.pnl-share.templates.solar-stage
  "What the two Solar cards share: the 1600x900 design grid fitted into the
   1080x608 card, the outcome wording, and the optional detail cells.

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

(def ^:private neutral-filter-id
  "ho-pnl-solar-neutral")

(def neutral-filter
  (str "url(#" neutral-filter-id ")"))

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
  [{:keys [outcome realized?]}]
  (str (if realized? "REALIZED" "UNREALIZED")
       (case outcome
         :profit " PROFIT"
         :loss " LOSS"
         " P&L")))

(defn held-label
  [{:keys [held-text]}]
  (when held-text
    (str "HELD " held-text)))

(defn footer-link
  "What the footer prints: the trader's referral link once a code has arrived,
   and the bare site otherwise."
  [{:keys [site-label join-label has-referral-code?]}]
  (if has-referral-code? join-label site-label))

(defn detail-entries
  "The [label value] pairs the trader has ticked, in the designer's order. Each
   card finds room for them inside its own layout, so the artwork never shrinks
   to make space."
  [{:keys [funding-text size-text handle-text pnl-text]}]
  (filterv second [["FUNDING" funding-text]
                   ["POSITION SIZE" size-text]
                   ["WALLET" handle-text]
                   ["DOLLAR P&L" pnl-text]]))

(defn detail-cells
  "Lays the ticked fields out as a row of label-over-value cells starting at `x`,
   `pitch` px apart. `label` and `value` are the type settings for each line."
  [{:keys [x pitch label value]} entries]
  (when (seq entries)
    (into [:g {:data-role "pnl-share-details"}]
          (map-indexed
           (fn [index [label-text value-text]]
             (let [cell-x (+ x (* index pitch))]
               [:g
                (type/text (assoc label :x cell-x) label-text)
                (type/text (assoc value :x cell-x) value-text)]))
           entries))))

(defn- neutral-filter-def
  []
  [:defs
   [:filter {:id neutral-filter-id :color-interpolation-filters "sRGB"}
    [:feColorMatrix {:type "saturate" :values "0"}]]])

(defn stage
  "Wraps a Solar card's design-grid layers in the 1080x608 root."
  [{:keys [card backdrop]} layers]
  (svg/card-root
   {:width card-width :height card-height :title (:alt-text card)}
   (when (= :flat (:outcome card))
     (neutral-filter-def))
   [:rect {:width card-width :height card-height :fill backdrop}]
   (into [:g {:data-role "pnl-share-solar-base" :transform fit-transform}]
         (remove nil?)
         layers)))
