(ns hyperopen.domain.trading.market-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.domain.trading.market :as market]))

(defn- spot-book-context [sz-decimals bid-px ask-px]
  {:active-asset "@999"
   :market {:coin "@999" :symbol "TINY/USDC" :market-type :spot :szDecimals sz-decimals}
   :orderbook {:bids [{:px bid-px :sz "1000000"}]
               :asks [{:px ask-px :sz "1000000"}]}})

(def ^:private blank-limit-buy
  {:type :limit :side :buy :size "1000" :price "" :tif :gtc})

(deftest low-priced-spot-mid-keeps-market-price-precision-test
  (doseq [[bid ask expected] [["0.0000014" "0.0000016" "0.0000015"]
                              ["0.0001234" "0.0001235" "0.00012345"]
                              ["0.0000003" "0.0000005" "0.0000004"]
                              ["0.00000001" "0.00000003" "0.00000002"]
                              ["71" "19929" "10000"]]]
    (let [ctx (spot-book-context 0 bid ask)]
      (is (= expected (market/mid-price-string ctx blank-limit-buy)))
      (is (= expected (market/effective-limit-price-string ctx blank-limit-buy)))
      (is (= expected (market/effective-limit-price-string
                       ctx (assoc blank-limit-buy :side :sell)))))))

(defn- units->px [units scale]
  (.toFixed (/ units (js/Math.pow 10 scale)) scale))

(deftest mid-price-string-stays-between-best-bid-and-mid-on-legal-books-test
  (let [book-gen (gen/let [sz (gen/choose 0 2)
                           scale (gen/choose 0 (- 8 sz))
                           bid-units (gen/choose 1 99998)
                           spread (gen/choose 1 (- 99999 bid-units))]
                   {:sz sz :scale scale :bid-units bid-units :ask-units (+ bid-units spread)})
        result (tc/quick-check
                1000
                (prop/for-all [{:keys [sz scale bid-units ask-units]} book-gen]
                  (let [bid-px (units->px bid-units scale)
                        ask-px (units->px ask-units scale)
                        bid (js/parseFloat bid-px)
                        ask (js/parseFloat ask-px)
                        mid (/ (+ bid ask) 2)
                        out (market/mid-price-string
                             (spot-book-context sz bid-px ask-px)
                             blank-limit-buy)
                        px (js/parseFloat out)
                        eps (* mid 1e-12)
                        mid-representable? (even? (+ bid-units ask-units))]
                    (and (string? out)
                         (<= (- bid eps) px (+ mid eps))
                         (<= px ask)
                         (or (not mid-representable?)
                             (= px (js/parseFloat (units->px (/ (+ bid-units ask-units) 2) scale)))))))
                {:seed 101})]
    (is (true? (:pass? result))
        (pr-str (get-in result [:shrunk :smallest])))))
