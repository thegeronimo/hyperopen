(ns hyperopen.strategies.infrastructure.reads-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.platform :as platform]
            [hyperopen.strategies.catalog.weekend-reversal :as weekend]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.infrastructure.info-budget :as budget]
            [hyperopen.strategies.infrastructure.reads :as reads]))

(def meta-response
  [{:universe [{:name "xyz:NVDA" :szDecimals 3 :maxLeverage 10}
               {:name "xyz:TSLA" :szDecimals 3 :maxLeverage 20}
               {:name "xyz:GOLD" :szDecimals 2 :maxLeverage 20}
               {:name "xyz:OLD" :szDecimals 2 :maxLeverage 10 :isDelisted true}]}
   [{:markPx "130"} {:markPx "360"} {:markPx "4000"} {:markPx "1"}]])

(def annotations
  [["xyz:NVDA" {:category "stocks"}]
   ["xyz:TSLA" {:category "stocks"}]
   ["xyz:GOLD" {:category "commodities"}]
   ["xyz:OLD" {:category "stocks"}]])

(defn- book [mid]
  {:coin "x" :levels [[{:px (str (- mid 0.05)) :sz "10"}] [{:px (str (+ mid 0.05)) :sz "10"}]]})

(defn- stub
  "A post-info! stub answering by request type; records `[type coin]` calls."
  [calls {:keys [annotations-response trades-fail]}]
  (fn [body _opts]
    (let [type (get body "type")
          coin (or (get body "coin") (get-in body ["req" "coin"]))]
      (swap! calls conj [type coin])
      (case type
        "metaAndAssetCtxs" (js/Promise.resolve meta-response)
        "perpConciseAnnotations" (js/Promise.resolve (or annotations-response annotations))
        "l2Book" (js/Promise.resolve (book (if (= coin "xyz:NVDA") 130 360)))
        "recentTrades" (if (contains? trades-fail coin)
                         (js/Promise.reject (js/Error. "HTTP 429"))
                         (js/Promise.resolve [{:time (- (platform/now-ms) 120000)}]))
        "candleSnapshot" (let [start (get-in body ["req" "startTime"])]
                           (js/Promise.resolve
                            (mapv (fn [i] {:t (+ start (* i 3600000)) :v "100" :c "10" :o "10" :n 5})
                                  (range 80))))
        (js/Promise.reject (js/Error. (str "unexpected " type)))))))

(def params
  {:run-id "run-1" :step-id :reference :kind :snapshot :mode :live :dex "xyz"
   :depth-window-bps 10 :acquire! budget/unbudgeted
   :universe-filter (get-in weekend/document [:universe :filter])
   :parameters (sleeves/default-parameters weekend/document)})

(deftest universe-selected-by-category-test
  (async done
    (let [calls (atom [])]
      (-> (reads/read-step! (stub calls {}) params)
          (.then (fn [{:keys [markets snapshots]}]
                   (is (= #{"xyz:NVDA" "xyz:TSLA"} (set (keys markets))) "stocks only; the delisted one is left out")
                   (is (= :stocks (get-in markets ["xyz:NVDA" :category])))
                   (is (= 130 (get-in snapshots ["xyz:NVDA" :mid])))
                   (is (<= 110000 (get-in snapshots ["xyz:NVDA" :last-trade-age-ms]) 120000) "aged against its own book read")
                   (let [types (map first @calls)
                         last-book (apply max (keep-indexed #(when (= "l2Book" %2) %1) types))
                         first-trade (apply min (keep-indexed #(when (= "recentTrades" %2) %1) types))]
                     (is (< last-book first-trade) "every book is read before any trade"))
                   (is (not-any? #(= ["l2Book" "xyz:GOLD"] %) @calls))))
          (.catch (fn [e] (is false (str e))))
          (.finally done)))))

(deftest prior-volume-test
  (async done
    (let [calls (atom [])
          from 1799442000000
          to 1799629200000]
      (-> (reads/read-step! (stub calls {}) (assoc params :prior-volume {:from-ms from :to-ms to}))
          (.then (fn [{:keys [snapshots]}]
                   (is (= 52000 (get-in snapshots ["xyz:NVDA" :prior-volume-usd]))
                       "52 hourly candles in the window at 100 contracts x 10")
                   (is (some #(= ["candleSnapshot" "xyz:TSLA"] %) @calls))))
          (.catch (fn [e] (is false (str e))))
          (.finally done)))))

(deftest failed-trades-read-is-a-read-failure-test
  (async done
    (-> (reads/read-step! (stub (atom []) {:trades-fail #{"xyz:TSLA"}}) params)
        (.then (fn [{:keys [snapshots]}]
                 (is (= 360 (get-in snapshots ["xyz:TSLA" :mid])))
                 (is (re-find #"recentTrades" (get-in snapshots ["xyz:TSLA" :error])))
                 (is (nil? (get-in snapshots ["xyz:NVDA" :error])))))
        (.catch (fn [e] (is false (str e))))
        (.finally done))))

(deftest empty-categories-reject-the-step-test
  (async done
    (-> (reads/read-step! (stub (atom []) {:annotations-response []}) params)
        (.then (fn [_] (is false "an empty category read must not yield a universe")))
        (.catch (fn [e] (is (re-find #"came back empty" (.-message e)))))
        (.finally done))))

(deftest books-only-and-fixed-coins-test
  (async done
    (let [calls (atom [])]
      (-> (reads/read-step! (stub calls {}) (-> params
                                                (dissoc :universe-filter)
                                                (assoc :coins ["xyz:NVDA"] :books-only? true)))
          (.then (fn [{:keys [markets snapshots]}]
                   (is (= ["xyz:NVDA"] (keys markets)))
                   (is (not (contains? (get snapshots "xyz:NVDA") :last-trade-age-ms)))
                   (is (= #{"metaAndAssetCtxs" "l2Book"} (set (map first @calls))) "no trades or categories read")))
          (.catch (fn [e] (is false (str e))))
          (.finally done)))))

(deftest budget-waits-for-refill-test
  (async done
    (let [clock (atom 0)
          waits (atom [])
          acquire! (budget/acquirer {:now-ms (fn [] @clock)
                                     :wait! (fn [ms]
                                              (swap! waits conj ms)
                                              (swap! clock + ms)
                                              (js/Promise.resolve nil))})]
      (-> (js/Promise.all
           (clj->js (repeatedly 11 #(acquire! (:recent-trades budget/weights)))))
          (.then (fn [_]
                   (is (= 1 (count @waits)) "ten reads fit the 200-weight burst; the eleventh waits")
                   (is (= 1500 (first @waits)) "20 weight at 800 a minute")))
          (.finally done)))))

(deftest candle-weight-test
  (is (= 21 (budget/candle-weight 3)))
  (is (= 22 (budget/candle-weight 76)))
  (is (= 96 (budget/candle-weight 4536))))
