(ns hyperopen.funding.domain.hyperunit-fee-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.funding.domain.hyperunit :as hyperunit]))

(deftest fee-value-parses-wire-number-strings-test
  (is (= 1e-7 (hyperunit/fee-value->number "1e-7")))
  (is (= 0.0005 (hyperunit/fee-value->number " 0.0005 ")))
  (is (= 12 (hyperunit/fee-value->number 12)))
  (is (nil? (hyperunit/fee-value->number "")))
  (is (nil? (hyperunit/fee-value->number "12abc")))
  (is (nil? (hyperunit/fee-value->number "Infinity")))
  (is (nil? (hyperunit/fee-value->number nil))))
