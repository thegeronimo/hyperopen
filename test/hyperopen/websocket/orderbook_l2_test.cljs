(ns hyperopen.websocket.orderbook-l2-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.platform :as platform]
            [hyperopen.websocket.client :as ws-client]
            [hyperopen.websocket.domain.model :as model]
            [hyperopen.websocket.orderbook :as orderbook]
            [hyperopen.websocket.orderbook-l2 :as l2]))

(def ^:private captured-delta-blob
  (str "VZM7bgMxDETvwlog+JH4cZlcIZ2xVdoUQZLO8N0jN5JYLt7OaMiRHvAJN3j7eIcGf3BjD1cZZGnd"
       "GnzB7X5/wPf8xd2FkKDB7/xixxzpHZ5tYc6FCdNMC/QDsoRVqR00o3vV9kUVeVBycZZFGbuHRaF8"
       "0JBej90DEYbRyFNKex5GN41RaCxjweC0qh2LBrITVa0uymiUWsYlWZSQU3IOdLWjhj0SYTdmO3OJ"
       "HGoiqeuQfTJhT+XpvRuUXRKjd/NiHKfxiFesLVValJFNqKxDeVGZVMs2VBbkeW9GVe7AAy1olAK1"
       "H1KZm5Izse4CZzrhKIvqO5MiE1Nx7mcoUedZ0XU1+Hm9iNnGaGzX9fwH"))

(defn- prices [side]
  (mapv #(js/parseFloat (:px %)) side))

(defn- reset-orderbook-state!
  []
  (orderbook/reset-l2-decode-chain!)
  (reset! orderbook/orderbook-state {:subscriptions {}
                                     :l2-subscriptions {}
                                     :l2-sides {}
                                     :books {}}))

(deftest build-subscription-uses-the-short-coin-and-supported-grouping-keys-test
  (is (= {:type "l2" :c "BTC"} (l2/build-subscription "BTC")))
  (doseq [precision (range 2 6)]
    (is (= {:type "l2" :c "BTC" :s precision}
           (l2/build-subscription "BTC" {:nSigFigs precision}))))
  (testing "unsupported grouping is normalized away instead of sent to the provider"
    (is (= {:type "l2" :c "BTC"}
           (l2/build-subscription "BTC" {:nSigFigs 9}))))
  (testing "the fast stream remains eligible for both supported and normalized modes"
    (is (true? (l2/eligible? nil)))
    (is (true? (l2/eligible? {:nSigFigs 3})))
    (is (true? (l2/eligible? {:nSigFigs 9})))))

(deftest frame-discrimination-test
  (let [snapshot-frame {:s {:coin "BTC" :time 1 :levels [[] []]}}
        delta-frame {:c "abc"}]
    (is (some? (l2/snapshot-payload snapshot-frame)))
    (is (nil? (l2/delta-blob snapshot-frame)))
    (is (nil? (l2/snapshot-payload delta-frame)))
    (is (= "abc" (l2/delta-blob delta-frame)))
    (testing "an empty blob is not a delta"
      (is (nil? (l2/delta-blob {:c ""}))))))

(deftest snapshot-sides-sorts-bids-descending-and-asks-ascending-test
  (let [[bids asks] (l2/snapshot-sides
                     {:coin "BTC"
                      :time 1
                      :levels [[{:px "98" :sz "1"} {:px "100" :sz "2"} {:px "99" :sz "3"}]
                               [{:px "103" :sz "1"} {:px "101" :sz "2"} {:px "102" :sz "3"}]]})]
    (is (= [100 99 98] (prices bids)))
    (is (= [101 102 103] (prices asks)))
    (testing "level maps are passed through unchanged for the existing book builder"
      (is (= {:px "100" :sz "2"} (first bids))))))

(deftest parse-delta-normalizes-short-keys-test
  (let [delta (l2/parse-delta
               (js/JSON.stringify
                (clj->js {"c" "BTC"
                          "t" 1787325069646
                          "l" [[{"p" "100" "s" "1"}] [{"p" "101" "s" "2"}]]
                          "r" [[3] [4 5]]})))]
    (is (= "BTC" (:coin delta)))
    (is (= 1787325069646 (:time delta)))
    (is (= [[{:px "100" :sz "1"}] [{:px "101" :sz "2"}]] (:upserts delta)))
    (is (= [[3] [4 5]] (:removals delta))))
  (testing "a delta with neither upserts nor removals still parses to empty sides"
    (let [delta (l2/parse-delta (js/JSON.stringify (clj->js {"c" "BTC" "t" 1})))]
      (is (= [[] []] (:upserts delta)))
      (is (= [[] []] (:removals delta)))))
  (testing "non-delta text yields nil rather than throwing"
    (is (nil? (l2/parse-delta nil)))
    (is (nil? (l2/parse-delta "")))))

(deftest apply-delta-upserts-by-price-test
  (let [sides [[{:px "100" :sz "1"} {:px "99" :sz "2"}]
               [{:px "101" :sz "1"}]]]
    (testing "an existing price is updated in place"
      (let [[bids _] (l2/apply-delta sides {:upserts [[{:px "99" :sz "7"}] []]
                                            :removals [[] []]})]
        (is (= [100 99] (prices bids)))
        (is (= "7" (:sz (second bids))))))
    (testing "an unseen price is inserted and the side re-sorted"
      (let [[bids _] (l2/apply-delta sides {:upserts [[{:px "99.5" :sz "3"}] []]
                                            :removals [[] []]})]
        (is (= [100 99.5 99] (prices bids)))))
    (testing "an upsert drops the stale order count rather than reporting a wrong one"
      (let [[bids _] (l2/apply-delta [[{:px "100" :sz "1" :n 4}] []]
                                     {:upserts [[{:px "100" :sz "9"}] []]
                                      :removals [[] []]})]
        (is (= {:px "100" :sz "9"} (first bids)))))))

(deftest apply-delta-removes-by-index-test
  (let [sides [[{:px "100" :sz "1"} {:px "99" :sz "2"} {:px "98" :sz "3"}]
               [{:px "101" :sz "1"} {:px "102" :sz "2"}]]
        [bids asks] (l2/apply-delta sides {:upserts [[] []]
                                           :removals [[1] [0]]})]
    (is (= [100 98] (prices bids)))
    (is (= [102] (prices asks)))))

(deftest apply-delta-removes-before-upserting-test
  (let [sides [[{:px "100" :sz "1"} {:px "99" :sz "2"} {:px "98" :sz "3"}] []]
        [bids _] (l2/apply-delta sides {:upserts [[{:px "101" :sz "5"}] []]
                                        :removals [[1] []]})]
    (is (= [101 100 98] (prices bids)))
    (is (not= [101 99 98] (prices bids)))))

(deftest apply-delta-handles-multiple-removals-on-one-side-test
  (let [sides [[] [{:px "101" :sz "1"} {:px "102" :sz "2"} {:px "103" :sz "3"} {:px "104" :sz "4"}]]
        [_ asks] (l2/apply-delta sides {:upserts [[] []]
                                        :removals [[] [0 2]]})]
    (is (= [102 104] (prices asks)))))

(deftest uncompressed-delta-frame-applies-on-top-of-seeded-sides-test
  (reset-orderbook-state!)
  (async done
    (let [handler (orderbook/create-l2-data-handler nil)]
      (handler {:channel "l2"
                :data {:s {:coin "BTC"
                           :time 10
                           :levels [[{:px "100" :sz "1"} {:px "99" :sz "2"}]
                                    [{:px "101" :sz "4"}]]}}})
      (handler {:channel "l2"
                :data {:u {:c "BTC"
                           :t 20
                           :l [[{:p "98" :s "5"}] []]
                           :r [[1] []]}}})
      (js/setTimeout
       (fn []
         (try
           (is (= [[{:px "100" :sz "1"} {:px "98" :sz "5"}]
                   [{:px "101" :sz "4"}]]
                  (get-in @orderbook/orderbook-state [:l2-sides "BTC"])))
           (is (= 20 (get-in @orderbook/orderbook-state [:books "BTC" :timestamp])))
           (finally
             (reset-orderbook-state!)
             (done))))
       0))))

(deftest late-delta-from-the-previous-grouping-cannot-mutate-a-new-seed-test
  (reset-orderbook-state!)
  (async done
    (let [old-delta (js/JSON.stringify
                     (clj->js {"c" "BTC" "t" 99
                                "l" [[{"p" "98" "s" "5"}] []]
                                "r" [[] []]}))
          handler (orderbook/create-l2-data-handler
                   nil
                   (fn [_] (js/Promise.resolve old-delta)))]
      (with-redefs [platform/inflate-raw-base64-supported? (constantly true)
                    ws-client/send-message! (fn [_] true)]
        (orderbook/subscribe-orderbook! "BTC" {})
        (handler {:channel "l2"
                  :data {:s {:coin "BTC"
                             :time 10
                             :levels [[{:px "100" :sz "1"}]
                                      [{:px "101" :sz "1"}]]}}})
        (handler {:channel "l2" :data {:c "old-full-precision-delta"}})
        (orderbook/subscribe-orderbook! "BTC" {:nSigFigs 3})
        (handler {:channel "l2"
                  :data {:s {:coin "BTC"
                             :time 30
                             :levels [[{:px "110" :sz "7"}]
                                      [{:px "111" :sz "8"}]]}}}))
      (js/setTimeout
       (fn []
         (try
           (is (= {:type "l2" :c "BTC" :s 3}
                  (get-in @orderbook/orderbook-state [:l2-subscriptions "BTC"])))
           (is (= [[{:px "110" :sz "7"}] [{:px "111" :sz "8"}]]
                  (get-in @orderbook/orderbook-state [:l2-sides "BTC"])))
           (is (= 30 (get-in @orderbook/orderbook-state [:books "BTC" :timestamp])))
           (finally
             (reset-orderbook-state!)
             (done))))
       0))))

(deftest late-delta-updates-indexed-sides-without-rolling-back-a-newer-book-test
  (reset-orderbook-state!)
  (async done
    (let [first-delta (js/JSON.stringify
                       (clj->js {"c" "BTC" "t" 20
                                  "l" [[{"p" "98" "s" "5"}] []]
                                  "r" [[1] []]}))
          second-delta (js/JSON.stringify
                        (clj->js {"c" "BTC" "t" 40
                                   "l" [[{"p" "97" "s" "6"}] []]
                                   "r" [[] []]}))
          l2-handler (orderbook/create-l2-data-handler
                      nil
                      (fn [blob]
                        (if (= "first" blob)
                          (js/Promise.resolve first-delta)
                          (js/Promise.resolve second-delta))))
          snapshot-handler (orderbook/create-orderbook-data-handler nil)]
      (l2-handler {:channel "l2"
                   :data {:s {:coin "BTC"
                              :time 10
                              :levels [[{:px "100" :sz "1"} {:px "99" :sz "2"}]
                                       [{:px "101" :sz "3"}]]}}})
      (l2-handler {:channel "l2" :data {:c "first"}})
      (snapshot-handler {:channel "l2Book"
                         :data {:coin "BTC"
                                :time 30
                                :levels [[{:px "105" :sz "9"}]
                                         [{:px "106" :sz "9"}]]}})
      (js/setTimeout
       (fn []
         (is (= 30 (get-in @orderbook/orderbook-state [:books "BTC" :timestamp])))
         (is (= [{:px "100" :sz "1"} {:px "98" :sz "5"}]
                (first (get-in @orderbook/orderbook-state [:l2-sides "BTC"]))))
         (l2-handler {:channel "l2" :data {:c "second"}})
         (js/setTimeout
          (fn []
            (is (= 40 (get-in @orderbook/orderbook-state [:books "BTC" :timestamp])))
            (is (= [{:px "100" :sz "1"}
                    {:px "98" :sz "5"}
                    {:px "97" :sz "6"}]
                   (:bids (get-in @orderbook/orderbook-state [:books "BTC"]))))
            (reset-orderbook-state!)
            (done))
          0))
       0))))

(deftest grouped-fast-corruption-quarantines-indexed-sides-until-a-fresh-fast-snapshot-test
  (reset-orderbook-state!)
  (async done
    (let [l2-handler (orderbook/create-l2-data-handler nil)
          snapshot-handler (orderbook/create-orderbook-data-handler nil)
          levels [[{:px "46800" :sz "1"} {:px "46700" :sz "2"}]
                  [{:px "46900" :sz "3"}]]
          corruption {:c "BTC" :t 20
                      :l [[] [{:p "46977" :s "9"}]]
                      :r [[1] []]}
          second-level-edit {:c "BTC" :t 60
                             :l [[{:p "46600" :s "4"}] []]
                             :r [[1] []]}]
      (with-redefs [platform/inflate-raw-base64-supported? (constantly true)
                    ws-client/send-message! (fn [_] true)]
        (orderbook/subscribe-orderbook! "BTC" {:nSigFigs 3})
        (l2-handler {:channel "l2" :data {:s {:coin "BTC" :time 10 :levels levels}}})
        (l2-handler {:channel "l2" :data {:u corruption}})
        (snapshot-handler {:channel "l2Book"
                           :data {:coin "BTC" :time 50 :levels levels}}))
      (js/setTimeout
       (fn []
         (try
           (is (= 50 (get-in @orderbook/orderbook-state [:books "BTC" :timestamp])))
           (is (= [46800 46700] (prices (get-in @orderbook/orderbook-state [:books "BTC" :bids]))))
           (is (nil? (get-in @orderbook/orderbook-state [:l2-sides "BTC"])))
           (l2-handler {:channel "l2" :data {:s {:coin "BTC" :time 15 :levels levels}}})
           (l2-handler {:channel "l2" :data {:u second-level-edit}})
           (js/setTimeout
            (fn []
              (try
                (is (= 50 (get-in @orderbook/orderbook-state [:books "BTC" :timestamp])))
                (is (= [46800 46700] (prices (get-in @orderbook/orderbook-state [:books "BTC" :bids]))))
                (is (nil? (get-in @orderbook/orderbook-state [:l2-sides "BTC"])))
                (l2-handler {:channel "l2" :data {:s {:coin "BTC" :time 40 :levels levels}}})
                (is (= 50 (get-in @orderbook/orderbook-state [:books "BTC" :timestamp])))
                (l2-handler {:channel "l2" :data {:u (assoc second-level-edit :t 80)}})
                (js/setTimeout
                 (fn []
                   (try
                     (is (= 80 (get-in @orderbook/orderbook-state [:books "BTC" :timestamp])))
                     (is (= [46800 46600]
                            (prices (get-in @orderbook/orderbook-state [:books "BTC" :bids]))))
                     (finally
                       (reset-orderbook-state!)
                       (done))))
                 0)
              (catch :default error
                (is false (str error))
                (reset-orderbook-state!)
                (done))))
            0)
         (catch :default error
           (is false (str error))
           (reset-orderbook-state!)
           (done))))
       0))))

(deftest grouped-snapshots-reject-off-grid-seeds-without-rejecting-full-or-fractional-prices-test
  (reset-orderbook-state!)
  (let [l2-handler (orderbook/create-l2-data-handler nil)
        snapshot-handler (orderbook/create-orderbook-data-handler nil)
        invalid [[{:px "46877" :sz "1"}] [{:px "46900" :sz "1"}]]
        fractional [[{:px "1.2300" :sz "1"}] [{:px "1.2400" :sz "1"}]]]
    (with-redefs [platform/inflate-raw-base64-supported? (constantly true)
                  ws-client/send-message! (fn [_] true)]
      (orderbook/subscribe-orderbook! "BTC" {:nSigFigs 3})
      (l2-handler {:channel "l2" :data {:s {:coin "BTC" :time 10 :levels invalid}}})
      (snapshot-handler {:channel "l2Book" :data {:coin "BTC" :time 11 :levels invalid}})
      (is (nil? (get-in @orderbook/orderbook-state [:books "BTC"])))
      (is (nil? (get-in @orderbook/orderbook-state [:l2-sides "BTC"])))
      (l2-handler {:channel "l2" :data {:s {:coin "BTC" :time 20 :levels fractional}}})
      (snapshot-handler {:channel "l2Book" :data {:coin "BTC" :time 21 :levels fractional}})
      (is (= fractional (get-in @orderbook/orderbook-state [:l2-sides "BTC"])))
      (is (= 21 (get-in @orderbook/orderbook-state [:books "BTC" :timestamp])))
      (reset-orderbook-state!)
      (orderbook/subscribe-orderbook! "BTC")
      (l2-handler {:channel "l2"
                   :data {:s {:coin "BTC" :time 30
                              :levels [[{:px "46877.1250" :sz "1"}]
                                       [{:px "46878.2500" :sz "1"}]]}}})
      (is (= "46877.1250"
             (get-in @orderbook/orderbook-state [:l2-sides "BTC" 0 0 :px]))))
    (reset-orderbook-state!)))

(deftest grouped-fast-deltas-require-a-seed-from-the-active-socket-test
  (reset-orderbook-state!)
  (async done
    (let [saved-runtime-view @ws-client/runtime-view
          handler (orderbook/create-l2-data-handler nil)
          levels [[{:px "46800" :sz "1"} {:px "46700" :sz "2"}]
                  [{:px "46900" :sz "3"}]]
          frame (fn [socket-id data]
                  (model/with-envelope-context
                   {:channel "l2" :data data}
                   {:socket-id socket-id
                    :recv-at-ms (or (get-in data [:s :time])
                                    (get-in data [:u :t]))
                    :l2-subscribe-acks {"BTC" {:socket-id socket-id
                                                  :subscription {:type "l2" :c "BTC" :s 3}}}}))]
      (try
        (with-redefs [platform/inflate-raw-base64-supported? (constantly true)
                      ws-client/send-message! (fn [_] true)]
          (orderbook/subscribe-orderbook! "BTC" {:nSigFigs 3})
          (reset! ws-client/runtime-view (assoc saved-runtime-view :active-socket-id 1))
          (handler (frame 1 {:s {:coin "BTC" :time 10 :levels levels}}))
          (reset! ws-client/runtime-view (assoc saved-runtime-view :active-socket-id 2))
          (handler (frame 2 {:u {:c "BTC" :t 20
                                 :l [[{:p "46600" :s "4"}] []]
                                 :r [[1] []]}})))
        (js/setTimeout
         (fn []
           (try
             (is (= 10 (get-in @orderbook/orderbook-state [:books "BTC" :timestamp])))
             (is (= [46800 46700]
                    (prices (get-in @orderbook/orderbook-state [:books "BTC" :bids]))))
             (handler (frame 2 {:s {:coin "BTC" :time 30 :levels levels}}))
             (handler (frame 2 {:u {:c "BTC" :t 40
                                    :l [[{:p "46600" :s "4"}] []]
                                    :r [[1] []]}}))
             (js/setTimeout
              (fn []
                (try
                  (is (= 40 (get-in @orderbook/orderbook-state [:books "BTC" :timestamp])))
                  (is (= [46800 46600]
                         (prices (get-in @orderbook/orderbook-state [:books "BTC" :bids]))))
                  (finally
                    (reset! ws-client/runtime-view saved-runtime-view)
                    (reset-orderbook-state!)
                    (done))))
              0)
           (catch :default error
             (is false (str error))
             (reset! ws-client/runtime-view saved-runtime-view)
             (reset-orderbook-state!)
             (done))))
         0)
        (catch :default error
          (is false (str error))
          (reset! ws-client/runtime-view saved-runtime-view)
          (reset-orderbook-state!)
          (done))))))

(deftest same-time-eth-delta-after-precision-four-seed-is-a-no-op-test
  (reset-orderbook-state!)
  (async done
    (let [seed-time 1797819553789
          next-time 1797819554343
          levels [(mapv #(hash-map :px (str % ".0") :sz "1") (range 1517 1497 -1))
                  (mapv #(hash-map :px (str % ".0") :sz "2") (range 1518 1538))]
          snapshot! (orderbook/create-orderbook-data-handler nil)
          l2! (orderbook/create-l2-data-handler nil)
          frame (fn [data] {:channel "l2" :data data})
          delta (fn [time bids asks removals]
                  (frame {:u {:c "ETH" :t time :l [bids asks] :r removals}}))
          recovered* (atom nil)
          later (fn [] (js/Promise. (fn [resolve _] (js/setTimeout resolve 0))))]
      (with-redefs [platform/inflate-raw-base64-supported? (constantly true)
                    ws-client/send-message! (constantly true)]
        (orderbook/subscribe-orderbook! "ETH" {:nSigFigs 3})
        (orderbook/subscribe-orderbook! "ETH" {:nSigFigs 4}))
      (snapshot! {:channel "l2Book" :data {:coin "ETH" :time seed-time :levels levels}})
      (l2! (frame {:s {:coin "ETH" :time seed-time :levels levels}}))
      (let [seeded @orderbook/orderbook-state]
        (l2! (delta seed-time
                    [{:p "1510.0" :s "9"} {:p "1480.0" :s "9"}
                     {:p "1360.0" :s "9"} {:p "1330.0" :s "9"}]
                    [{:p "1520.0" :s "9"}] [[] []]))
        (-> (later)
            (.then (fn []
                     (is (= (mapv #(str % ".0") (range 1517 1497 -1))
                            (mapv :px (first (get-in seeded [:l2-sides "ETH"])))))
                     (is (= (mapv #(str % ".0") (range 1518 1538))
                            (mapv :px (second (get-in seeded [:l2-sides "ETH"])))))
                     (is (identical? seeded @orderbook/orderbook-state)
                         "same-seed delta performs no order book state write")
                     (l2! (delta next-time [{:p "1517.0" :s "7"}] [] [[] []]))
                     (l2! (delta next-time [{:p "1516.0" :s "6"}] [] [[] []]))
                     (later)))
            (.then (fn []
                     (is (= next-time (get-in @orderbook/orderbook-state [:books "ETH" :timestamp])))
                     (is (= "7" (get-in @orderbook/orderbook-state [:l2-sides "ETH" 0 0 :sz])))
                     (is (= "6" (get-in @orderbook/orderbook-state [:l2-sides "ETH" 0 1 :sz])))
                     (l2! (frame {:s {:coin "ETH" :time next-time :levels levels}}))
                     (is (= levels (get-in @orderbook/orderbook-state [:l2-sides "ETH"])))
                     (reset! recovered* @orderbook/orderbook-state)
                     (l2! (delta next-time [] [] [[0] []]))
                     (later)))
            (.then (fn []
                     (is (= @recovered* @orderbook/orderbook-state)
                         "a removal-only delta cannot mutate its seed")
                     (reset-orderbook-state!)
                     (done)))
            (.catch (fn [error]
                      (is false (str error))
                      (reset-orderbook-state!)
                      (done))))))))

(deftest test-runtime-can-inflate-raw-deflate-test
  (is (true? (platform/inflate-raw-base64-supported?))))

(deftest captured-delta-decodes-and-parses-test
  (if-not (platform/inflate-raw-base64-supported?)
    (is true "runtime cannot inflate raw DEFLATE; decode path is exercised in the browser")
    (async done
      (-> (platform/inflate-raw-base64! captured-delta-blob)
          (.then (fn [text]
                   (let [delta (l2/parse-delta text)]
                     (is (= "BTC" (:coin delta)))
                     (is (= 1787325069646 (:time delta)))
                     (testing "both sides carry upserts and the ask side carries removals"
                       (is (= 13 (count (first (:upserts delta)))))
                       (is (= 13 (count (second (:upserts delta)))))
                       (is (= [] (first (:removals delta))))
                       (is (= [5 16] (second (:removals delta)))))
                     (testing "upsert levels use the same key shape the book builder consumes"
                       (is (= {:px "77720.0" :sz "17.95974"}
                              (first (first (:upserts delta)))))))
                   (done)))
          (.catch (fn [error]
                    (is false (str "decode failed: " error))
                    (done)))))))
