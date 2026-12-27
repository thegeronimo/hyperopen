(ns hyperopen.views.ui.pane-line-drag-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [goog.object :as gobj]
            [hyperopen.views.ui.pane-line-drag :as pane-line-drag]
            [nexus.registry :as nxr]))

(defn- with-globals
  "Call `f` with `globals` standing in for the browser's own."
  [globals f]
  (let [originals (mapv (fn [[global-name _]]
                          [global-name (gobj/get js/globalThis global-name)])
                        globals)]
    (doseq [[global-name value] globals]
      (gobj/set js/globalThis global-name value))
    (try
      (f)
      (finally
        (doseq [[global-name value] originals]
          (if (undefined? value)
            (gobj/remove js/globalThis global-name)
            (gobj/set js/globalThis global-name value)))))))

(deftest a-box-is-reported-when-it-appears-and-when-its-size-changes-test
  (let [size* (atom nil)
        resized* (atom nil)
        reports* (atom [])
        {:keys [on-box-mount]} (pane-line-drag/handlers
                                {:box-geometry (fn [_box] (select-keys @size* [:width]))
                                 :measured (fn [geometry] [[:measured geometry]])})
        resize! (fn [width height]
                  (reset! size* {:width width :height height})
                  (@resized*)
                  (let [reports @reports*]
                    (reset! reports* [])
                    reports))]
    (with-globals
      {"window" #js {:removeEventListener (fn [& _])}
       "ResizeObserver" (fn [on-resize]
                          (let [observer #js {:observe (fn [_node])}]
                            (reset! resized* #(on-resize #js [] observer))
                            observer))
       "setTimeout" (fn [f _delay-ms] (f) nil)}
      (fn []
        (with-redefs [nxr/dispatch (fn [_store _event actions]
                                     (swap! reports* into actions))]
          (on-box-mount {:replicant/node #js {:isConnected true}})
          (is (= [[:measured {:width 1440}]] (resize! 1440 900)))
          (testing "a change that the page does not measure is not a new size"
            (is (= [] (resize! 1440 1400))))
          (is (= [[:measured {:width 1280}]] (resize! 1280 1400)))
          (testing "the same box on the page again is measured afresh"
            (on-box-mount {:replicant/node #js {:isConnected true}})
            (is (= [[:measured {:width 1280}]] (resize! 1280 1400)))))))))
