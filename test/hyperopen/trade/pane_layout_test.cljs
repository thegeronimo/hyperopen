(ns hyperopen.trade.pane-layout-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.schema.contracts :as contracts]
            [hyperopen.trade.layout-actions :as actions]
            [hyperopen.trade.pane-layout :as panes]))

(def ^:private desktop
  {:width 1440 :height 787 :viewport-width 1440 :viewport-height 900})

(def ^:private laptop
  {:width 1280 :height 587 :viewport-width 1280 :viewport-height 700})

(def ^:private narrow
  {:width 1100 :height 787 :viewport-width 1100 :viewport-height 900})

(def ^:private short-window
  {:width 1280 :height 507 :viewport-width 1280 :viewport-height 620})

(def ^:private defaults
  {:book-width 280 :account-height 270 :account-hidden? false})

(defn- after
  "Panes saved once `on-screen` sizes became `to`."
  [geometry saved to]
  (panes/normalize (merge saved (panes/patch geometry (panes/sizes geometry saved) to))))

(deftest nothing-saved-shows-todays-layout-test
  (is (= defaults (panes/sizes desktop {})))
  (is (= {} (panes/grid-style desktop {})))
  (is (= {:trades-beside-book? false :account-hidden? false} (panes/modes desktop {})))
  (is (= 192 (:account-height (panes/sizes short-window {})))
      "a short window keeps the 192 px panel it has today"))

(deftest an-open-risk-detail-has-a-taller-default-test
  (let [detail-open {:account-info {:selected-tab :positions
                                    :positions {:risk? true :expanded-risk "BTC"}}}
        roomy (panes/on-page desktop detail-open)
        cramped (panes/on-page short-window detail-open)
        height #(:account-height (panes/sizes %1 %2))]
    (is (= desktop (panes/on-page desktop {})))
    (is (= 436 (height roomy {})))
    (is (= 320 (height cramped {})))
    (is (= {} (after roomy {:account-share 0.3} (panes/sizes roomy {})))
        "dragged back to that default, nothing stays saved")
    (is (= (height desktop {:account-share 0.3}) (height roomy {:account-share 0.3}))
        "a height the trader chose stays")))

(deftest drag-moves-one-pane-by-the-pointer-test
  (is (= (assoc defaults :book-width 412)
         (panes/drag desktop defaults :book -132 40)))
  (is (= (assoc defaults :account-height 370)
         (panes/drag desktop defaults :account 40 -100)))
  (is (= {:book-width 412 :account-height 370 :account-hidden? false}
         (panes/drag desktop defaults :both -132 -100))))

(deftest drag-stops-at-the-chart-minimums-test
  (is (= 620 (:book-width (panes/drag desktop defaults :book -900 0))))
  (is (= 260 (:book-width (panes/drag desktop defaults :book 900 0))))
  (is (= 462 (:account-height (panes/drag desktop defaults :account 0 -900))))
  (is (= 460 (:book-width (panes/drag laptop defaults :book -900 0))))
  (is (= 192 (:account-height (panes/drag short-window
                                          (panes/sizes short-window {})
                                          :account 0 -10)))
      "where today's height is already past the chart's minimum, it does not jump"))

(deftest drag-catches-on-set-sizes-test
  (is (= 280 (:book-width (panes/drag desktop (assoc defaults :book-width 330) :book 43 0))))
  (is (= 520 (:book-width (panes/drag desktop defaults :book -233 0))))
  (is (= 529 (:book-width (panes/drag desktop defaults :book -249 0))))
  (is (= 270 (:account-height (panes/drag desktop (assoc defaults :account-height 400) :account 0 125)))))

(deftest dragging-the-account-line-to-the-bottom-leaves-only-tabs-test
  (is (= {:book-width 280 :account-height 160 :account-hidden? false}
         (panes/drag desktop defaults :account 0 170)))
  (is (= {:book-width 280 :account-height 50 :account-hidden? true}
         (panes/drag desktop defaults :account 0 180)))
  (is (= {:book-width 280 :account-height 192 :account-hidden? false}
         (panes/drag narrow defaults :account 0 400))
      "a narrow window never hides the tables, the book sits beside them"))

(deftest in-a-window-that-scrolls-the-line-stays-under-the-pointer-test
  (let [from (panes/sizes short-window {})
        line-top (fn [on-screen] (:top-row-height (panes/frame short-window on-screen)))]
    (is (= 192 (:account-height from)))
    (is (= 325 (line-top from)) "10 px of the panel are below the window")
    (is (= 345 (line-top (panes/drag short-window from :account 0 20))))
    (is (= 335 (line-top (panes/press short-window from :account "ArrowDown" false))))
    (is (= from (panes/drag short-window from :account 0 0)) "picking it up changes nothing")
    (is (= from (panes/drag short-window from :both 0 -40)))))

(deftest a-narrow-window-only-moves-the-account-line-test
  (is (= defaults (panes/drag narrow defaults :book -200 0)))
  (is (nil? (panes/press narrow defaults :book "ArrowLeft" false)))
  (is (= [{:line :account :text "Default" :size 270 :active? true}]
         (panes/guides narrow :both defaults))))

(deftest arrow-keys-step-and-home-end-jump-test
  (let [press (fn [line key-name shift?] (panes/press desktop defaults line key-name shift?))]
    (is (= 290 (:book-width (press :book "ArrowLeft" false))))
    (is (= 270 (:book-width (press :book "ArrowRight" false))))
    (is (= 330 (:book-width (press :book "ArrowLeft" true))))
    (is (= 260 (:book-width (press :book "Home" false))))
    (is (= 620 (:book-width (press :book "End" false))))
    (is (= 280 (:account-height (press :account "ArrowUp" false))))
    (is (= 220 (:account-height (press :account "ArrowDown" true))))
    (is (true? (:account-hidden? (press :account "Home" false))))
    (is (= 462 (:account-height (press :account "End" false))))
    (is (= {:book-width 290 :account-height 270 :account-hidden? false}
           (press :both "ArrowLeft" false)))
    (is (nil? (press :book "ArrowUp" false)))
    (is (nil? (press :account "Enter" false)))))

(deftest arrow-down-passes-through-the-smallest-height-before-hiding-test
  (let [smallest (panes/press desktop (assoc defaults :account-height 165) :account "ArrowDown" false)
        hidden (panes/press desktop smallest :account "ArrowDown" false)]
    (is (= 160 (:account-height smallest)))
    (is (= {:book-width 280 :account-height 50 :account-hidden? true} hidden))
    (is (= hidden (panes/press desktop hidden :account "ArrowDown" false)))
    (is (= smallest (panes/press desktop hidden :account "ArrowUp" false)))))

(deftest only-what-changed-is-saved-test
  (is (= {} (after desktop {} defaults)))
  (is (= {:book-width 412} (after desktop {} (assoc defaults :book-width 412))))
  (is (= {} (after desktop {:book-width 412} defaults))
      "back at the default nothing stays saved, so it follows the default")
  (let [saved {:book-width 520 :account-share 0.6}
        shown (panes/sizes laptop saved)]
    (is (= {:book-width 460 :account-height 262 :account-hidden? false} shown))
    (is (= saved (after laptop saved shown))
        "a smaller window fits the sizes without overwriting them")
    (is (= {:book-width 450 :account-share 0.6}
           (after laptop saved (panes/press laptop shown :both "ArrowRight" false)))
        "moving one pane with the corner leaves the other one's saved size alone")))

(deftest hiding-keeps-the-height-to-come-back-to-test
  (let [saved {:account-share 0.5}
        hidden (after desktop saved (panes/press desktop (panes/sizes desktop saved) :account "Home" false))]
    (is (= {:account-share 0.5 :account-hidden? true} hidden))
    (is (= 50 (:account-height (panes/sizes desktop hidden))))
    (is (= 394 (:account-height (panes/sizes desktop (panes/normalize (assoc hidden :account-hidden? false))))))
    (is (= 394 (:account-height (panes/sizes narrow hidden)))
        "a narrow window shows the tables at that height")))

(deftest trades-join-the-book-from-520-px-test
  (let [beside? (fn [geometry width]
                  (:trades-beside-book? (panes/modes geometry {:book-width width})))]
    (is (false? (beside? desktop 519)))
    (is (true? (beside? desktop 520)))
    (is (false? (beside? laptop 520)))
    (is (false? (beside? narrow 520)))
    (is (true? (beside? (panes/window-geometry {} 1440) 520))
        "known from the window's width alone, before anything is measured"))
  (is (= {:trades-beside-book? true :account-hidden? true}
         (panes/modes-on-screen desktop {:book-width 520 :account-height 50 :account-hidden? true}))))

(deftest a-measurement-from-another-window-width-is-not-used-test
  (let [state {:trade-ui {:pane-geometry desktop}}]
    (is (= desktop (panes/window-geometry state 1440)))
    (is (= {:width 1100 :viewport-width 1100} (panes/window-geometry state 1100)))))

(deftest frame-follows-the-lines-test
  (is (= {:ticket-width 320 :top-row-height 517 :market-bar-height 53 :market-bar-bottom 53 :panes-width 1120 :grip-x 420}
         (panes/frame desktop defaults)))
  (is (= 91 (:market-bar-height (panes/frame (assoc desktop :market-bar-height 91) defaults)))
      "the two lines of an event with many answers")
  (is (= {:ticket-width 320 :top-row-height 517 :market-bar-height 53 :market-bar-bottom 53 :panes-width 1100 :grip-x 390}
         (panes/frame narrow defaults))))

(deftest label-text-test
  (let [book (fn [geometry width]
               (panes/label geometry :book (assoc (panes/sizes geometry {}) :book-width width)))]
    (is (= {:title "Order book 280 px" :detail "Default"} (book desktop 280)))
    (is (= "Chart is at its narrowest" (:detail (book desktop 620))))
    (is (= "Narrowest" (:detail (book desktop 260))))
    (is (= "Book and trades together" (:detail (book desktop 540))))
    (is (= "Trades joins at 520 px" (:detail (book desktop 412))))
    (is (= "Order book width" (:detail (book laptop 412)))))
  (is (= {:title "7 rows" :detail "6 book levels a side"}
         (panes/label desktop :account defaults)))
  (is (= {:title "7 rows" :detail "5 book levels a side"}
         (panes/label (assoc desktop :market-bar-height 91) :account defaults)))
  (is (= {:title "15 rows" :detail "Chart is at its shortest"}
         (panes/label desktop :account (assoc defaults :account-height 462))))
  (is (= {:title "Tabs only" :detail "10 book levels a side"}
         (panes/label desktop :account {:book-width 280 :account-height 50 :account-hidden? true})))
  (is (= {:title "Order book 412 px · 7 rows" :detail "6 book levels a side"}
         (panes/label desktop :both (assoc defaults :book-width 412)))))

(deftest guides-mark-the-sizes-a-line-catches-on-test
  (is (= [["Default" 280 true false] ["Book + trades" 520 false true]]
         (map (juxt :text :size :active? :over-chart?) (panes/guides desktop :book defaults))))
  (is (= ["Default"] (map :text (panes/guides laptop :book defaults)))
      "no guide for a width this window cannot reach")
  (is (= [["Default" 270 true] ["Tabs only" 50 false]]
         (map (juxt :text :size :active?) (panes/guides desktop :account defaults))))
  (is (= 4 (count (panes/guides desktop :both defaults)))))

(deftest menus-offer-sizes-that-fit-test
  (let [items (fn [geometry line on-screen]
                (map (juxt :text :detail :selected?) (:items (panes/menu geometry line on-screen))))]
    (is (= [["Narrow" "260 px" false] ["Default" "280 px" true]
            ["Wide" "400 px" false] ["Book + trades" "520 px" false]]
           (items desktop :book defaults)))
    (is (= ["Narrow" "Default" "Wide"] (map first (items laptop :book defaults))))
    (is (= [["Tabs only" "" false] ["Default" "7 rows" true] ["Half" "13 rows" false] ["Tallest" "15 rows" false]]
           (items desktop :account defaults)))
    (is (= ["Default" "Half" "Tallest"] (map first (items narrow :account defaults))))
    (is (= [["Tabs only" "" true]]
           (filter last (items desktop :account {:book-width 280 :account-height 50 :account-hidden? true}))))))

(deftest menu-items-save-what-they-say-test
  (doseq [line [:book :account]
          item (:items (panes/menu desktop line defaults))
          :let [shown (panes/sizes desktop (panes/normalize (:patch item)))]]
    (testing (:text item)
      (is (true? (:selected? (some #(when (= (:id item) (:id %)) %)
                                   (:items (panes/menu desktop line shown))))))))
  (is (= {:book-width nil}
         (:patch (second (:items (panes/menu desktop :book defaults)))))))

(deftest summary-for-trading-settings-test
  (is (= "Order book 280 px, account 7 rows" (panes/summary desktop {})))
  (is (= "Order book 412 px, account tabs only"
         (panes/summary desktop {:book-width 412 :account-hidden? true})))
  (is (= "At their defaults" (panes/summary {:viewport-width 430} {})))
  (is (= "Changed on this device" (panes/summary narrow {:account-share 0.5}))))

(deftest grid-style-carries-the-saved-sizes-test
  (is (= {:--trade-book-width "412px"} (panes/grid-style desktop {:book-width 412})))
  (is (= {:--trade-account-want "41.2%"
          :--trade-account-panel-height "var(--trade-account-saved-height)"}
         (panes/grid-style desktop {:account-share 0.412})))
  (is (= "152px" (:--trade-account-want (panes/grid-style short-window {:account-share 0.3})))
      "in a window that scrolls, a percentage would be of the scrolled height"))

(deftest unreadable-storage-is-the-default-test
  (is (= {} (panes/restore nil)))
  (is (= {} (panes/restore "")))
  (is (= {} (panes/restore "not json")))
  (is (= {} (panes/restore "[1,2]")))
  (is (= {} (panes/restore "{\"book-width\":\"wide\",\"account-share\":7,\"account-hidden?\":\"yes\"}")))
  (is (= {:book-width 260} (panes/restore "{\"book-width\":12}")))
  (is (= {:book-width 412 :account-share 0.4 :account-hidden? true :volume-share 0.25}
         (panes/restore "{\"book-width\":412,\"account-share\":0.4,\"account-hidden?\":true,\"volume-share\":0.25,\"extra\":1}"))))

(deftest limits-that-hold-text-grow-with-the-browsers-text-test
  (let [large-text (assoc desktop :height 759 :text-scale 1.25)
        from (panes/sizes large-text {})
        tallest (panes/drag large-text from :account 0 -900)]
    (is (= defaults from) "30% of the window either way")
    (is (= (- 759 406) (:account-height tallest)) "the chart's row needs 20.3125rem")
    (is (= "Chart is at its shortest" (:detail (panes/label large-text :account tallest))))
    (is (= "8 rows" (:title (panes/label large-text :account tallest))))
    (is (= {:account-height 63 :account-hidden? true}
           (dissoc (panes/drag large-text from :account 0 900) :book-width)))))

(deftest actions-save-to-state-and-this-device-test
  (let [state {:trade-ui {:panes {:book-width 412 :volume-share 0.2}}}]
    (is (= [[:effects/save-many [[[:trade-ui :panes] {:book-width 412 :account-share 0.5 :volume-share 0.2}]
                                 [[:trade-ui :pane-menu] nil]
                                 [[:trade-ui :pane-preview] nil]]]
            [:effects/local-storage-set-json "hyperopen:trade-panes:v1"
             {:book-width 412 :account-share 0.5 :volume-share 0.2}]]
           (actions/set-trade-panes state {:account-share 0.5 :account-hidden? false})))
    (is (= {:volume-share 0.2}
           (get-in (actions/set-trade-panes state {:book-width nil}) [1 2])))
    (is (= {} (get-in (actions/reset-trade-panes state) [1 2])))
    (is (= {:book-width 412 :account-hidden? true :volume-share 0.2}
           (get-in (actions/toggle-trade-account-panel state) [1 2])))))

(deftest a-drag-back-to-where-it-began-saves-nothing-new-test
  (is (= {} (panes/patch desktop defaults defaults)))
  (is (= {:book-width 412}
         (get-in (actions/set-trade-panes {:trade-ui {:panes {:book-width 412}}}
                                          (panes/patch desktop defaults defaults))
                 [1 2])))
  (is (= [{}] (contracts/assert-action-args! :actions/set-trade-panes
                                             [(panes/patch desktop defaults defaults)]
                                             {:phase :test}))))

(deftest what-opens-an-account-tab-also-shows-its-table-test
  (let [state {:trade-ui {:panes {:account-share 0.5 :account-hidden? true} :pane-geometry desktop}}]
    (is (= {:account-share 0.5}
           (get-in (actions/show-trade-account-panel state) [1 2])))
    (is (= [] (actions/show-trade-account-panel (update-in state [:trade-ui :panes] dissoc :account-hidden?))))
    (is (= [] (actions/show-trade-account-panel (assoc-in state [:trade-ui :pane-geometry] narrow)))
        "a narrower window shows the tables anyway and keeps the choice for wider ones")))

(deftest measuring-only-saves-a-real-change-test
  (is (= [[:effects/save [:trade-ui :pane-geometry] desktop]]
         (actions/measure-trade-panes {} desktop)))
  (is (= [] (actions/measure-trade-panes {:trade-ui {:pane-geometry desktop}} desktop)))
  (is (= [] (actions/measure-trade-panes {} (assoc desktop :height 0)))
      "a page that is not laid out yet has no size")
  (is (= [[:effects/save [:trade-ui :pane-geometry] narrow]
          [:effects/save [:trade-ui :pane-menu] nil]]
         (actions/measure-trade-panes {:trade-ui {:pane-geometry desktop :pane-menu :book}} narrow))
      "a menu open while the window changes closes"))

(deftest a-menu-and-a-drag-preview-save-nothing-on-the-device-test
  (is (= [[:effects/save [:trade-ui :pane-menu] :account]] (actions/open-trade-pane-menu {} :account)))
  (is (= [[:effects/save [:trade-ui :pane-menu] nil]] (actions/close-trade-pane-menu {})))
  (is (= [[:effects/save [:trade-ui :pane-preview] {:trades-beside-book? true}]]
         (actions/preview-trade-panes {} {:trades-beside-book? true})))
  (is (= [[:effects/save [:trade-ui :pane-preview] nil]] (actions/preview-trade-panes {} nil))))

(def ^:private geometry-gen
  (gen/let [width (gen/choose 1024 3840)
            viewport-height (gen/choose 420 2160)
            scrollbar (gen/elements [0 15])
            text-scale (gen/elements [nil 1 1.125 1.25 1.5])]
    (cond-> {:width (- width scrollbar)
             :height (- viewport-height 113)
             :viewport-width width
             :viewport-height viewport-height}
      text-scale (assoc :text-scale text-scale))))

(def ^:private panes-gen
  (gen/let [book (gen/one-of [(gen/return nil) (gen/choose 100 3000)])
            share (gen/one-of [(gen/return nil) (gen/choose 1 99)])
            hidden? gen/boolean]
    (panes/normalize {:book-width book
                      :account-share (when share (/ share 100))
                      :account-hidden? hidden?})))

(def ^:private line-gen
  (gen/elements [:book :account :both]))

(defn- rem-px
  "The stylesheet's `value` rem in this window."
  [{:keys [text-scale]} value]
  (js/Math.round (* 16 value (or text-scale 1))))

(defn- least-account-height
  [{:keys [viewport-width] :as geometry}]
  (rem-px geometry (if (>= viewport-width 1280) 10 12)))

(defn- fits?
  [{:keys [width height viewport-width] :as geometry} {:keys [book-width account-height account-hidden?]}]
  (let [today (:account-height (panes/sizes geometry {}))]
    (and (<= 260 book-width (max 260 (- width 820)))
         (if account-hidden?
           (and (>= viewport-width 1280) (= (rem-px geometry 3.125) account-height))
           (<= (least-account-height geometry)
               account-height
               (max today (- height (rem-px geometry 20.3125))))))))

(defn- holds?
  [property]
  (let [{:keys [pass?] :as result} (tc/quick-check 300 property)]
    (when-not pass? (println (select-keys result [:seed :shrunk])))
    pass?))

(deftest every-move-leaves-room-for-the-chart-property-test
  (is (holds? (prop/for-all [geometry geometry-gen
                             saved panes-gen
                             line line-gen
                             dx (gen/choose -4000 4000)
                             dy (gen/choose -2500 2500)
                             key-name (gen/elements ["ArrowLeft" "ArrowRight" "ArrowUp" "ArrowDown" "Home" "End"])
                             shift? gen/boolean]
                (let [from (panes/sizes geometry saved)]
                  (and (fits? geometry from)
                       (fits? geometry (panes/drag geometry from line dx dy))
                       (fits? geometry (or (panes/press geometry from line key-name shift?) from))))))))

(deftest the-account-line-follows-the-pointer-down-property-test
  (is (holds? (prop/for-all [geometry geometry-gen
                             saved panes-gen
                             dy (gen/choose 1 1500)]
                (let [line-top #(:top-row-height (panes/frame geometry %))
                      from (panes/sizes geometry saved)
                      to (panes/drag geometry from :account 0 dy)
                      default (:account-height (panes/sizes geometry {}))]
                  (or (:account-hidden? to)
                      (contains? #{(least-account-height geometry) default} (:account-height to))
                      (= (+ (line-top from) dy) (line-top to))))))))

(deftest a-size-saved-here-comes-back-here-property-test
  (is (holds? (prop/for-all [geometry geometry-gen
                             saved panes-gen
                             line line-gen
                             dx (gen/choose -1500 1500)
                             dy (gen/choose -1500 1500)]
                (let [from (panes/sizes geometry saved)
                      to (panes/drag geometry from line dx dy)
                      stored (after geometry saved to)
                      back (panes/sizes geometry (panes/restore (js/JSON.stringify (clj->js stored))))]
                  (and (= (:book-width to) (:book-width back))
                       (= (:account-hidden? to) (:account-hidden? back))
                       (<= (js/Math.abs (- (:account-height to) (:account-height back))) 1)))))))
