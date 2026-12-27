(ns hyperopen.ui.pane-line-steps-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.ui.pane-line-steps :as steps]))

(deftest a-size-catches-within-8-px-test
  (is (= 280 (steps/snap 288 [280 520])))
  (is (= 289 (steps/snap 289 [280 520])))
  (is (= 520 (steps/snap 512 [280 520])))
  (is (= 400 (steps/snap 400 []))))

(deftest shift-takes-bigger-steps-test
  (is (= [10 50] (map steps/key-step [false true]))))

(deftest a-geometry-needs-every-dimension-test
  (is (true? (steps/measured? {:width 1 :height 2} [:width :height])))
  (is (false? (steps/measured? {:width 1} [:width :height])))
  (is (false? (steps/measured? {:width js/NaN} [:width])))
  (is (false? (steps/measured? nil [:width]))))

(deftest stored-text-goes-through-the-pages-own-rules-test
  (is (= {:a 1} (steps/restore #(select-keys % [:a]) "{\"a\":1,\"b\":2}")))
  (is (= {} (steps/restore identity "{oops")))
  (is (= {} (steps/restore #(throw (js/Error. (str "unusable " %))) "{}"))))
