(ns hyperopen.strategies.application.snapshots-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.strategies.application.snapshots :as snapshots]
            [hyperopen.strategies.contracts :as contracts]))

(def ^:private meta-and-ctxs
  [{:universe [{:name "xyz:NVDA" :szDecimals 3 :maxLeverage 10 :onlyIsolated true
                :growthMode "enabled" :marginMode "strictIsolated"}
               {:name "xyz:TSLA" :szDecimals 2 :maxLeverage 20 :isDelisted true}]}
   [{:dayNtlVlm "1234567.5" :openInterest "4200.25" :markPx "181.42"}
    {:dayNtlVlm "0.0" :openInterest "10" :markPx "350.1"}]])

(deftest normalize-markets-test
  (let [markets (snapshots/normalize-markets meta-and-ctxs "xyz")
        nvda (get markets "xyz:NVDA")
        tsla (get markets "xyz:TSLA")]
    (testing "every market carries exactly the contract's market fields"
      (is (= #{"xyz:NVDA" "xyz:TSLA"} (set (keys markets))))
      (is (= contracts/market-fields (set (keys nvda))))
      (is (= contracts/market-fields (set (keys tsla)))))
    (testing "an isolated-only growth-mode market"
      (is (= {:coin "xyz:NVDA" :category nil :dex "xyz" :idx 0 :sz-decimals 3 :max-leverage 10
              :only-isolated? true :delisted? false :growth-mode? true
              :day-volume 1234567.5 :open-interest 4200.25 :mark 181.42}
             nvda)))
    (testing "a cross market without growthMode reads as false flags"
      (is (= {:coin "xyz:TSLA" :category nil :dex "xyz" :idx 1 :sz-decimals 2 :max-leverage 20
              :only-isolated? false :delisted? true :growth-mode? false
              :day-volume 0 :open-interest 10 :mark 350.1}
             tsla)))
    (testing "categories from perpConciseAnnotations land on their market"
      (let [categorised (snapshots/normalize-markets meta-and-ctxs "xyz" {"xyz:NVDA" "stocks"})]
        (is (= "stocks" (get-in categorised ["xyz:NVDA" :category])))
        (is (nil? (get-in categorised ["xyz:TSLA" :category]))))))
  (testing "a bare name on a named dex gets the dex prefix; string keys read the same"
    (is (= ["xyz:AAPL"]
           (keys (snapshots/normalize-markets
                  [{"universe" [{"name" "AAPL" "szDecimals" 1 "maxLeverage" 5}]}
                   [{"dayNtlVlm" "1" "openInterest" "1" "markPx" "2"}]]
                  "xyz")))))
  (testing "a malformed response yields no markets"
    (is (= {} (snapshots/normalize-markets nil "xyz")))
    (is (= {} (snapshots/normalize-markets [{} []] "xyz")))))

(def ^:private book
  {:levels [[{:px "99.95" :sz "2" :n 1}
             {:px "99.9" :sz "3" :n 2}
             {:px "99.0" :sz "100" :n 5}]
            [{:px "100.05" :sz "1.5" :n 1}
             {:px "100.2" :sz "50" :n 3}]]})

(deftest book->snapshot-test
  (testing "mid, depth inside the window and staleness from the newest trade"
    (let [snapshot (snapshots/book->snapshot book
                                             [{:time 1000} {:time 5000} {:time 3000}]
                                             {:now-ms 65000 :depth-window-bps 10})]
      (is (= 100 (:mid snapshot)))
      (is (= 99.95 (:bid snapshot)))
      (is (= 100.05 (:ask snapshot)))
      (is (= 5 (:bid-depth-within-bps snapshot)))
      (is (= 1.5 (:ask-depth-within-bps snapshot)))
      (is (= 1.5 (:depth-within-bps snapshot)))
      (is (= 60000 (:last-trade-age-ms snapshot)))
      (is (= :live (:provenance snapshot)))))
  (testing "a wider window takes in more levels"
    (let [snapshot (snapshots/book->snapshot book [] {:now-ms 0 :depth-window-bps 100})]
      (is (= 105 (:bid-depth-within-bps snapshot)))
      (is (= 51.5 (:ask-depth-within-bps snapshot)))
      (is (= 51.5 (:depth-within-bps snapshot)))))
  (testing "no trades or a nil trades read leaves staleness nil"
    (is (nil? (:last-trade-age-ms (snapshots/book->snapshot book [] {:now-ms 1 :depth-window-bps 10}))))
    (is (nil? (:last-trade-age-ms (snapshots/book->snapshot book nil {:now-ms 1 :depth-window-bps 10})))))
  (testing "a one-sided book has no mid and no depth, without throwing"
    (let [snapshot (snapshots/book->snapshot {:levels [[{:px "99" :sz "1" :n 1}] []]}
                                             [{:time 10}]
                                             {:now-ms 20 :depth-window-bps 10})]
      (is (nil? (:mid snapshot)))
      (is (= 99 (:bid snapshot)))
      (is (nil? (:ask snapshot)))
      (is (nil? (:depth-within-bps snapshot)))
      (is (nil? (:bid-depth-within-bps snapshot)))
      (is (= 10 (:last-trade-age-ms snapshot)))))
  (testing "a nil book reads as empty"
    (is (nil? (:mid (snapshots/book->snapshot nil nil {:now-ms 0 :depth-window-bps 10}))))))

(def ^:private hour 3600000)

(def ^:private candles
  [{:t 0 :T (dec hour) :o "10.5" :c "11" :v "120.5" :n 42}
   {:t hour :T (dec (* 2 hour)) :o "11" :c "12" :v "80" :n 7}
   {:t (* 3 hour) :T (dec (* 4 hour)) :o "13" :c "13.5" :v "5" :n 1}])

(deftest candle->snapshot-test
  (testing "picks the candle whose span contains the instant"
    (is (= {:mid 11 :candle-open 11 :candle-volume 80 :candle-trades 7 :provenance :reconstructed}
           (snapshots/candle->snapshot candles (+ hour 60000))))
    (is (= 10.5 (:mid (snapshots/candle->snapshot candles 0)))))
  (testing "falls back to open plus one hour when the close time is missing"
    (is (= 9 (:mid (snapshots/candle->snapshot [{"t" 0 "o" "9" "v" "1" "n" 1}] (dec hour)))))
    (is (nil? (:mid (snapshots/candle->snapshot [{"t" 0 "o" "9"}] hour)))))
  (testing "a gap in the candles yields nil fields"
    (is (= {:mid nil :candle-open nil :candle-volume nil :candle-trades nil :provenance :reconstructed}
           (snapshots/candle->snapshot candles (+ (* 2 hour) 1)))))
  (testing "no candles yields nil fields"
    (is (nil? (:mid (snapshots/candle->snapshot nil 0))))
    (is (nil? (:mid (snapshots/candle->snapshot [] 0))))))
