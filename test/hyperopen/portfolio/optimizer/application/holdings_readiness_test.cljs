(ns hyperopen.portfolio.optimizer.application.holdings-readiness-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.portfolio.optimizer.application.holdings-readiness :as readiness]
            [hyperopen.portfolio.optimizer.arrived-holdings :as arrived-holdings]
            [hyperopen.startup.runtime.account-state :as account-state]
            [hyperopen.subaccounts.saved-selection :as saved-selection]))

(def ^:private wallet "0x1111111111111111111111111111111111111111")
(def ^:private other-wallet "0x2222222222222222222222222222222222222222")

(def ^:private arrived
  (arrived-holdings/with-arrived-holdings
   (merge {:wallet {:address wallet}}
          arrived-holdings/with-spot-tokens)))

(defn- without
  [parts]
  (reduce arrived-holdings/without-part arrived parts))

(def ^:private before-the-full-list
  "The startup list, or a saved one, with all the markets the account needs."
  (assoc-in arrived [:asset-selector :loaded-phase] :bootstrap))

(defn- without-market
  [state market]
  (update-in state [:asset-selector :market-by-key] dissoc market))

(defn- arrival
  [state]
  {:arrived? (readiness/arrived? state)
   :waiting? (readiness/waiting? state)})

(def ^:private there {:arrived? true :waiting? false})
(def ^:private on-the-way {:arrived? false :waiting? true})

(deftest holdings-have-arrived-once-no-part-is-missing-test
  (is (= there (arrival arrived)))
  (doseq [part arrived-holdings/awaited-parts-with-spot-tokens]
    (testing part
      (is (= on-the-way (arrival (without [part]))))))
  (is (= {:arrived? false :waiting? false} (arrival (dissoc arrived :wallet)))
      "no account has nothing on its way")
  (is (= there (arrival (assoc arrived :account-data-for wallet))))
  (is (= on-the-way (arrival (assoc arrived :account-data-for other-wallet)))
      "data of the account shown before"))

(deftest every-part-is-among-the-inputs-test
  (doseq [part arrived-holdings/awaited-parts-with-spot-tokens]
    (testing part
      (is (not= (readiness/inputs arrived) (readiness/inputs (without [part]))))))
  (is (not= (readiness/inputs arrived) (readiness/inputs (update arrived :spot dissoc :meta))))
  (is (not= (readiness/inputs arrived) (readiness/inputs (dissoc arrived :wallet))))
  (is (not= (readiness/inputs arrived)
            (readiness/inputs (assoc arrived :account-data-for other-wallet))))
  (is (not= (readiness/inputs arrived) (readiness/inputs (readiness/end-wait arrived)))))

(deftest an-account-type-that-could-not-be-read-is-still-awaited-test
  (is (= on-the-way
         (arrival (assoc-in (without [:account-type]) [:account :error] "offline")))))

(deftest an-account-about-to-be-replaced-by-its-subaccount-is-not-taken-over-test
  (let [awaited (saved-selection/note-pending arrived wallet true)]
    (is (= on-the-way (arrival awaited)))
    (is (= on-the-way (arrival (readiness/end-wait awaited))))
    (doseq [untouched? [true false]]
      (is (false? (readiness/draft-fillable? awaited untouched?))))
    (is (not= (readiness/inputs arrived) (readiness/inputs awaited)))
    (is (= there (arrival (update-in awaited [:account-context :subaccounts] merge
                                     {:selection-loaded? true :loaded-for-owner wallet}))))))

(deftest an-account-that-owns-nothing-has-arrived-as-well-test
  (is (= there
         (arrival (-> arrived
                      (assoc :webdata2 {:clearinghouseState {}}
                             :perp-dex-clearinghouse {"xyz" {}})
                      (assoc-in [:spot :clearinghouse-state] {}))))))

(deftest every-venue-has-to-answer-test
  (is (= on-the-way (arrival (assoc arrived :perp-dexs ["xyz" "flx"]))))
  (is (= there (arrival (-> arrived
                            (assoc :perp-dexs ["xyz" "flx"])
                            (assoc-in [:perp-dex-clearinghouse "flx"] {}))))))

(deftest each-holding-needs-its-price-and-name-or-the-full-market-list-test
  (is (= there (arrival before-the-full-list)))
  (doseq [[label incomplete] {"the name of a base perp" (without-market before-the-full-list "perp:BTC")
                              "the name of a venue's perp" (without-market before-the-full-list
                                                                           "perp:xyz:CRCL")
                              "the price of a spot token" (without-market before-the-full-list
                                                                          "spot:UBTC/USDC")
                              "the own price of a token named like a perp"
                              (without-market before-the-full-list "spot:PURR/USDC")
                              "the same with its own market, but no price there"
                              (update-in before-the-full-list
                                         [:asset-selector :market-by-key "spot:PURR/USDC"]
                                         dissoc :mark)
                              "a saved list without prices"
                              (update-in before-the-full-list
                                         [:asset-selector :market-by-key "spot:UBTC/USDC"]
                                         dissoc :mark)}]
    (testing label
      (is (= on-the-way (arrival incomplete)))
      (is (= there (arrival (assoc-in incomplete [:asset-selector :loaded-phase] :full)))
          "what the full list lacks will not come"))))

(deftest the-wait-can-end-without-venues-and-names-but-not-without-the-value-of-the-account-test
  (is (= there (arrival (-> (without [:venue-list :venue])
                            (assoc-in [:asset-selector :loaded-phase] :bootstrap)
                            (without-market "perp:BTC")
                            readiness/end-wait))))
  (is (= on-the-way (arrival (-> before-the-full-list
                                 (without-market "spot:PURR/USDC")
                                 readiness/end-wait)))
      "a perp of the same name does not tell what a token is worth")
  (doseq [part [:account-type :spot-balances :base-perps :market-list]]
    (testing part
      (is (= on-the-way (arrival (readiness/end-wait (without [part])))))))
  (is (= on-the-way
         (arrival (-> (without [:venue])
                      readiness/end-wait
                      account-state/reset-account-surface-state
                      arrived-holdings/with-arrived-holdings
                      (arrived-holdings/without-part :venue))))
      "the next account is waited for anew"))

(def ^:private bitcoin {:instrument-id "perp:BTC"})
(def ^:private venue-perp {:instrument-id "perp:xyz:CRCL"})
(def ^:private spot-token {:instrument-id "spot:UBTC/USDC"})

(deftest orders-need-the-value-of-the-account-and-the-positions-in-their-own-assets-test
  (doseq [universe [[] [bitcoin] [bitcoin venue-perp spot-token]]]
    (is (false? (readiness/positions-missing? arrived universe))))
  (doseq [[parts own-value? venue?] [[[:account-type] false true]
                                     [[:spot-balances] false true]
                                     [[:base-perps] false true]
                                     [[:market-list] false true]
                                     [[:venue-list] true true]
                                     [[:venue] true false]
                                     [[:venue-list :venue] true false]]
          after [identity readiness/end-wait]
          :let [state (after (without parts))]]
    (testing parts
      (is (= (not own-value?) (readiness/positions-missing? state [bitcoin spot-token])))
      (is (= (not (and own-value? venue?))
             (readiness/positions-missing? state [bitcoin venue-perp]))
          "the end of the wait does not tell what is held there")
      (is (false? (readiness/positions-missing? (dissoc state :wallet) [bitcoin venue-perp]))
          "no account, no positions")))
  (is (false? (readiness/positions-missing? (assoc arrived :perp-dexs ["xyz" "flx"]) [venue-perp]))
      "another venue still on its way")
  (is (false? (readiness/positions-missing? arrived [{:instrument-id "perp:gone:CRCL"}]))
      "nobody asks for a venue that is no longer listed"))

(deftest a-draft-with-changes-takes-the-holdings-once-the-value-of-the-account-is-known-test
  (doseq [part arrived-holdings/awaited-parts-with-spot-tokens]
    (testing part
      (is (false? (readiness/draft-fillable? (without [part]) true)))
      (is (= (contains? #{:venue-list :venue} part)
             (readiness/draft-fillable? (without [part]) false)))))
  (doseq [untouched? [true false]]
    (is (false? (readiness/draft-fillable? (without-market before-the-full-list "spot:PURR/USDC")
                                           untouched?)))
    (is (readiness/draft-fillable? arrived untouched?))
    (is (readiness/draft-fillable? {} untouched?) "no account, nothing to wait for")))
