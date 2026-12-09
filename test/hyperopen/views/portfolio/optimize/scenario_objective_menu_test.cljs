(ns hyperopen.views.portfolio.optimize.scenario-objective-menu-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.views.portfolio.optimize.scenario-objective-menu :as objective-menu]))

(deftest menu-may-grow-down-to-the-footer-less-a-margin-test
  (is (= 663 (objective-menu/menu-available-height 186 857))))

(deftest menu-height-rounds-down-to-whole-pixels-test
  (is (= 662 (objective-menu/menu-available-height 186.4 857.2))))

(deftest menu-keeps-a-usable-height-when-it-opens-near-the-bottom-test
  (is (= 240 (objective-menu/menu-available-height 700 857)))
  (is (= 240 (objective-menu/menu-available-height 900 857))))
