(ns hyperopen.portfolio.optimizer.application.execution-holdings-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.optimizer.application.current-portfolio :as current-portfolio]
            [hyperopen.portfolio.optimizer.application.execution-holdings :as holdings]
            [hyperopen.portfolio.optimizer.arrived-holdings :as arrived-holdings]))

(def ^:private state
  (-> arrived-holdings/with-spot-tokens
      (assoc :wallet {:address "0x1111111111111111111111111111111111111111"})
      arrived-holdings/with-arrived-holdings))

(defn- snapshot
  [state]
  (current-portfolio/current-portfolio-snapshot state))

(defn- order
  [instrument-id type quantity]
  {:row-id instrument-id :instrument-id instrument-id :instrument-type type
   :status :ready :side :buy :quantity quantity})

(def ^:private plan
  (holdings/with-held-sizes
   {:rows [(order "perp:BTC" :perp 2)
           (order "perp:xyz:CRCL" :perp 3)
           (order "perp:ETH" :perp 1)
           (order "spot:PURR/USDC" :spot 4)
           (assoc (order "perp:SOL" :perp 4) :status :blocked)]}
   (snapshot state)))

(defn- positions
  [& coins-and-sizes]
  {:assetPositions (vec (for [[coin size] (partition 2 coins-and-sizes)]
                          {:position {:coin coin :szi size :positionValue "100"}}))})

(def ^:private answers
  {:states-by-venue {"" (positions "BTC" "1") "xyz" (positions "xyz:CRCL" "1")}
   :spot-state {:balances [{:coin "PURR" :token 1 :total "10" :hold "0"}]}})

(deftest each-order-notes-the-size-it-was-worked-out-for-test
  (is (= [1 1 0 10 nil] (map :held-size (:rows plan))))
  (is (= {:rows [(order "perp:BTC" :perp 2)]}
         (holdings/with-held-sizes {:rows [(order "perp:BTC" :perp 2)]} nil))
      "nothing is noted without holdings")
  (is (= [nil 0]
         (map :held-size
              (:rows (holdings/with-held-sizes
                      {:rows [(order "perp:BTC" :perp 2) (order "perp:ETH" :perp 2)]}
                      {:exposures [{:instrument-id "perp:BTC"}]}))))
      "nor for a holding of unknown size"))

(deftest a-fill-moves-the-noted-size-test
  (let [row {:held-size 5 :side :buy}]
    (is (= 7 (holdings/after-fill row 2)))
    (is (= 3 (holdings/after-fill (assoc row :side :sell) 2)))
    (is (nil? (holdings/after-fill (dissoc row :held-size) 2)))
    (is (nil? (holdings/after-fill row nil)))))

(deftest only-what-the-orders-touch-is-read-again-test
  (is (= {:venues #{"" "xyz"} :spot? true} (holdings/needed-reads (:rows plan))))
  (is (= {:venues #{"xyz"} :spot? false} (holdings/needed-reads [(nth (:rows plan) 1)])))
  (is (= {:venues #{} :spot? true} (holdings/needed-reads [(nth (:rows plan) 3)])))
  (is (nil? (holdings/needed-reads [(order "perp:BTC" :perp 2)])) "no size was noted")
  (is (nil? (holdings/needed-reads [(nth (:rows plan) 4)])) "nothing is sent for it"))

(deftest the-fresh-answers-are-compared-asset-by-asset-test
  (let [moved (fn [answers]
                (mapv :instrument-id
                      (holdings/moved-rows (holdings/portfolio-from-answers state answers)
                                           (:rows plan))))]
    (is (= [] (moved answers)))
    (is (= ["perp:BTC"]
           (moved (assoc-in answers [:states-by-venue ""] (positions "BTC" "3")))))
    (is (= ["perp:BTC"]
           (moved (assoc-in answers [:states-by-venue ""] (positions))))
        "closed in the meantime")
    (is (= ["perp:xyz:CRCL"]
           (moved (assoc-in answers [:states-by-venue "xyz"] (positions "xyz:CRCL" "-1")))))
    (is (= ["perp:ETH"]
           (moved (assoc-in answers [:states-by-venue ""] (positions "BTC" "1" "ETH" "1"))))
        "opened in the meantime")
    (is (= ["spot:PURR/USDC"]
           (moved (assoc-in answers [:spot-state :balances 0 :total] "14"))))
    (is (= []
           (moved (assoc-in answers [:states-by-venue ""] (positions "BTC" "1.019" "SOL" "9"))))
        "one percent of an order is no fill, and SOL is not traded")
    (is (= ["perp:BTC"]
           (moved (assoc-in answers [:states-by-venue ""] (positions "BTC" "1.021")))))))

(deftest an-answer-that-lacks-a-part-proves-nothing-test
  (let [needed (holdings/needed-reads (:rows plan))
        complete? #(holdings/complete-answers? needed %)]
    (is (complete? answers))
    (is (complete? (assoc-in answers [:states-by-venue ""] (positions))) "nothing held")
    (doseq [path [[:states-by-venue ""] [:states-by-venue "xyz"] [:spot-state]]
            lacking [nil {}]]
      (is (not (complete? (assoc-in answers path lacking))) (pr-str path lacking)))
    (is (holdings/complete-answers? {:venues #{""} :spot? false}
                                    (dissoc answers :spot-state)))))

(deftest the-account-data-at-hand-holds-back-a-plan-that-is-out-of-date-test
  (let [refusal #(holdings/changed-refusal % plan)
        filled (-> state
                   (assoc-in [:webdata2 :clearinghouseState :assetPositions]
                             (:assetPositions (positions "BTC" "3"))))]
    (is (nil? (refusal state)))
    (is (= holdings/positions-changed-message (refusal filled)))
    (is (nil? (refusal (dissoc filled :wallet))) "signed out")
    (is (nil? (holdings/changed-refusal filled {:rows [(order "perp:BTC" :perp 2)]}))
        "a plan without noted sizes")
    (testing "while something is on its way that these orders depend on"
      (doseq [part [:account-type :spot-balances :base-perps :venue :market-list]]
        (is (nil? (refusal (arrived-holdings/without-part filled part))) part)))))

(deftest the-message-says-what-was-done-test
  (is (= ["Your positions changed since these orders were worked out. No orders were sent. Run the optimizer again."
          "Your positions changed since these orders were worked out. The earlier orders were cancelled and no new ones were sent. Run the optimizer again."
          "Your positions could not be checked. No orders were sent. Try again in a moment."
          "Your positions could not be checked. The earlier orders were cancelled and no new ones were sent. Try again in a moment."]
         (for [reason [:changed :unknown]
               cancelled? [false true]]
           (holdings/held-back-message reason cancelled?)))))
