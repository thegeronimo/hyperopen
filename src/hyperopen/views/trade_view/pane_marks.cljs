(ns hyperopen.views.trade-view.pane-marks
  "What shows over the trade page while a pane line moves: a label with the
  size, and a dashed guide at each size the line catches on."
  (:require [hyperopen.trade.pane-layout :as pane-layout]))

(def ^:private label-gap-px 14)
(def ^:private label-half-width-px 90)
(def ^:private label-top-px 150)
(def ^:private label-bottom-gap-px 30)

(defn- px
  [value]
  (str (js/Math.round value) "px"))

(defn- between
  [least value most]
  (max least (min most value)))

(defn- guide
  [geometry
   {:keys [top-row-height panes-width ticket-width]}
   {:keys [line text size active? over-chart?]}]
  (let [book? (= :book line)]
    [:div {:class (into ["absolute" "border-dashed"]
                        cat
                        [(if book? ["top-0" "border-l"] ["left-0" "border-t"])
                         (if active? ["border-ho-accent"] ["border-ho-accent/60"])])
           :style (if book?
                    {:right (px (+ ticket-width size))
                     :height (px top-row-height)}
                    {:top (px (pane-layout/top-row-height geometry size))
                     :width (px panes-width)})
           :data-role "trade-pane-guide"}
     [:span {:class (into ["absolute" "whitespace-nowrap" "rounded" "px-2" "py-0.5" "text-xs" "font-semibold"]
                          (if active?
                            ["bg-ho-accent" "text-ho-bg"]
                            ["bg-ho-accent-soft" "text-ho-accent-bright"]))
             :style (if book?
                      {:left "6px"
                       :top (if over-chart? "136px" "7px")}
                      {:left "12px"
                       :top "-24px"})}
      text]]))

(defn- label-style
  [{:keys [top-row-height panes-width grip-x ticket-width]} line {:keys [book-width account-height]} pointer]
  (let [beside-book (px (+ ticket-width book-width label-gap-px))
        above-account (px (+ account-height label-gap-px))]
    (case line
      :book {:right beside-book
             :top (px (between label-top-px
                               (or (:y pointer) (/ top-row-height 2))
                               (- top-row-height label-bottom-gap-px)))
             :transform "translateY(-50%)"}
      :account {:left (px (between label-half-width-px
                                   (or (:x pointer) grip-x)
                                   (- panes-width label-half-width-px)))
                :bottom above-account
                :transform "translateX(-50%)"}
      {:right beside-book
       :bottom above-account})))

(defn marks
  "`pointer` is where the pointer is inside the grid, or nil when keys moved
  the line."
  [geometry line on-screen pointer]
  (let [frame (pane-layout/frame geometry on-screen)
        {:keys [title detail]} (pane-layout/label geometry line on-screen)]
    (into [:div
           [:div {:class ["trade-pane-label" "absolute" "z-[2]" "whitespace-nowrap" "rounded-md" "border"
                          "border-ho-accent" "px-[11px]" "py-[7px]" "tabular-nums"]
                  :style (label-style frame line on-screen pointer)
                  :data-role "trade-pane-label"}
            [:div {:class ["text-m" "font-semibold" "text-trading-text"]} title]
            [:div {:class ["text-xs" "text-trading-text-secondary"]} detail]]]
          (map #(guide geometry frame %))
          (pane-layout/guides geometry line on-screen))))
