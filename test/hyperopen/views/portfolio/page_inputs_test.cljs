(ns hyperopen.views.portfolio.page-inputs-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.system :as system]
            [hyperopen.views.portfolio.page-inputs :as page-inputs]))

(def ^:private state
  (-> (system/default-store-state)
      (assoc :router {:path "/portfolio"}
             :active-asset "BTC"
             :market-observations {:active-asset-ctx {"BTC" 1}}
             :candles {"BTC" {:1h [{:t 1 :c 10}]
                              :1d [{:t 1 :c 10} {:t 2 :c 11}]}
                       "ETH" {:1h [{:t 1 :c 3}]}}
             :orderbooks {"BTC" {:bids [{:px "1"}]}
                          "#50" {:bids [{:px "0.4"}]}}
             :webdata2 {:clearinghouseState {:time 1
                                             :assetPositions [{:position {:coin "BTC" :szi "1"}}]}}
             :perp-dex-clearinghouse {"xyz" {:time 1 :assetPositions []}
                                      "flx" {:time 1 :assetPositions []}})
      (assoc-in [:active-assets :contexts] {"BTC" {:mark 1}
                                            "#50" {:mark 0.4}
                                            "side" {:mark 0.6 :info {:name "+51"}}})
      (assoc-in [:orders :open-orders] [{:oid 1 :coin "BTC"}])
      (assoc-in [:portfolio-ui :returns-benchmark-coins] ["BTC"])
      (assoc-in [:portfolio-ui :summary-time-range] :month)
      (assoc-in [:websocket :health] {:generated-at-ms 1})))

(deftest feeds-the-page-does-not-show-leave-it-unchanged-test
  (is (page-inputs/unchanged? state state))
  (doseq [[label write]
          {"a perpetual's order book" #(assoc-in % [:orderbooks "BTC" :bids 0 :px] "2")
           "another perpetual's order book" #(assoc-in % [:orderbooks "ETH"] {:bids []})
           "a perpetual's live context" #(assoc-in % [:active-assets :contexts "BTC" :mark] 2)
           "when a market was last seen" #(assoc-in % [:market-observations :active-asset-ctx "BTC"] 2)
           "the chart's open candle" #(assoc-in % [:candles "BTC" :1d 1 :c] 12)
           "candles of a coin that is no benchmark" #(assoc-in % [:candles "ETH" :1h 0 :c] 4)
           "stream health" #(assoc-in % [:websocket :health] {:generated-at-ms 2})
           "only the time of an account snapshot" #(assoc-in % [:webdata2 :clearinghouseState :time] 2)
           "only the time of a venue's account snapshot" #(assoc-in % [:perp-dex-clearinghouse "xyz" :time] 2)
           "the same orders again" #(assoc % :orders (assoc-in (:orders %) [:open-orders] [{:oid 1 :coin "BTC"}]))}]
    (testing label
      (is (not (identical? state (write state))) "the write is a new state")
      (is (page-inputs/unchanged? state (write state))))))

(deftest everything-the-page-shows-counts-as-a-change-test
  (doseq [[label write]
          {"an outcome share's book" #(assoc-in % [:orderbooks "#50" :bids 0 :px] "0.5")
           "a new outcome share's book" #(assoc-in % [:orderbooks "#60"] {:bids []})
           "an outcome share's context" #(assoc-in % [:active-assets :contexts "#50" :mark] 0.5)
           "a context that names an outcome share inside" #(assoc-in % [:active-assets :contexts "side" :mark] 0.7)
           "the benchmark's candles" #(assoc-in % [:candles "BTC" :1h 0 :c] 12)
           "another connection setting" #(assoc-in % [:websocket :migration-flags :order-fill-ws-first?] true)
           "a position" #(assoc-in % [:webdata2 :clearinghouseState :assetPositions 0 :position :szi] "2")
           "a position on another venue" #(assoc-in % [:perp-dex-clearinghouse "xyz" :assetPositions]
                                                    [{:position {:coin "xyz:TSM" :szi "1"}}])
           "a venue that went away" #(update % :perp-dex-clearinghouse dissoc "flx")
           "an order" #(update-in % [:orders :open-orders] conj {:oid 2 :coin "BTC"})
           "a benchmark" #(assoc-in % [:portfolio-ui :returns-benchmark-coins] ["ETH"])
           "a part of the state that is new" #(assoc % :new-feature {})
           "a part of the state that went away" #(dissoc % :strategies)
           "an empty part in place of another" #(-> % (dissoc :strategies) (assoc :new-feature nil))}]
    (testing label
      (is (not (page-inputs/unchanged? state (write state)))))))

(deftest every-other-part-of-the-state-counts-as-a-change-test
  (doseq [root (disj (set (keys state)) :market-observations)]
    (is (not (page-inputs/unchanged? state (assoc state root {::changed? true})))
        (str root))))

(deftest the-open-candle-counts-while-the-benchmark-line-reads-it-test
  (let [daily (assoc-in state [:portfolio-ui :summary-time-range] :two-year)
        custom (assoc-in state [:portfolio-ui :summary-custom-range]
                         {:from 1700000000000 :to 1710000000000})
        tick #(assoc-in % [:candles "BTC" :1d 1 :c] 12)]
    (is (not (page-inputs/unchanged? daily (tick daily))))
    (is (not (page-inputs/unchanged? custom (tick custom))))))

(deftest stream-health-counts-while-its-hints-are-shown-test
  (let [hinted (assoc-in state [:websocket-ui :show-surface-freshness-cues?] true)]
    (is (not (page-inputs/unchanged? hinted (assoc-in hinted [:websocket :health]
                                                      {:generated-at-ms 2}))))))
