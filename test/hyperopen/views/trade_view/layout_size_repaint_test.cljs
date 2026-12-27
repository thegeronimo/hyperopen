(ns hyperopen.views.trade-view.layout-size-repaint-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.views.active-asset-view :as active-asset-view]
            [hyperopen.views.l2-orderbook-view :as l2-orderbook-view]
            [hyperopen.views.trade-view :as trade-view]
            [hyperopen.views.trade.test-support :as support]))

(deftest trade-view-panels-are-drawn-again-at-another-layout-size-test
  (let [calls (atom {})
        state (support/active-asset-state)
        stub (fn [panel]
               (fn [& _]
                 (swap! calls update panel (fnil inc 0))
                 [:div]))
        draw-at! (fn [width]
                   (support/with-viewport-width width #(trade-view/trade-view state)))]
    (with-redefs [active-asset-view/active-asset-view (stub :market-bar)
                  l2-orderbook-view/l2-orderbook-view (stub :order-book)]
      (draw-at! 1440)
      (draw-at! 1300)
      (is (= {:market-bar 1 :order-book 1} @calls)
          "widths of one layout size share a drawing")
      (draw-at! 1100)
      (is (= {:market-bar 2 :order-book 2} @calls))
      (draw-at! 1023)
      (is (= 3 (:market-bar @calls))
          "the phone's market bar replaces the desktop one without new data"))))
