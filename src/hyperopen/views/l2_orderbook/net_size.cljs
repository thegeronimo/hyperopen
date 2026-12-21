(ns hyperopen.views.l2-orderbook.net-size
  (:require [hyperopen.orderbook.net-size :as net]
            [hyperopen.websocket.orderbook-policy :as policy]))

(defn- duration [seconds]
  (if (= seconds 60) "1m" (str seconds "s")))

(defn controls [ui]
  (let [enabled? (boolean (:net-size? ui))
        seconds (net/window (:net-size-seconds ui))]
    [:div {:class (cond-> ["ob-net-controls"] enabled? (conj "ob-net-on"))}
     [:button {:type "button" :aria-pressed (str enabled?)
               :aria-label "Net size" :data-role "orderbook-net-toggle"
               :title "Show the change in resting size at each price. Left is less, right is more."
               :on {:click [[:actions/toggle-orderbook-net-size]]}}
      [:svg {:width 14 :height 14 :viewBox "0 0 16 16" :fill "none" :stroke "currentColor"
             :stroke-width 1.5 :stroke-linecap "round" :aria-hidden "true"}
       [:path {:d "M8 1.5v13M8 3.5h5M3 8h5m0 4.5h3"}]]
      "Net size"]
     (when enabled?
       [:label.ob-net-window
        [:select {:aria-label "Net size lookback" :data-role "orderbook-net-window"
                  :on {:change [[:actions/select-orderbook-net-size-window [:event.target/value]]]}}
         (for [s net/windows]
           ^{:key s} [:option {:value (str s) :selected (= seconds s)} (duration s)])]
        [:svg {:width 10 :height 7 :viewBox "0 0 10 7" :stroke "currentColor" :fill "none"
               :stroke-width 1.4 :aria-hidden "true"}
         [:path {:d "M1 1.25 5 5.25 9 1.25"}]]])]))

(defn- measurement [baseline unit row]
  (when row
    (let [price (policy/level-price row)
          previous (net/previous-size baseline (:side row) price)
          size (policy/level-size row)
          multiplier (if (= unit :quote) price 1)]
      (when (and previous size multiplier)
        {:previous (* previous multiplier)
         :current (* size multiplier)
         :delta (* (- size previous) multiplier)}))))

(defn context [ui coin mode snapshot unit unavailable?]
  (when (:net-size? ui)
    (let [seconds (net/window (:net-size-seconds ui))
          ref (:net-size-reference ui)
          baseline (when (and (not unavailable?) (= coin (:coin ref)) (= mode (:mode ref))
                              (= seconds (:seconds ref)))
                     (:sizes ref))
          rows (if-let [pairs (:mobile-pairs snapshot)]
                 (mapcat (juxt :bid :ask) pairs)
                 (concat (:desktop-bids snapshot) (:desktop-asks snapshot)))
          entries (when baseline
                    (reduce (fn [acc row]
                              (if-let [m (measurement baseline unit row)]
                                (assoc acc (:row-key row) m)
                                acc))
                            {} rows))
          scale (reduce-kv (fn [largest _ {:keys [delta previous current]}]
                             (max largest (js/Math.abs delta) (* 0.25 (max previous current))))
                           0 (or entries {}))]
      {:entries entries :scale scale :seconds seconds
       :reason (cond unavailable? "Waiting for fresh book data"
                     (nil? baseline) (str "Collecting " (duration seconds) " of depth history")
                     :else "Price outside earlier depth")})))

(defn level [ctx row]
  (when (and ctx row)
    (let [m (get (:entries ctx) (:row-key row))]
      (if m
        (assoc m :scale (if (pos? (:scale ctx)) (/ (:delta m) (:scale ctx)) 0))
        {:reason (:reason ctx)}))))

(defn bar [data side animate?]
  (when data
    [:span {:class (cond-> ["ob-net-bar"]
                     (:reason data) (conj "ob-net-pending")
                     (= :ask side) (conj "ob-net-ask")
                     animate? (conj "ob-net-smooth"))
            :aria-hidden "true" :data-role "orderbook-net-bar"}
     (if (:reason data)
       "–"
       [:span {:style {:transform (str "scaleX(" (:scale data) ")")}}])]))

(defn- amount [v]
  (policy/format-total v :decimals 8))

(defn details [ctx row symbol]
  (when-let [{:keys [previous current delta reason]} (level ctx row)]
    [:div {:class ["border-t" "border-ho-border" "pt-2" "text-trading-text-secondary"]
           :data-role "orderbook-net-detail"}
     [:div.flex.justify-between
      [:span (str "Net size · " (duration (:seconds ctx)))]
      (when delta
        [:span.font-mono.text-ho-text
         (str (when (pos? delta) "+") (amount delta) " " symbol)])]
     [:div.mt-1 (or reason (str (amount previous) " → " (amount current) " " symbol))]]))
