(ns hyperopen.views.trading-chart.pane-sizes-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.views.trading-chart.pane-sizes :as pane-sizes]
            [hyperopen.views.trading-chart.runtime-state :as chart-runtime]
            [hyperopen.views.trading-chart.test-support.fake-dom :as fake-dom]
            [hyperopen.views.trading-chart.utils.chart-interop :as ci]))

(defn- fake-pane
  [stretch]
  (let [stretch* (atom stretch)
        canvas #js {}
        element #js {:querySelector (fn [_] canvas)}]
    #js {:canvas canvas
         :getStretchFactor (fn [] @stretch*)
         :setStretchFactor (fn [value] (reset! stretch* value))
         :getHTMLElement (fn [] element)}))

(defn- fake-chart
  [stretches volume-pane-index]
  (let [panes (into-array (map fake-pane stretches))]
    #js {:chart #js {:panes (fn [] panes)}
         :volumePaneIndex volume-pane-index}))

(defn- panes-of
  [^js chart-obj]
  (vec (.panes ^js (.-chart chart-obj))))

(defn- stretches
  [chart-obj]
  (mapv (fn [^js pane] (/ (js/Math.round (* 1000 (.getStretchFactor pane))) 1000))
        (panes-of chart-obj)))

(defn- set-stretches!
  [chart-obj values]
  (doseq [[^js pane value] (map vector (panes-of chart-obj) values)]
    (.setStretchFactor pane value)))

(defn- with-browser
  "Runs `f` with a window, animation frames that run at once and an observer
  whose targets and callback land in the atom `f` gets."
  [f]
  (let [window (fake-dom/make-fake-element "window")
        observer* (atom {:targets [] :disconnected? false})
        globals {"window" window
                 "requestAnimationFrame" (fn [callback] (callback 0) 1)
                 "cancelAnimationFrame" (fn [_] nil)
                 "ResizeObserver" (fn [callback]
                                    (swap! observer* assoc :callback callback)
                                    #js {:observe #(swap! observer* update :targets conj %)
                                         :disconnect #(swap! observer* assoc :disconnected? true)})}
        before (into {} (map (fn [global-name] [global-name (aget js/globalThis global-name)])) (keys globals))]
    (doseq [[global-name value] globals] (aset js/globalThis global-name value))
    (try
      (f window observer*)
      (finally
        (doseq [[global-name value] before]
          (if (some? value)
            (aset js/globalThis global-name value)
            (js-delete js/globalThis global-name)))))))

(deftest price-gets-two-thirds-until-a-split-is-saved-test
  (let [node (fake-dom/make-fake-element "div")
        chart-obj (fake-chart [2 1 1] 2)]
    (pane-sizes/sync-share! node chart-obj {})
    (is (= [2 1 1] (stretches chart-obj)))
    (testing "an indicator's own area keeps its height"
      (pane-sizes/sync-share! node chart-obj {:volume-share 0.2})
      (is (= [2.4 1 0.6] (stretches chart-obj))))
    (testing "the same split is not put back over what the chart shows"
      (set-stretches! chart-obj [1 1 1])
      (pane-sizes/sync-share! node chart-obj {:volume-share 0.2})
      (is (= [1 1 1] (stretches chart-obj))))
    (testing "a reset goes back to the default"
      (pane-sizes/sync-share! node chart-obj {})
      (is (= [1.333 1 0.667] (stretches chart-obj))))
    (chart-runtime/clear-state! node)))

(deftest a-hidden-volume-area-has-no-split-test
  (let [node (fake-dom/make-fake-element "div")]
    (doseq [chart-obj [(fake-chart [2 1] nil)
                       (fake-chart [2] 1)
                       #js {:chart #js {} :volumePaneIndex 1}]]
      (pane-sizes/sync-share! node chart-obj {:volume-share 0.2})
      (chart-runtime/clear-state! node))
    (is (= [2 1] (let [chart-obj (fake-chart [2 1] nil)]
                   (pane-sizes/sync-share! node chart-obj {:volume-share 0.2})
                   (stretches chart-obj))))
    (chart-runtime/clear-state! node)))

(deftest letting-go-of-the-chart-line-saves-the-split-once-test
  (with-browser
    (fn [^js window _observer*]
      (let [^js node (fake-dom/make-fake-element "div")
            chart-obj (fake-chart [2 1] 1)
            saved* (atom [])
            context {:on-volume-share-change #(swap! saved* conj %)}
            press-and-release! (fn [move!]
                                 (.dispatchEvent node "pointerdown" #js {})
                                 (move!)
                                 (.dispatchEvent window "pointerup" #js {}))]
        (pane-sizes/start! node chart-obj context)
        (press-and-release! (fn [] nil))
        (is (= [] @saved*) "a click on the chart saves nothing")
        (press-and-release! #(set-stretches! chart-obj [2.25 0.75]))
        (is (= [0.25] @saved*))
        (pane-sizes/sync-share! node chart-obj (assoc context :volume-share 0.25))
        (is (= [2.25 0.75] (stretches chart-obj)) "the saved split comes back without moving the line")
        (press-and-release! #(set-stretches! chart-obj [0.03 2.97]))
        (is (= [0.25 0.95] @saved*) "never so far that one of the two is gone")
        (pane-sizes/stop! node)
        (is (= [nil nil] [(aget (.-listeners node) "pointerdown")
                          (aget (.-listeners window) "pointerup")]))
        (chart-runtime/clear-state! node)))))

(deftest dragging-an-indicators-line-leaves-the-split-alone-test
  (with-browser
    (fn [^js window _observer*]
      (let [^js node (fake-dom/make-fake-element "div")
            chart-obj (fake-chart [2 1 1] 2)
            saved* (atom [])
            drag-to! (fn [values]
                       (.dispatchEvent node "pointerdown" #js {})
                       (set-stretches! chart-obj values)
                       (.dispatchEvent window "pointerup" #js {}))]
        (pane-sizes/start! node chart-obj {:on-volume-share-change #(swap! saved* conj %)})
        (drag-to! [1.5 1.5 1])
        (is (= [] @saved*) "between the price and the indicator, volume keeps its height")
        (drag-to! [1.5 2 0.5])
        (is (= [0.25] @saved*) "volume's own edge does count")
        (pane-sizes/stop! node)
        (chart-runtime/clear-state! node)))))

(deftest what-is-drawn-over-the-chart-moves-when-a-height-changes-test
  (with-browser
    (fn [_window observer*]
      (let [^js node (fake-dom/make-fake-element "div")
            chart-obj (fake-chart [2 1] 1)
            repositioned* (atom [])
            heights-change! #((:callback @observer*) #js [] #js {:disconnect (fn [] (swap! observer* assoc :left? true))})]
        (set! (.-isConnected node) true)
        (with-redefs [ci/reposition-chart-overlays! #(swap! repositioned* conj %)]
          (pane-sizes/start! node chart-obj {})
          (is (= (mapv (fn [^js pane] (.-canvas pane)) (panes-of chart-obj))
                 (:targets @observer*)))
          (heights-change!)
          (is (= [chart-obj] @repositioned*))
          (testing "a chart that is off the page is no longer watched"
            (set! (.-isConnected node) false)
            (heights-change!)
            (is (= [chart-obj] @repositioned*))
            (is (true? (:left? @observer*))))
          (pane-sizes/stop! node)
          (is (true? (:disconnected? @observer*)))
          (chart-runtime/clear-state! node))))))
