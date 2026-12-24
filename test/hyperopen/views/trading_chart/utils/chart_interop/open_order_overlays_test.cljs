(ns hyperopen.views.trading-chart.utils.chart-interop.open-order-overlays-test
  (:require [clojure.string :as str]
            [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.platform :as platform]
            [hyperopen.views.trading-chart.utils.chart-interop :as chart-interop]
            [hyperopen.views.trading-chart.utils.chart-interop.open-order-overlays :as open-order-overlays]
            [hyperopen.views.trading-chart.test-support.fake-dom :as fake-dom]))

(deftest open-order-overlays-render-lines-and-inline-cancel-test
  (let [document (fake-dom/make-fake-document)
        container (fake-dom/make-fake-element "div")
        unsubscribes* (atom 0)
        subscribe-fn (fn [_] nil)
        unsubscribe-fn (fn [_]
                         (swap! unsubscribes* inc))
        time-scale #js {:subscribeVisibleTimeRangeChange subscribe-fn
                        :unsubscribeVisibleTimeRangeChange unsubscribe-fn
                        :subscribeVisibleLogicalRangeChange subscribe-fn
                        :unsubscribeVisibleLogicalRangeChange unsubscribe-fn
                        :subscribeSizeChange subscribe-fn
                        :unsubscribeSizeChange unsubscribe-fn}
        chart #js {:timeScale (fn [] time-scale)
                   :subscribeCrosshairMove subscribe-fn
                   :unsubscribeCrosshairMove unsubscribe-fn
                   :subscribeClick subscribe-fn
                   :unsubscribeClick unsubscribe-fn}
        main-series #js {:priceToCoordinate (fn [price]
                                              (* 2 price))
                         :subscribeDataChanged subscribe-fn
                         :unsubscribeDataChanged unsubscribe-fn}
        chart-obj #js {:chart chart
                       :mainSeries main-series}
        canceled-oids* (atom [])
        orders [{:coin "SOL"
                 :oid 11
                 :side "B"
                 :type "limit"
                 :sz "1.00"
                 :px "60.0"}
                {:coin "SOL"
                 :oid 12
                 :side "A"
                 :type "limit"
                 :sz "2.25"
                 :px "61.5"}]]
    (chart-interop/sync-open-order-overlays!
     chart-obj
     container
     orders
     {:document document
      :on-cancel-order (fn [order]
                         (swap! canceled-oids* conj (:oid order)))
      :format-price (fn [price _raw]
                      (str "P" price))
      :format-size (fn [size]
                     (str "S" size))})
    (is (= 1 (alength (.-children container))))
    (let [overlay-root (aget (.-children container) 0)
          text (str/join " " (fake-dom/collect-text-content overlay-root))
          cancel-button (fake-dom/find-dom-node overlay-root
                                       #(= "button" (some-> (.-tagName %) str/lower-case)))]
      (is (str/includes? text "Limit S1.00 @ $P60.0"))
      (is (str/includes? text "Limit S2.25 @ $P61.5"))
      (is (some? cancel-button))
      (fake-dom/click-dom-node! cancel-button))
    (is (= 1 (count @canceled-oids*)))
    (is (contains? #{11 12} (first @canceled-oids*)))
    (chart-interop/clear-open-order-overlays! chart-obj)
    (is (= 0 (alength (.-children container))))
    (is (= 4 @unsubscribes*))))

(deftest open-order-overlays-inline-cancel-pointerdown-dispatches-once-test
  (let [document (fake-dom/make-fake-document)
        container (fake-dom/make-fake-element "div")
        subscribe-fn (fn [_] nil)
        time-scale #js {:subscribeVisibleTimeRangeChange subscribe-fn
                        :unsubscribeVisibleTimeRangeChange subscribe-fn
                        :subscribeVisibleLogicalRangeChange subscribe-fn
                        :unsubscribeVisibleLogicalRangeChange subscribe-fn
                        :subscribeSizeChange subscribe-fn
                        :unsubscribeSizeChange subscribe-fn}
        chart #js {:timeScale (fn [] time-scale)
                   :subscribeCrosshairMove subscribe-fn
                   :unsubscribeCrosshairMove subscribe-fn
                   :subscribeClick subscribe-fn
                   :unsubscribeClick subscribe-fn}
        main-series #js {:priceToCoordinate (fn [price]
                                              (* 2 price))
                         :subscribeDataChanged subscribe-fn
                         :unsubscribeDataChanged subscribe-fn}
        chart-obj #js {:chart chart
                       :mainSeries main-series}
        canceled-oids* (atom [])
        order {:coin "SOL"
               :oid 11
               :side "B"
               :type "limit"
               :sz "1.00"
               :px "60.0"}]
    (chart-interop/sync-open-order-overlays!
     chart-obj
     container
     [order]
     {:document document
      :on-cancel-order (fn [order*]
                         (swap! canceled-oids* conj (:oid order*)))})
    (let [overlay-root (aget (.-children container) 0)
          cancel-button (fake-dom/find-dom-node overlay-root
                                       #(= "button" (some-> (.-tagName %) str/lower-case)))]
      (is (some? cancel-button))
      (fake-dom/pointer-down-dom-node! cancel-button)
      (fake-dom/click-dom-node! cancel-button))
    (is (= [11] @canceled-oids*))
    (chart-interop/clear-open-order-overlays! chart-obj)))

(defn- cancel-button-of
  [order on-cancel-order]
  (let [^js container (fake-dom/make-fake-element "div")
        nothing (fn [_] nil)
        time-scale #js {:subscribeVisibleTimeRangeChange nothing
                        :subscribeVisibleLogicalRangeChange nothing
                        :subscribeSizeChange nothing}]
    (chart-interop/sync-open-order-overlays!
     #js {:chart #js {:timeScale (fn [] time-scale)
                      :subscribeCrosshairMove nothing
                      :subscribeClick nothing}
          :mainSeries #js {:priceToCoordinate identity
                           :subscribeDataChanged nothing}}
     container
     [order]
     {:document (fake-dom/make-fake-document) :on-cancel-order on-cancel-order})
    (fake-dom/find-dom-node (aget (.-children container) 0)
                            (fn [^js node] (= "button" (some-> (.-tagName node) str/lower-case))))))

(deftest each-press-on-the-inline-cancel-counts-once-test
  (let [now (atom 1000)
        cancels (atom 0)
        button (cancel-button-of {:coin "SOL" :oid 11 :side "B" :type "limit" :sz "1.00" :px "60.0"}
                                 (fn [_] (swap! cancels inc)))
        after! (fn [ms event-name payload]
                 (swap! now + ms)
                 (fake-dom/dispatch-dom-event-with-payload! button event-name payload)
                 @cancels)
        pointer-click #js {:detail 1}
        key-click #js {:detail 0}]
    (with-redefs [platform/now-ms (fn [] @now)]
      (testing "all events of a press that is held for long"
        (is (= [1 1 1 1] [(after! 0 "pointerdown" nil)
                          (after! 0 "touchstart" nil)
                          (after! 1 "mousedown" nil)
                          (after! 3000 "click" pointer-click)])))
      (testing "the next press, when the first one has cancelled nothing"
        (is (= [2 2 2] [(after! 3000 "pointerdown" nil)
                        (after! 80 "click" pointer-click)
                        (after! 80 "pointerdown" nil)])
            "and its double click"))
      (testing "the keyboard, also after a press that was let go elsewhere"
        (is (= [3 3 4] [(after! 3000 "click" key-click)
                        (after! 100 "click" key-click)
                        (after! 3000 "click" key-click)]))))))

(deftest open-order-overlays-stacks-overlapping-tpsl-badges-test
  (let [document (fake-dom/make-fake-document)
        container (fake-dom/make-fake-element "div")
        subscribe-fn (fn [_] nil)
        time-scale #js {:subscribeVisibleTimeRangeChange subscribe-fn
                        :unsubscribeVisibleTimeRangeChange subscribe-fn
                        :subscribeVisibleLogicalRangeChange subscribe-fn
                        :unsubscribeVisibleLogicalRangeChange subscribe-fn
                        :subscribeSizeChange subscribe-fn
                        :unsubscribeSizeChange subscribe-fn}
        chart #js {:timeScale (fn [] time-scale)
                   :subscribeCrosshairMove subscribe-fn
                   :unsubscribeCrosshairMove subscribe-fn
                   :subscribeClick subscribe-fn
                   :unsubscribeClick subscribe-fn}
        main-series #js {:priceToCoordinate (fn [_price] 120)
                         :subscribeDataChanged subscribe-fn
                         :unsubscribeDataChanged subscribe-fn}
        chart-obj #js {:chart chart
                       :mainSeries main-series}
        orders [{:coin "SOL"
                 :oid 901
                 :side "A"
                 :type "takeprofitmarket"
                 :tpsl "tp"
                 :sz "0.40"
                 :px "50.0"}
                {:coin "SOL"
                 :oid 902
                 :side "A"
                 :type "stoplossmarket"
                 :tpsl "sl"
                 :sz "0.40"
                 :px "50.0"}]]
    (chart-interop/sync-open-order-overlays!
     chart-obj
     container
     orders
     {:document document})
    (let [overlay-root (aget (.-children container) 0)
          text (str/join " " (fake-dom/collect-text-content overlay-root))
          tp-badge (fake-dom/find-dom-node overlay-root
                                           #(= "tp" (aget % "data-order-kind")))
          sl-badge (fake-dom/find-dom-node overlay-root
                                           #(= "sl" (aget % "data-order-kind")))
          tp-top (some-> tp-badge .-style (aget "top"))
          sl-top (some-> sl-badge .-style (aget "top"))
          tp-left (some-> tp-badge .-style (aget "left"))
          sl-left (some-> sl-badge .-style (aget "left"))]
      (is (some? tp-badge))
      (is (some? sl-badge))
      (is (str/includes? text "TP"))
      (is (str/includes? text "SL"))
      (is (not= tp-top sl-top))
      (is (not= tp-left sl-left)))
    (chart-interop/clear-open-order-overlays! chart-obj)))

(deftest open-order-overlays-sync-skips-rerender-for-unchanged-identities-test
  (let [document (fake-dom/make-fake-document)
        container (fake-dom/make-fake-element "div")
        subscribe-fn (fn [_] nil)
        time-scale #js {:subscribeVisibleTimeRangeChange subscribe-fn
                        :unsubscribeVisibleTimeRangeChange subscribe-fn
                        :subscribeVisibleLogicalRangeChange subscribe-fn
                        :unsubscribeVisibleLogicalRangeChange subscribe-fn
                        :subscribeSizeChange subscribe-fn
                        :unsubscribeSizeChange subscribe-fn}
        chart #js {:timeScale (fn [] time-scale)
                   :subscribeCrosshairMove subscribe-fn
                   :unsubscribeCrosshairMove subscribe-fn
                   :subscribeClick subscribe-fn
                   :unsubscribeClick subscribe-fn}
        price-to-coordinate-calls* (atom 0)
        main-series #js {:priceToCoordinate (fn [price]
                                              (swap! price-to-coordinate-calls* inc)
                                              (* 2 price))
                         :subscribeDataChanged subscribe-fn
                         :unsubscribeDataChanged subscribe-fn}
        chart-obj #js {:chart chart
                       :mainSeries main-series}
        orders [{:coin "SOL" :oid 101 :side "B" :type "limit" :sz "1.0" :px "10"}
                {:coin "SOL" :oid 102 :side "A" :type "limit" :sz "2.0" :px "11"}]
        format-price (fn [price _raw] (str price))
        format-size (fn [size] (str size))
        on-cancel-order (fn [_] nil)]
    (chart-interop/sync-open-order-overlays!
     chart-obj
     container
     orders
     {:document document
      :format-price format-price
      :format-size format-size
      :on-cancel-order on-cancel-order})
    (is (= 2 @price-to-coordinate-calls*))
    (chart-interop/sync-open-order-overlays!
     chart-obj
     container
     orders
     {:document document
      :format-price format-price
      :format-size format-size
      :on-cancel-order on-cancel-order})
    (is (= 2 @price-to-coordinate-calls*))
    (let [overlay-root (aget (.-children container) 0)
          first-row (aget (.-children overlay-root) 0)]
      (chart-interop/sync-open-order-overlays!
       chart-obj
       container
       (mapv identity orders)
       {:document document
        :format-price format-price
        :format-size format-size
        :on-cancel-order on-cancel-order})
      (is (= 4 @price-to-coordinate-calls*))
      (is (identical? first-row
                      (aget (.-children overlay-root) 0))))
    (chart-interop/clear-open-order-overlays! chart-obj)))

(deftest open-order-overlays-retained-row-updates-cancel-handler-and-order-test
  (let [document (fake-dom/make-fake-document)
        container (fake-dom/make-fake-element "div")
        subscribe-fn (fn [_] nil)
        time-scale #js {:subscribeVisibleTimeRangeChange subscribe-fn
                        :unsubscribeVisibleTimeRangeChange subscribe-fn
                        :subscribeVisibleLogicalRangeChange subscribe-fn
                        :unsubscribeVisibleLogicalRangeChange subscribe-fn
                        :subscribeSizeChange subscribe-fn
                        :unsubscribeSizeChange subscribe-fn}
        chart #js {:timeScale (fn [] time-scale)
                   :subscribeCrosshairMove subscribe-fn
                   :unsubscribeCrosshairMove subscribe-fn
                   :subscribeClick subscribe-fn
                   :unsubscribeClick subscribe-fn}
        main-series #js {:priceToCoordinate (fn [price]
                                              (* 2 price))
                         :subscribeDataChanged subscribe-fn
                         :unsubscribeDataChanged subscribe-fn}
        chart-obj #js {:chart chart
                       :mainSeries main-series}
        first-canceled* (atom [])
        second-canceled* (atom [])
        first-order {:coin "SOL"
                     :oid 301
                     :side "B"
                     :type "limit"
                     :sz "1.00"
                     :px "60.0"}
        second-order {:coin "SOL"
                      :oid 301
                      :side "B"
                      :type "limit"
                      :sz "2.50"
                      :px "62.25"}
        format-price (fn [price _raw] (str "P" price))
        format-size (fn [size] (str "S" size))]
    (chart-interop/sync-open-order-overlays!
     chart-obj
     container
     [first-order]
     {:document document
      :on-cancel-order (fn [order]
                         (swap! first-canceled* conj order))
      :format-price format-price
      :format-size format-size})
    (let [overlay-root (aget (.-children container) 0)
          row (aget (.-children overlay-root) 0)
          cancel-button (fake-dom/find-dom-node row
                                                #(= "button" (some-> (.-tagName %) str/lower-case)))]
      (is (some? cancel-button))
      (chart-interop/sync-open-order-overlays!
       chart-obj
       container
       [second-order]
       {:document document
        :on-cancel-order (fn [order]
                           (swap! second-canceled* conj order))
        :format-price format-price
        :format-size format-size})
      (let [text (str/join " " (fake-dom/collect-text-content row))]
        (is (identical? row (aget (.-children overlay-root) 0)))
        (is (identical? cancel-button
                        (fake-dom/find-dom-node row
                                                #(= "button" (some-> (.-tagName %) str/lower-case)))))
        (is (str/includes? text "Limit S2.50 @ $P62.25"))
        (is (not (str/includes? text "Limit S1.00 @ $P60.0"))))
      (fake-dom/click-dom-node! cancel-button))
    (is (= [] @first-canceled*))
    (is (= [second-order] @second-canceled*))
    (chart-interop/clear-open-order-overlays! chart-obj)))

(deftest open-order-overlays-repaint-retains-row-dom-on-visible-range-change-test
  (let [document (fake-dom/make-fake-document)
        container (fake-dom/make-fake-element "div")
        logical-handler* (atom nil)
        subscribe-fn (fn [_] nil)
        y-offset* (atom 0)
        time-scale #js {:subscribeVisibleTimeRangeChange subscribe-fn
                        :unsubscribeVisibleTimeRangeChange subscribe-fn
                        :subscribeVisibleLogicalRangeChange (fn [handler]
                                                              (reset! logical-handler* handler))
                        :unsubscribeVisibleLogicalRangeChange subscribe-fn
                        :subscribeSizeChange subscribe-fn
                        :unsubscribeSizeChange subscribe-fn}
        chart #js {:timeScale (fn [] time-scale)}
        main-series #js {:priceToCoordinate (fn [price]
                                              (+ (* 2 price) @y-offset*))
                         :subscribeDataChanged subscribe-fn
                         :unsubscribeDataChanged subscribe-fn}
        chart-obj #js {:chart chart
                       :mainSeries main-series}
        order {:coin "SOL" :oid 201 :side "B" :type "limit" :sz "1.0" :px "10"}]
    (chart-interop/sync-open-order-overlays!
     chart-obj
     container
     [order]
     {:document document})
    (let [overlay-root (aget (.-children container) 0)
          row (aget (.-children overlay-root) 0)
          badge (fake-dom/find-dom-node row #(= "order" (aget % "data-order-kind")))
          cancel-button (fake-dom/find-dom-node row
                                                #(= "button" (some-> (.-tagName %) str/lower-case)))
          initial-top (some-> row .-style (aget "top"))]
      (reset! y-offset* 15)
      (@logical-handler* #js {:from 1 :to 2})
      (is (identical? row (aget (.-children overlay-root) 0)))
      (is (identical? badge
                      (fake-dom/find-dom-node row #(= "order" (aget % "data-order-kind")))))
      (is (identical? cancel-button
                      (fake-dom/find-dom-node row
                                              #(= "button" (some-> (.-tagName %) str/lower-case)))))
      (is (not= initial-top (some-> row .-style (aget "top")))))
    (chart-interop/sync-open-order-overlays!
     chart-obj
     container
     [{:coin "SOL" :oid 201 :side "B" :type "limit" :sz "2.5" :px "14"}]
     {:document document
      :format-price (fn [price _raw] (str price))
      :format-size (fn [size] (str size))})
    (let [overlay-root (aget (.-children container) 0)
          row (aget (.-children overlay-root) 0)
          text (str/join " " (fake-dom/collect-text-content row))]
      (is (str/includes? text "Limit 2.5 @ $14")))
    (chart-interop/clear-open-order-overlays! chart-obj)))

(deftest open-order-overlays-coalesces-subscription-repaints-per-frame-test
  (let [document (fake-dom/make-fake-document)
        container (fake-dom/make-fake-element "div")
        subscription-callbacks* (atom {})
        subscribe-fn (fn [k]
                       (fn [callback]
                         (swap! subscription-callbacks* assoc k callback)))
        time-scale #js {:subscribeVisibleTimeRangeChange (subscribe-fn :visible-time-range)
                        :unsubscribeVisibleTimeRangeChange (fn [_] nil)
                        :subscribeVisibleLogicalRangeChange (subscribe-fn :visible-logical-range)
                        :unsubscribeVisibleLogicalRangeChange (fn [_] nil)
                        :subscribeSizeChange (subscribe-fn :size-change)
                        :unsubscribeSizeChange (fn [_] nil)}
        main-series #js {:priceToCoordinate (fn [price]
                                              (* 2 price))
                         :subscribeDataChanged (subscribe-fn :data-changed)
                         :unsubscribeDataChanged (fn [_] nil)}
        chart #js {:timeScale (fn [] time-scale)}
        chart-obj #js {:chart chart
                       :mainSeries main-series}
        orders [{:coin "SOL" :oid 201 :side "B" :type "limit" :sz "1.0" :px "10"}]
        render-calls* (atom 0)
        next-frame-id* (atom 0)
        scheduled-frame* (atom nil)]
    (with-redefs [open-order-overlays/render-overlays! (fn [_]
                                                         (swap! render-calls* inc))
                  open-order-overlays/*schedule-overlay-repaint-frame!* (fn [callback]
                                                                          (let [frame-id (swap! next-frame-id* inc)
                                                                                wrapped (fn []
                                                                                          (reset! scheduled-frame* nil)
                                                                                          (callback))]
                                                                            (reset! scheduled-frame* {:id frame-id
                                                                                                      :callback wrapped})
                                                                            frame-id))
                  open-order-overlays/*cancel-overlay-repaint-frame!* (fn [frame-id]
                                                                        (when (= frame-id (:id @scheduled-frame*))
                                                                          (reset! scheduled-frame* nil)))]
      (open-order-overlays/sync-open-order-overlays!
       chart-obj
       container
       orders
       {:document document})
      (is (= 1 @render-calls*))
      ((get @subscription-callbacks* :visible-logical-range) nil)
      ((get @subscription-callbacks* :size-change) nil)
      ((get @subscription-callbacks* :data-changed) nil)
      (is (= 1 (:id @scheduled-frame*)))
      (is (= 1 @render-calls*))
      ((:callback @scheduled-frame*))
      (is (= 2 @render-calls*))
      (is (nil? @scheduled-frame*))
      (open-order-overlays/clear-open-order-overlays! chart-obj))))
