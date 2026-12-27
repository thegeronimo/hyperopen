(ns hyperopen.orderbook.net-size-test
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.orderbook.net-size :as net]
            [hyperopen.orderbook.settings :as settings]
            [hyperopen.platform :as platform]
            [hyperopen.views.l2-orderbook.net-size :as view]
            [hyperopen.websocket.orderbook-policy :as policy]))

(def scope ["BTC" :full 1])

(defn- at [ms]
  {:timestamp ms
   :render {:display-bids [{:px-num 100 :sz-num (inc ms)} {:px-num 98 :sz-num 4}]
            :display-asks [{:px-num 103 :sz-num 7}]}})

(deftest windows-are-bounded-and-do-not-read-the-future
  (let [history (reduce #(net/observe %1 scope (at %2)) nil (range 0 80001 20))]
    (is (<= (count (:samples history)) 651))
    (doseq [seconds [1 5 10 20 30 60]]
      (is (= (- 80001 (* seconds 1000))
             (net/previous-size (net/reference history seconds) :bid 100))))
    (is (nil? (net/reference (net/observe history scope (at 90000)) 1)))
    (doseq [new-scope [["ETH" :full 1] ["BTC" :sf3 1] ["BTC" :full 2]]]
      (is (nil? (net/reference (net/observe history new-scope (at 80100)) 1))))
    (is (nil? (net/reference (net/observe history scope (at 3000)) 1)))))

(deftest same-price-on-the-same-side-only
  (let [base (net/snapshot (:render (at 0)))
        ui {:net-size? true :net-size-reference {:coin "BTC" :seconds 1 :mode :full :sizes base}}
        snap (policy/build-render-snapshot [{:px "101" :sz "2"} {:px "100.0" :sz "3"}]
                                           [{:px "103" :sz "5"} {:px "104" :sz "8"}]
                                           80 {:visible-branch :desktop})
        ctx (view/context ui "BTC" :full snap :quote false)
        bid (second (:desktop-bids snap))
        ask (second (:desktop-asks snap))]
    (is (= 0 (net/previous-size base :bid 99)))
    (is (nil? (net/previous-size base :bid 97)))
    (is (= 0 (net/previous-size base :ask 100)))
    (is (= 200 (:delta (view/level ctx bid))))
    (is (= -206 (:delta (view/level ctx ask))))
    (is (= -1 (:scale (view/level ctx ask))))
    (is (:reason (view/level ctx (first (:desktop-asks snap)))))
    (doseq [blank [(view/context ui "ETH" :full snap :base false)
                   (view/context ui "BTC" :sf3 snap :base false)
                   (view/context ui "BTC" :full snap :base true)]]
      (is (:reason (view/level blank bid))))))

(deftest restored-net-size-settings
  (doseq [[flag raw on? seconds] [[nil nil false 1] ["true" "20" true 20] ["no" "3" false 1]]]
    (let [store (atom {})]
      (with-redefs [platform/local-storage-get (fn [k] (get {"orderbook-net-size" flag
                                                            "orderbook-net-size-seconds" raw} k))]
        (settings/restore-orderbook-ui! store))
      (is (= on? (get-in @store [:orderbook-ui :net-size?])))
      (is (= seconds (get-in @store [:orderbook-ui :net-size-seconds]))))))
