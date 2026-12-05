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

(defn- close-to? [expected actual]
  (and (number? actual) (< (js/Math.abs (- expected actual)) 1e-9)))

(deftest counterparty-liquidation-measures-the-fill-against-the-mark-test
  (let [{:keys [liquidated-user mark-px size improvement-usd notional-at-mark]}
        (liquidation-fills/counterparty-liquidation counterparty-fill viewer)]
    (is (= other-account liquidated-user))
    (is (= 54.877 mark-px))
    (is (= 21.84 size))
    (is (close-to? (* 21.84 54.877) notional-at-mark))
    (is (close-to? (* 21.84 0.056) improvement-usd) "a buy below mark is better than mark"))
  (testing "a sell above mark is better than mark"
    (is (close-to? (* 2 0.5)
                   (:improvement-usd (liquidation-fills/counterparty-liquidation
                                      (assoc counterparty-fill :side "A" :px "55.377" :sz "2")
                                      viewer)))))
  (testing "a sell below mark is worse than mark"
    (is (neg? (:improvement-usd (liquidation-fills/counterparty-liquidation
                                 (assoc counterparty-fill :side "A" :px "54.0" :sz "2")
                                 viewer))))))

(deftest counterparty-liquidation-is-nil-for-our-own-liquidation-and-plain-fills-test
  (is (nil? (liquidation-fills/counterparty-liquidation own-liquidation-fill viewer)))
  (is (nil? (liquidation-fills/counterparty-liquidation (dissoc counterparty-fill :liquidation) viewer))))

(deftest counterparty-liquidation-keeps-the-account-when-prices-are-missing-test
  (is (= {:liquidated-user other-account}
         (liquidation-fills/counterparty-liquidation
          (-> counterparty-fill (dissoc :px) (update :liquidation dissoc :markPx))
          viewer))))

(deftest summary-weights-the-mark-by-size-and-sums-the-improvement-test
  (let [a (liquidation-fills/counterparty-liquidation counterparty-fill viewer)
        b (liquidation-fills/counterparty-liquidation
           (-> counterparty-fill
               (assoc :px "58.002" :sz "21.85")
               (assoc-in [:liquidation :markPx] "58.208")
               (assoc-in [:liquidation :liquidatedUser] "0x3333333333333333333333333333333333333333"))
           viewer)
        {:keys [count liquidated-users mark-px improvement-usd improvement-pct]}
        (liquidation-fills/summarize-counterparty-liquidations [a b])
        notional (+ (* 21.84 54.877) (* 21.85 58.208))]
    (is (= 2 count))
    (is (= [other-account "0x3333333333333333333333333333333333333333"] liquidated-users))
    (is (close-to? (/ notional (+ 21.84 21.85)) mark-px))
    (is (close-to? (+ (* 21.84 0.056) (* 21.85 0.206)) improvement-usd))
    (is (close-to? (* 100 (/ improvement-usd notional)) improvement-pct)))
  (testing "one fill's percentage is its edge over its own mark"
    (is (close-to? (* 100 (/ 0.056 54.877))
                   (:improvement-pct (liquidation-fills/summarize-counterparty-liquidations
                                      [(liquidation-fills/counterparty-liquidation counterparty-fill viewer)])))))
  (is (nil? (liquidation-fills/summarize-counterparty-liquidations []))))
