(ns hyperopen.ui.viewport-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.ui.viewport :as viewport]))

(deftest layout-size-changes-where-pages-are-built-from-other-parts-test
  (is (= [0 0 1 1 2 2 3 3]
         (map viewport/layout-size [320 640 641 1023 1024 1279 1280 2560])))
  (is (= (viewport/layout-size 1024) (viewport/layout-size nil))
      "without a window the desktop parts are built"))

(deftest on-layout-size-change-reports-only-a-change-of-size-test
  (let [resized! (atom nil)
        reports (atom 0)
        resize-to! (fn [width]
                     (hiccup/with-viewport-width width #(@resized! nil)))]
    (hiccup/with-viewport-width
      1440
      #(viewport/on-layout-size-change! (partial reset! resized!)
                                        (fn [] (swap! reports inc))))
    (resize-to! 1300)
    (is (= 0 @reports))
    (resize-to! 1000)
    (is (= 1 @reports))
    (resize-to! 1023)
    (is (= 1 @reports))
    (resize-to! 1024)
    (is (= 2 @reports))))
