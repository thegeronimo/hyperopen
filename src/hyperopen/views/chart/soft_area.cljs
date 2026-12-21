(ns hyperopen.views.chart.soft-area
  (:require [clojure.string :as str]))

(defn gradient [id tone edge baseline opacity]
  [:linearGradient {:id id :class [tone] :gradientUnits "userSpaceOnUse"
                    :x1 0 :x2 0 :y1 edge :y2 baseline}
   [:stop {:offset "0" :stop-color "currentColor" :stop-opacity opacity}]
   [:stop {:offset "1" :stop-color "currentColor" :stop-opacity 0.035}]])

(defn paths [coords baseline]
  (let [line (str "M" (str/join " L" (map (fn [[x y]] (str x " " y)) coords)))]
    {:line line
     :area (str line " V" baseline " H" (ffirst coords) " Z")}))

(defn fill [id segments]
  [:path {:d (str/join " " (map :area segments)) :fill (str "url(#" id ")")
          :stroke "none" :pointer-events "none" :aria-hidden true}])
