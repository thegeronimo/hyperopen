(ns hyperopen.asset-selector.markets-cache-order-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [clojure.string :as str]
            [hyperopen.asset-selector.markets-cache :as markets-cache]
            [hyperopen.asset-selector.markets-cache-order :as cache-order]
            [hyperopen.utils.parse :as parse-utils]))

(def ^:private markets
  [{:key "perp:ETH" :coin "ETH" :symbol "ETH-USDC" :base "ETH" :market-type :perp
    :volume24h 1000 :mark 1900.1 :change24hPct -2 :fundingRate 0.0001 :openInterest 5}
   {:key "perp:BTC" :coin "BTC" :symbol "BTC-USDC" :base "BTC" :market-type :perp
    :volume24h "1000" :mark "95000" :change24hPct 3 :fundingRate "0.0001" :openInterest 5}
   {:key "spot:PURR/USDC" :coin "PURR/USDC" :symbol " purr/usdc " :base "PURR" :market-type :spot
    :volume24h 2000 :mark 0.21 :cache-order 4}
   {:key "spot:@107" :coin "@107" :symbol "HYPE/USDC" :base "HYPE" :market-type :spot
    :volume24h nil :mark "n/a" :cache-order "1"}
   {:key "perp:SOL" :coin "SOL" :symbol "SOL-USDC" :base "SOL" :market-type :perp
    :volume24h 1000 :mark 150 :cache-order 0}
   {:key "outcome:7" :coin "#70" :symbol "Fed — next decision" :base "Fed" :market-type :outcome
    :volume24h 0}
   {:key "perp:AAA" :coin "AAA" :symbol "ETH-USDC" :base "AAA" :market-type :perp
    :volume24h 1000}])

(defn- reference-sort-number
  [value]
  (let [num (cond
              (number? value) value
              (string? value) (js/parseFloat value)
              :else js/NaN)]
    (if (or (not (number? num)) (js/isNaN num)) 0 num)))

(defn- reference-token
  [value]
  (let [text (some-> value str str/trim)]
    (str/lower-case (if (seq text) text ""))))

(defn- reference-order
  "The cache order as computed before sort keys were precomputed: every
   comparison re-reads both markets."
  [sort-by sort-direction markets]
  (let [primary (fn [market]
                  (case sort-by
                    :name (reference-token (:symbol market))
                    :price (reference-sort-number (:mark market))
                    :change (reference-sort-number (:change24hPct market))
                    :funding (reference-sort-number (:fundingRate market))
                    :openInterest (reference-sort-number (:openInterest market))
                    (reference-sort-number (:volume24h market))))
        fallback (fn [market]
                   [(or (parse-utils/parse-int-value (:cache-order market)) js/Number.MAX_SAFE_INTEGER)
                    (reference-token (:symbol market))
                    (reference-token (:coin market))
                    (reference-token (:key market))])
        compare-markets (fn [a b]
                          (let [cmp (compare (primary a) (primary b))
                                cmp* (if (= :desc sort-direction) (- cmp) cmp)]
                            (if (zero? cmp*)
                              (compare (fallback a) (fallback b))
                              cmp*)))]
    (vec (sort (fn [a b] (neg? (compare-markets a b))) markets))))

(deftest order-keyed-markets-matches-per-comparison-order-test
  (doseq [sort-by [:volume :name :price :change :funding :openInterest :unknown]
          sort-direction [:asc :desc]]
    (testing (str sort-by " " sort-direction)
      (is (= (mapv :key (reference-order sort-by sort-direction markets))
             (mapv :key (cache-order/order-keyed-markets
                         (mapv #(cache-order/keyed-market sort-by %) markets)
                         sort-direction)))))))

(deftest order-keyed-markets-breaks-ties-by-cache-order-then-symbol-test
  (is (= ["spot:PURR/USDC" "perp:SOL" "perp:BTC" "perp:AAA" "perp:ETH" "spot:@107" "outcome:7"]
         (mapv :key (cache-order/order-keyed-markets
                     (mapv #(cache-order/keyed-market :volume %) markets)
                     :desc)))))

(deftest persist-writes-the-encoded-cache-record-across-tasks-test
  (async done
    (let [written (atom nil)
          yields (atom 0)
          state {:asset-selector {:sort-by :volume :sort-direction :desc}}]
      (-> (markets-cache/persist-asset-selector-markets-cache!
           markets
           state
           {:now-ms-fn (constantly 1234)
            :persist-indexed-db-fn (fn [record]
                                     (reset! written record)
                                     true)
            :persist-local-storage-fn (fn [_]
                                        (is false "localStorage fallback is not used")
                                        false)
            :run-opts {:yield! (fn []
                                 (swap! yields inc)
                                 (js/Promise.resolve nil))
                       :now-ms (let [clock (atom 0)]
                                 (fn [] (swap! clock inc)))
                       :budget-ms 0}})
          (.then (fn [persisted?]
                   (is (true? persisted?))
                   (is (< 10 @yields))
                   (is (= (js/JSON.stringify
                           (clj->js {:id "asset-selector-markets-cache"
                                     :version 1
                                     :saved-at-ms 1234
                                     :rows (markets-cache/build-asset-selector-markets-cache markets state)}))
                          (js/JSON.stringify (clj->js @written))))
                   (done)))
          (.catch (fn [error]
                    (is false (str "Unexpected error: " error))
                    (done)))))))

(deftest persist-writes-nothing-without-cacheable-rows-test
  (async done
    (let [written (atom [])]
      (-> (markets-cache/persist-asset-selector-markets-cache!
           [{:key "perp:BAD"}]
           {}
           {:persist-indexed-db-fn (fn [record]
                                     (swap! written conj record)
                                     true)})
          (.then (fn [persisted?]
                   (is (false? persisted?))
                   (is (= [] @written))
                   (done)))
          (.catch (fn [error]
                    (is false (str "Unexpected error: " error))
                    (done)))))))
