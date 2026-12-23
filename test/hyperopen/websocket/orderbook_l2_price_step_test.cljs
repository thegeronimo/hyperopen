(ns hyperopen.websocket.orderbook-l2-price-step-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.platform :as platform]
            [hyperopen.websocket.client :as ws-client]
            [hyperopen.websocket.domain.model :as model]
            [hyperopen.websocket.orderbook :as orderbook]
            [hyperopen.websocket.orderbook-l2 :as l2]))

(defn- prices [side]
  (mapv #(js/parseFloat (:px %)) side))

(defn- reset-orderbook-state!
  []
  (orderbook/reset-l2-decode-chain!)
  (reset! orderbook/orderbook-state {:subscriptions {}
                                     :l2-subscriptions {}
                                     :l2-sides {}
                                     :books {}}))

(def ^:private books-near-a-power-of-ten
  "Grouped books as the exchange sends them: one price step for the whole book,
  taken from the price it trades at, so levels past a power of ten carry one
  more digit than the grouping has figures."
  [["two figures under $100" 2 [["89" "88" "87"] ["90" "99" "100" "101"]]]
   ["two figures under $1" 2 [["0.98" "0.97"] ["0.99" "1" "1.01"]]]
   ["two figures under a cent" 2 [["0.0099" "0.0098"] ["0.01" "0.0101"]]]
   ["three figures under a cent" 3 [["0.00997" "0.00996"] ["0.01" "0.01001"]]]
   ["four figures under $1,000" 4 [["999.8" "999.7"] ["999.9" "1000" "1000.1"]]]
   ["two figures over $100, lower levels under it" 2 [["100" "90" "80"] ["110" "120"]]]
   ["a spread that straddles $1" 2 [["0.9" "0.8"] ["1.1" "1.2"]]]
   ["an integer step" 3 [["46800" "46700"] ["46900" "47000"]]]])

(deftest grouped-books-near-a-power-of-ten-are-compatible-test
  (doseq [[label figures [bids asks]] books-near-a-power-of-ten
          :let [side #(mapv (fn [px] {:px px :sz "1"}) %)]]
    (is (true? (l2/grouped-levels-compatible? figures [(side bids) (side asks)]))
        label)))

(deftest grouped-books-with-a-level-between-steps-are-incompatible-test
  (doseq [[label figures [bids asks]]
          [["best bid" 3 [["46877"] ["46900"]]]
           ["best ask" 2 [["89" "88"] ["89.4" "90"]]]
           ["a deep level" 3 [["46800" "46700"] ["46900" "46977"]]]
           ["a deep level past a power of ten" 2 [["0.98"] ["0.99" "1.005"]]]
           ["a full-precision book" 4 [["0.099251" "0.099249"] ["0.099262"]]]
           ["a price that is not a number" 2 [["89"] ["n/a"]]]
           ["a price of zero" 2 [["89" "0"] ["90"]]]]
          :let [side #(mapv (fn [px] {:px px :sz "1"}) %)]]
    (is (false? (boolean (l2/grouped-levels-compatible? figures [(side bids) (side asks)])))
        label))
  (testing "one empty side still checks the other"
    (is (true? (l2/grouped-levels-compatible? 2 [[] [{:px "90"} {:px "100"}]])))
    (is (true? (l2/grouped-levels-compatible? 2 [[] [{:px "100"} {:px "101"}]]))
        "asks from 99.5 up, rounded up to whole dollars")
    (is (not (l2/grouped-levels-compatible? 2 [[] [{:px "110"} {:px "111"}]])))
    (is (not (l2/grouped-levels-compatible? 2 [[{:px "89.5"}] []])))
    (is (true? (l2/grouped-levels-compatible? 2 [[] []]))))
  (testing "full precision is never checked"
    (is (true? (l2/grouped-levels-compatible? nil [[{:px "46877.125"}] []])))))

(defn- run-grouped-crossing!
  "Seed a two-figure book, replay one fast update, then hand the resulting state
   and the messages sent since the seed to `check`."
  [seed delta check done]
  (reset-orderbook-state!)
  (let [sent (atom [])
        handler (orderbook/create-l2-data-handler nil)
        saved-runtime-view @ws-client/runtime-view
        frame (fn [data at-ms]
                (model/with-envelope-context
                 {:channel "l2" :data data}
                 {:socket-id 1
                  :recv-at-ms at-ms
                  :l2-subscribe-acks {"GRIFFAIN" {:socket-id 1
                                                  :subscription {:type "l2" :c "GRIFFAIN" :s 2}}}}))
        original-send! ws-client/send-message!
        restore! (fn []
                   (set! ws-client/send-message! original-send!)
                   (reset! ws-client/runtime-view saved-runtime-view)
                   (reset-orderbook-state!)
                   (done))]
    (set! ws-client/send-message! (fn [message] (swap! sent conj message) true))
    (with-redefs [platform/inflate-raw-base64-supported? (constantly true)]
      (orderbook/subscribe-orderbook! "GRIFFAIN" {:nSigFigs 2}))
    (reset! ws-client/runtime-view (assoc saved-runtime-view :active-socket-id 1))
    (handler (frame {:s {:coin "GRIFFAIN" :time 10 :levels seed}} 10))
    (reset! sent [])
    (handler (frame {:u (assoc delta :c "GRIFFAIN" :t 20)} 20))
    (js/setTimeout
     (fn []
       (try
         (check (get-in @orderbook/orderbook-state [:books "GRIFFAIN"]) @sent)
         (finally (restore!))))
     0)))

(deftest grouped-fast-update-follows-the-step-down-through-a-power-of-ten-test
  (async done
    (run-grouped-crossing!
     [[{:px "0.01" :sz "4"} {:px "0.009" :sz "5"}]
      [{:px "0.011" :sz "6"} {:px "0.012" :sz "7"}]]
     {:l [[{:p "0.0099" :s "1"} {:p "0.0098" :s "2"}]
          [{:p "0.01" :s "3"} {:p "0.0101" :s "4"}]]
      :r [[0 1] [0 1]]}
     (fn [book sent]
       (is (= [0.0099 0.0098] (prices (:bids book))))
       (is (= [0.01 0.0101] (sort (prices (:asks book)))))
       (is (= 20 (:timestamp book)))
       (is (some? (get-in @orderbook/orderbook-state [:l2-sides "GRIFFAIN"])))
       (is (empty? sent) "a valid update must not spend the one recovery request"))
     done)))

(deftest grouped-fast-update-follows-the-step-up-through-a-power-of-ten-test
  (async done
    (run-grouped-crossing!
     [[{:px "0.0098" :sz "4"} {:px "0.0097" :sz "5"}]
      [{:px "0.0099" :sz "6"} {:px "0.01" :sz "7"}]]
     {:l [[{:p "0.01" :s "1"} {:p "0.009" :s "2"}]
          [{:p "0.011" :s "3"}]]
      :r [[0 1] [0 1]]}
     (fn [book sent]
       (is (= [0.01 0.009] (prices (:bids book))))
       (is (= [0.011] (prices (:asks book))))
       (is (empty? sent)))
     done)))
