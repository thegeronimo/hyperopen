(ns hyperopen.strategies.infrastructure.wire-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.schema.order-request-contracts :as order-contracts]
            [hyperopen.strategies.infrastructure.wire :as wire]))

(def perp-dexs [nil {:name "xyz" :fullName "trade.xyz"} {:name "flx"}])

(deftest dex-and-asset-ids-test
  (is (= 0 (wire/dex-index perp-dexs nil)))
  (is (= 0 (wire/dex-index perp-dexs "")))
  (is (= 1 (wire/dex-index perp-dexs "xyz")))
  (is (= 2 (wire/dex-index perp-dexs "flx")))
  (is (nil? (wire/dex-index perp-dexs "nope")))
  (is (= 110003 (wire/asset-id 1 3)) "builder perp: 100000 + dex * 10000 + index")
  (is (= 3 (wire/asset-id 0 3)) "base dex: the universe index")
  (is (nil? (wire/asset-id nil 3)))
  (is (= {"xyz:A" 110000 "xyz:B" 110001}
         (wire/asset-ids 1 {"xyz:A" {:idx 0} "xyz:B" {:idx 1} "xyz:C" {}}))))

(def intents
  [{:coin "xyz:A" :side :buy :size 0.402 :limit-px 348.73 :reduce-only? false :cloid "0xaa"}
   {:coin "xyz:B" :side :sell :size 1.5 :limit-px 0.00012345 :reduce-only? true :cloid "0xbb"}])

(deftest order-action-test
  (let [action (wire/order-action {"xyz:A" 110000 "xyz:B" 110001} intents)]
    (is (= "order" (:type action)))
    (is (= "na" (:grouping action)))
    (is (= [:type :orders :grouping] (vec (keys action))))
    (let [[a b] (:orders action)]
      (is (= [:a :b :p :s :r :t :c] (vec (keys a))) "wire key order")
      (is (= {:a 110000 :b true :p "348.73" :s "0.402" :r false :t {:limit {:tif "Ioc"}} :c "0xaa"} a))
      (is (= "0.00012345" (:p b)) "no exponent notation on the wire")
      (is (true? (:r b)) "closes carry reduce-only")
      (is (every? #(order-contracts/limit-order? (dissoc % :c)) (:orders action))
          "apart from the client id, each order is a legal limit order"))
    (testing "no partial action"
      (is (nil? (wire/order-action {"xyz:A" 110000} intents)) "an unknown asset refuses the whole action")
      (is (nil? (wire/order-action {"xyz:A" 110000} [(assoc (first intents) :limit-px nil)])))
      (is (nil? (wire/order-action {"xyz:A" 110000} [(assoc (first intents) :size 0)])))
      (is (nil? (wire/order-action {} []))))))

(deftest cancel-action-test
  (is (= {:type "cancel" :cancels [{:a 110000 :o 42}]}
         (wire/cancel-action {"xyz:A" 110000} [{:coin "xyz:A" :oid "42"} {:coin "xyz:B" :oid 7} {:coin "xyz:A" :oid nil}])))
  (is (nil? (wire/cancel-action {"xyz:A" 110000} []))))
