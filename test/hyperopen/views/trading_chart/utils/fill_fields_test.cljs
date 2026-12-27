(ns hyperopen.views.trading-chart.utils.fill-fields-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.views.account-info.projections :as projections]
            [hyperopen.views.trading-chart.utils.fill-fields :as fields]))

(defn- catalog
  [& markets]
  (into {} (map (juxt :key identity)) markets))

(def ^:private hype-perp
  {:key "perp:HYPE" :coin "HYPE" :symbol "HYPE-USDC" :base "HYPE" :market-type :perp})

(defn- spot-pair
  [coin base quote-token]
  {:key (str "spot:" coin)
   :coin coin
   :symbol (str base "/" quote-token)
   :base base
   :quote quote-token
   :market-type :spot})

(deftest fills-belong-to-the-chart-of-the-same-market-kind-test
  (let [market-by-key (catalog hype-perp (spot-pair "@107" "HYPE" "USDC"))]
    (is (true? (fields/asset-fill-match? "HYPE" {:coin "HYPE"} market-by-key)))
    (is (true? (fields/asset-fill-match? "@107" {:coin "@107"} market-by-key)))
    (is (false? (fields/asset-fill-match? "HYPE" {:coin "@107"} market-by-key))
        "a spot fill is not drawn on the perpetual's chart")
    (is (false? (fields/asset-fill-match? "HYPE" {:coin "BTC"} market-by-key)))
    (is (false? (fields/asset-fill-match? "HYPE" {} market-by-key)))))

(deftest a-coin-name-follows-the-market-list-it-is-looked-up-in-test
  (let [match? (fn [market-by-key]
                 (fields/asset-fill-match? "@107" {:coin "@232"} market-by-key))
        usdc-pair (spot-pair "@107" "HYPE" "USDC")
        same-token (catalog usdc-pair (spot-pair "@232" "HYPE" "USDH"))
        other-token (catalog usdc-pair (spot-pair "@232" "PURR" "USDH"))]
    (is (false? (match? {})) "before the list loads a pair id has no token name")
    (is (true? (match? same-token)))
    (is (false? (match? other-token)))
    (is (true? (match? same-token)))
    (is (false? (match? nil)))))

(deftest each-coin-is-looked-up-once-per-market-list-test
  (let [lookups (atom [])
        resolve-coin-display projections/resolve-coin-display
        market-by-key (catalog hype-perp (spot-pair "@107" "HYPE" "USDC"))
        fills (take 2000 (cycle [{:coin "HYPE"} {:coin "@107"} {:coin "BTC"}]))
        matches (fn [market-by-key*]
                  (count (filter #(fields/asset-fill-match? "HYPE" % market-by-key*) fills)))]
    (with-redefs [projections/resolve-coin-display (fn [coin market-by-key*]
                                                     (swap! lookups conj coin)
                                                     (resolve-coin-display coin market-by-key*))]
      (testing "a chart with thousands of fills holds only a few coins"
        (is (= 667 (matches market-by-key)))
        (is (= 667 (matches market-by-key)))
        (is (= ["HYPE" "@107" "BTC"] @lookups)))
      (testing "a new list is looked up again"
        (is (= 667 (matches (assoc-in market-by-key ["perp:HYPE" :mark] 30))))
        (is (= 6 (count @lookups)))))))
