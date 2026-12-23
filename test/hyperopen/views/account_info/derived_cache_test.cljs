(ns hyperopen.views.account-info.derived-cache-test
  (:require [cljs.test :refer-macros [deftest is use-fixtures]]
            [hyperopen.views.account-info.derived-cache :as derived-cache]))

(use-fixtures :each
  (fn [f]
    (derived-cache/reset-derived-cache!)
    (f)
    (derived-cache/reset-derived-cache!)))

(deftest balance-rows-compare-each-market-list-once-test
  (let [webdata2 {}
        spot-data {}
        account {}
        dex-states {}
        rows-for #(derived-cache/memoized-balance-rows webdata2 spot-data account % dex-states)
        catalog {"spot:@1" {:market-type :spot :mark 30}
                 "perp:BTC" {:market-type :perp :mark 1}}
        ticked (assoc-in catalog ["perp:BTC" :mark] 2)
        repriced (assoc-in ticked ["spot:@1" :mark] 31)
        builds (atom 0)
        comparisons (atom 0)
        same-spot-markets? derived-cache/same-spot-markets?]
    (binding [derived-cache/*build-balance-rows* (fn [& _] (swap! builds inc) [@builds])]
      (with-redefs [derived-cache/same-spot-markets? (fn [a b]
                                                       (when-not (identical? a b)
                                                         (swap! comparisons inc))
                                                       (same-spot-markets? a b))]
        (is (= [1] (rows-for catalog)))
        (is (= [1] (rows-for ticked) (rows-for ticked) (rows-for ticked)))
        (is (= 1 @comparisons) "a list already compared is recognised by identity")
        (is (= [2] (rows-for repriced)) "a new spot price still rebuilds the rows")))))
