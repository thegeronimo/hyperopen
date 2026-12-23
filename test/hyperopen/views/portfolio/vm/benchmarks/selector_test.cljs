(ns hyperopen.views.portfolio.vm.benchmarks.selector-test
  (:require [cljs.test :refer-macros [deftest is testing use-fixtures]]
            [hyperopen.views.portfolio.vm.benchmarks.selector :as selector]))

(use-fixtures :each
  (fn [f]
    (selector/reset-portfolio-vm-cache!)
    (f)
    (selector/reset-portfolio-vm-cache!)))

(deftest closed-benchmark-suggestions-keep-their-options-while-names-stay-test
  (let [build-count (atom 0)
        original-builder selector/*build-benchmark-selector-options*
        markets [{:coin "BTC" :symbol "BTC-USD" :market-type :perp :openInterest "900"}
                 {:coin "ETH" :symbol "ETH-USD" :market-type :perp :openInterest "800"}]
        model (fn [markets ui]
                (selector/returns-benchmark-selector-model
                 {:asset-selector {:markets markets}
                  :portfolio-ui (merge {:returns-benchmark-coins ["BTC"]} ui)}))
        labels (fn [model] (mapv :label (:selected-options model)))
        busier (assoc-in markets [1 :openInterest] "1200")]
    (binding [selector/*build-benchmark-selector-options* (fn [markets]
                                                            (swap! build-count inc)
                                                            (original-builder markets))]
      (is (= ["BTC-USD (PERP)"] (labels (model markets {}))))
      (is (= ["BTC-USD (PERP)"] (labels (model busier {}))))
      (is (= 1 @build-count) "open interest alone ranks nothing while closed")
      (testing "opening or searching ranks the newest list"
        (is (= ["ETH"] (map :value (:candidates (model busier {:returns-benchmark-suggestions-open? true})))))
        (is (= 2 @build-count))
        (is (= "ETH" (:top-coin (model (assoc-in busier [0 :openInterest] "5000")
                                       {:returns-benchmark-search "e"}))))
        (is (= 3 @build-count)))
      (testing "a changed name is shown while closed"
        (is (= ["XBT-USD (PERP)"] (labels (model (assoc-in busier [0 :symbol] "XBT-USD") {}))))
        (is (= ["BTC-USD (SPOT)"] (labels (model (assoc-in busier [0 :market-type] :spot) {}))))
        (is (= ["BTC-USD (XYZ PERP)"] (labels (model (assoc-in busier [0 :dex] "xyz") {})))))
      (testing "so is one market in the place of another"
        (is (= ["BTC"] (labels (model (assoc busier 0 {:coin "SOL" :symbol "SOL-USD" :market-type :perp}) {})))
            "BTC has no market left to take its name from")
        (is (= {"SOL" "SOL-USD (PERP)" "ETH" "ETH-USD (PERP)"}
               (:label-by-coin (model (assoc busier 0 {:coin "SOL" :symbol "SOL-USD" :market-type :perp}) {}))))))))
