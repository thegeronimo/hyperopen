(ns hyperopen.domain.liquidation-fills-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.domain.liquidation-fills :as liquidation-fills]))

(def ^:private viewer "0x1111111111111111111111111111111111111111")

(def ^:private other-account "0x2222222222222222222222222222222222222222")

(def ^:private counterparty-fill
  {:coin "HYPE"
   :px "54.821"
   :sz "21.84"
   :side "B"
   :dir "Open Long"
   :startPosition "65.54"
   :crossed false
   :liquidation {:liquidatedUser other-account
                 :markPx "54.877"
                 :method "market"}})

(def ^:private own-liquidation-fill
  {:coin "HYPE"
   :px "24.57"
   :sz "21.6"
   :side "A"
   :dir "Close Long"
   :startPosition "21.6"
   :crossed true
   :liquidation {:liquidatedUser "0x1111111111111111111111111111111111111111"
                 :markPx "24.583"
                 :method "market"}})

(deftest liquidation-payload-is-detected-on-either-side-test
  (is (true? (liquidation-fills/liquidation-fill? counterparty-fill)))
  (is (true? (liquidation-fills/liquidation-fill? own-liquidation-fill)))
  (is (false? (liquidation-fills/liquidation-fill? {:coin "HYPE"})))
  (is (false? (liquidation-fills/liquidation-fill? nil))))

(deftest another-accounts-liquidation-filling-our-order-is-not-ours-test
  (is (false? (liquidation-fills/own-liquidation-fill? counterparty-fill viewer))))

(deftest liquidation-naming-the-viewed-account-is-ours-test
  (is (true? (liquidation-fills/own-liquidation-fill? own-liquidation-fill viewer))))

(deftest account-comparison-ignores-case-and-whitespace-test
  (is (true? (liquidation-fills/own-liquidation-fill?
              (assoc-in own-liquidation-fill [:liquidation :liquidatedUser]
                        "0xAbCd00000000000000000000000000000000Ef01")
              " 0xabcd00000000000000000000000000000000ef01 "))))

(deftest without-a-viewed-account-the-taking-side-decides-test
  (testing "a maker fill is always a counterparty to a market liquidation"
    (is (false? (liquidation-fills/own-liquidation-fill? counterparty-fill nil))))
  (testing "the taking fill is the liquidated position"
    (is (true? (liquidation-fills/own-liquidation-fill? own-liquidation-fill nil)))))

(deftest payload-without-a-liquidated-user-counts-as-ours-test
  (is (true? (liquidation-fills/own-liquidation-fill?
              {:coin "HYPE" :side "A" :liquidation {:markPx "9" :method "market"}}
              viewer))))

(deftest fill-without-a-payload-is-never-a-liquidation-test
  (is (false? (liquidation-fills/own-liquidation-fill? {:coin "HYPE" :crossed true} viewer))))

(deftest own-liquidation-row-detection-test
  (let [viewer "0x1111111111111111111111111111111111111111"]
    (is (true? (liquidation-fills/own-liquidation-row?
                {:coin "BTC" :dir "Liquidated Cross Long"} viewer)))
    (is (true? (liquidation-fills/own-liquidation-row?
                {:coin "BTC" :dir "Liquidated Isolated Short"} viewer)))
    (is (true? (liquidation-fills/own-liquidation-row?
                {:coin "BTC" :dir "Close Long" :liquidation {:markPx "1"}} viewer)))
    (is (true? (liquidation-fills/own-liquidation-row?
                {:coin "BTC" :dir "Close Long" :crossed true
                 :liquidation {:liquidatedUser viewer :markPx "1"}}
                viewer)))
    (is (false? (liquidation-fills/own-liquidation-row?
                 {:coin "BTC" :dir "Open Long"} viewer)))
    (is (false? (liquidation-fills/own-liquidation-row? {:coin "BTC"} viewer)))
    (is (false? (liquidation-fills/own-liquidation-row? nil viewer)))))

(deftest another-accounts-liquidation-row-is-not-ours-test
  (is (false? (liquidation-fills/own-liquidation-row?
               {:coin "HYPE" :dir "Open Long" :side "B" :crossed false
                :liquidation {:liquidatedUser "0x2222222222222222222222222222222222222222"
                              :markPx "54.877"
                              :method "market"}}
               "0x1111111111111111111111111111111111111111"))))
