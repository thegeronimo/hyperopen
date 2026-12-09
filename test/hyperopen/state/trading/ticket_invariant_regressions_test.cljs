(ns hyperopen.state.trading.ticket-invariant-regressions-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.domain.trading :as trading-domain]
            [hyperopen.domain.trading.market :as market]
            [hyperopen.state.trading :as trading]
            [hyperopen.trading.order-form-transitions :as transitions]))

(def ^:private btc-book-state
  {:active-asset "BTC"
   :active-market {:coin "BTC" :mark 100 :maxLeverage 40 :szDecimals 4}
   :orderbooks {"BTC" {:bids [{:px "99" :sz "10"}]
                       :asks [{:px "100" :sz "10"}]}}
   :webdata2 {:clearinghouseState {:marginSummary {:accountValue "1000"
                                                   :totalMarginUsed "0"}
                                   :assetPositions []}}})

(defn- market-form
  [side slippage]
  (cond-> (assoc (trading/default-order-form) :type :market :side side :size "1")
    (some? slippage) (assoc :slippage slippage)))

(defn- applied-slippage-pct
  [state form]
  (let [best (if (= :buy (:side form)) 100 99)
        price (js/parseFloat (:price (trading/apply-market-price state form)))]
    (* 100 (js/Math.abs (- (/ price best) 1)))))

(deftest displayed-max-slippage-is-the-bound-the-market-order-is-priced-at-test
  (doseq [[side slippage] [[:buy nil] [:sell nil] [:buy 5] [:sell 1] [:buy 0] [:buy "2.5"]]]
    (let [form (market-form side slippage)
          summary (trading/order-summary btc-book-state form)]
      (is (< (js/Math.abs (- (:slippage-max summary)
                             (applied-slippage-pct btc-book-state form)))
             1e-9)
          (str side " slippage " (pr-str slippage)))))
  (is (= trading/default-market-slippage-pct
         (:slippage-max (trading/order-summary btc-book-state (market-form :buy nil))))))

(def ^:private hype-spot-market
  {:coin "@107" :symbol "HYPE/USDC" :base "HYPE" :quote "USDC"
   :market-type :spot :dex nil :szDecimals 2})

(def ^:private hype-perp-position
  {:position {:coin "HYPE" :szi "-50" :liquidationPx "60" :entryPx "30"}})

(deftest spot-market-never-resolves-to-the-same-base-perp-position-test
  (let [state {:active-asset "@107"
               :active-market hype-spot-market
               :webdata2 {:clearinghouseState {:assetPositions [hype-perp-position]}}}]
    (is (nil? (trading/position-for-active-asset state)))
    (is (= :flat (:direction (trading/current-position-summary state))))
    (is (nil? (market/position-for-market
               {:active-asset "@107"
                :market hype-spot-market
                :clearinghouse {:assetPositions [hype-perp-position]}})))))

(deftest perp-markets-still-match-their-position-test
  (testing "the HYPE perp still finds its own position"
    (is (= "HYPE" (:coin (market/position-for-market
                          {:active-asset "HYPE"
                           :market {:coin "HYPE" :market-type :perp}
                           :clearinghouse {:assetPositions [hype-perp-position]}})))))
  (testing "an exact coin match wins over an earlier base-symbol match"
    (is (= "xyz:GOLD"
           (:coin (market/position-for-market
                   {:active-asset "xyz:GOLD"
                    :market {:coin "xyz:GOLD" :market-type :perp :dex "xyz"}
                    :clearinghouse {:assetPositions [{:position {:coin "GOLD" :szi "1"}}
                                                     {:position {:coin "xyz:GOLD" :szi "2"}}]}})))))
  (testing "a HIP-3 market still falls back to the base symbol"
    (is (= "GOLD"
           (:coin (market/position-for-market
                   {:active-asset "xyz:GOLD"
                    :market {:coin "xyz:GOLD" :market-type :perp :dex "xyz"}
                    :clearinghouse {:assetPositions [{:position {:coin "GOLD" :szi "1"}}]}}))))))

(defn- spot-state
  [{:keys [ask usdc usdc-hold base base-hold sz-decimals side order-type]
    :or {usdc-hold "0" base "0" base-hold "0" side :buy order-type :market}}]
  {:active-asset "PURR"
   :active-market {:coin "PURR" :quote "USDC" :market-type :spot
                   :maxLeverage 1 :szDecimals sz-decimals}
   :orderbooks {"PURR" {:bids [{:px ask :sz "100000000"}]
                        :asks [{:px ask :sz "100000000"}]}}
   :spot {:clearinghouse-state {:balances [{:coin "USDC" :total usdc :hold usdc-hold}
                                           {:coin "PURR" :total base :hold base-hold}]}}
   :order-form (cond-> (assoc (trading/default-order-form)
                              :side side :type order-type :entry-mode order-type)
                 (= :limit order-type) (assoc :price ask))
   :order-form-ui (assoc (trading/default-order-form-ui) :entry-mode order-type)
   :order-form-runtime (trading/default-order-form-runtime)})

(defn- slider-at-100-gate
  [opts]
  (let [state (spot-state opts)
        transition (transitions/set-order-size-percent state 100)
        state* (merge state (select-keys transition [:order-form :order-form-ui :order-form-runtime]))
        form (trading/order-form-draft state*)
        policy (trading/submit-policy state* form {:mode :view})]
    {:size (:size form)
     :codes (mapv :code (:errors policy))}))

(defn- typed-size-gate
  [opts size]
  (let [state (assoc-in (spot-state opts) [:order-form :size] size)
        form (trading/order-form-draft state)]
    (mapv :code (:errors (trading/submit-policy state form {:mode :view})))))

(deftest spot-order-at-100-percent-passes-the-affordability-gate-test
  (testing "an exact fit whose double product reads one ulp over"
    (let [result (slider-at-100-gate {:ask "0.1" :usdc "1000.3" :sz-decimals 0 :order-type :limit})]
      (is (= "10003" (:size result)))
      (is (= [] (:codes result)))))
  (testing "an exact fit whose available USDC reads one ulp under after the hold"
    (let [result (slider-at-100-gate {:ask "1" :usdc "50.3" :usdc-hold "0.2" :sz-decimals 2
                                      :order-type :limit})]
      (is (= "50.1" (:size result)))
      (is (= [] (:codes result)))))
  (testing "a 100% sell whose available base reads one ulp under after the hold"
    (let [result (slider-at-100-gate {:ask "1" :usdc "0" :base "50.3" :base-hold "0.2"
                                      :sz-decimals 2 :side :sell})]
      (is (= "50.1" (:size result)))
      (is (= [] (:codes result))))))

(deftest spot-market-buy-at-100-percent-is-affordable-at-the-price-it-is-sent-at-test
  (let [state (spot-state {:ask "10" :usdc "1000" :sz-decimals 2})
        transition (transitions/set-order-size-percent state 100)
        state* (merge state (select-keys transition [:order-form :order-form-ui :order-form-runtime]))
        form (trading/order-form-draft state*)
        sent-price (js/parseFloat (:price (trading/apply-market-price state* form)))
        size (js/parseFloat (:size form))]
    (testing "the IOC goes out at the best ask raised by the default 5% slippage"
      (is (= 10.5 sent-price)))
    (testing "the size times that price fits the USDC available"
      (is (= "95.23" (:size form)))
      (is (<= (* size sent-price) 1000)))
    (testing "and passes the ticket's own affordability gate"
      (is (= [] (mapv :code (:errors (trading/submit-policy state* form {:mode :view}))))))))

(deftest spot-order-one-lot-over-the-balance-is-still-refused-test
  (is (= [:spot/insufficient-usdc]
         (typed-size-gate {:ask "0.1" :usdc "1000.3" :sz-decimals 0} "10004")))
  (is (= [:spot/insufficient-base-balance]
         (typed-size-gate {:ask "1" :usdc "0" :base "50.3" :base-hold "0.2"
                           :sz-decimals 2 :side :sell}
                          "50.11"))))

(def ^:private twap-form
  {:type :twap :side :buy :size "1" :price "100"
   :twap {:days "0" :hours "0" :minutes "30" :randomize false}})

(deftest twap-runtime-beyond-int32-is-rejected-not-wrapped-test
  (is (= 2147483648 (trading-domain/twap-total-minutes
                     (trading-domain/split-twap-total-minutes 2147483648))))
  (is (= 4294967301 (trading-domain/twap-total-minutes
                     {:days "0" :hours "0" :minutes "4294967301"})))
  (is (= 4294968480 (trading-domain/twap-total-minutes
                     {:days "2982617" :hours "0" :minutes "0"})))
  (is (nil? (trading-domain/twap-total-minutes {:minutes "Infinity"})))
  (doseq [twap [{:days "0" :hours "0" :minutes "4294967301"}
                {:days "2982617" :hours "0" :minutes "0"}]]
    (is (some #{:twap/runtime-invalid}
              (map :code (trading-domain/validate-order-form (assoc twap-form :twap twap))))
        (pr-str twap)))
  (is (= 1505 (trading-domain/twap-total-minutes
               (trading-domain/split-twap-total-minutes 1505)))))
