(ns hyperopen.views.trade-view.pane-marks
  "What shows over the trade page while a pane line moves: a label with the
  size, and a dashed guide at each size the line catches on."
  (:require [hyperopen.trade.pane-layout :as pane-layout]
            [hyperopen.ui.pane-line-steps :as steps]
            [hyperopen.views.ui.pane-line :as pane-line]))

(def ^:private label-gap-px 14)
(def ^:private label-half-width-px 90)
(def ^:private label-top-px 96)
(def ^:private label-bottom-gap-px 30)

(defn- px
  [value]
  (str (steps/round value) "px"))

(defn- guide
  [geometry
   {:keys [top-row-height market-bar-bottom panes-width ticket-width]}
   {:keys [line text size active? over-chart?]}]
  (let [book? (= :book line)]
    [:div {:class (into (pane-line/guide-classes active?)
                        (if book? ["border-l"] ["left-0" "border-t"]))
           :style (if book?
                    {:right (px (+ ticket-width size))
                     :top (px market-bar-bottom)
                     :height (px (max 0 (- top-row-height market-bar-bottom)))}
                    {:top (px (pane-layout/top-row-height geometry size))
                     :width (px panes-width)})
           :data-role "trade-pane-guide"}
     (pane-line/guide-text {:text text
                            :active? active?
                            :style (if book?
                                     {:left "6px"
                                      :top (if over-chart? "82px" "7px")}
                                     {:left "12px"
                                      :top "-24px"})})]))

(defn- label-style
  [{:keys [top-row-height market-bar-bottom panes-width grip-x ticket-width]} line {:keys [book-width account-height]} pointer]
  (let [beside-book (px (+ ticket-width book-width label-gap-px))
        above-account (px (+ account-height label-gap-px))]
    (case line
      :book {:right beside-book
             :top (px (steps/clamp (+ market-bar-bottom label-top-px)
                                   (or (:y pointer) (/ top-row-height 2))
                                   (- top-row-height label-bottom-gap-px)))
             :transform "translateY(-50%)"}
      :account {:left (px (steps/clamp label-half-width-px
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
           (pane-line/label {:role-prefix "trade-pane"
                             :title title
                             :detail detail
                             :style (label-style frame line on-screen pointer)})]
          (map #(guide geometry frame %))
          (pane-layout/guides geometry line on-screen))))
