(ns hyperopen.vol-range.infrastructure.pending-reservation-scope-test
  "Pending reservations of other markets compete for a placement's balances
  only when they draw on the same balance: base by base token, USDC within
  spot or within perps (spec 3.3, match by scope)."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.platform.locks :as locks]
            [hyperopen.vol-range.application.journal-records :as jr]
            [hyperopen.vol-range.infrastructure.executor-place :as place]
            [hyperopen.vol-range.simulator :as sim]))

(def ^:private syn-spot
  {:network :hyperliquid-mainnet :account-address "0xABC" :market-type :spot :dex nil
   :spot-pair-index 1 :coin "SYN/USDC" :base-token-id "7" :quote-token-id "0"})

(def ^:private purr-spot
  (assoc syn-spot :spot-pair-index 2 :coin "PURR/USDC" :base-token-id "1"))

(def ^:private btc-perp
  {:network :hyperliquid-mainnet :account-address "0xabc" :market-type :perp :dex ""
   :coin "BTC" :base-token-id "perp:BTC"})

(defn- intent [op-id scope usdc base]
  (jr/intent-record {:operation-id op-id :scope scope :scope-key (str "k:" op-id) :plan-id "p"
                     :input-fingerprint "f" :action-digest "a" :legs []
                     :reservations {:usdc usdc :base base} :now-ms 900}))

(deftest competing-reservations-match-the-balance-they-draw-on-test
  (testing "another spot token's base does not reduce this token's base; spot USDC is shared"
    (is (= {:usdc "40" :base "0" :operation-ids ["purr"]}
           (jr/competing-reservations [(intent "purr" purr-spot "40" "130")] syn-spot))))
  (testing "the same base token counts"
    (is (= {:usdc "40" :base "130" :operation-ids ["syn"]}
           (jr/competing-reservations [(intent "syn" (assoc syn-spot :spot-pair-index 9) "40" "130")]
                                      syn-spot))))
  (testing "perp margin notional is not spot cash, and spot cash is not perp margin"
    (let [records [(intent "perp" btc-perp "2000" "0.5") (intent "purr" purr-spot "40" "130")]]
      (is (= {:usdc "40" :base "0" :operation-ids ["purr"]} (jr/competing-reservations records syn-spot)))
      (is (= {:usdc "2000" :base "0" :operation-ids ["perp"]}
             (jr/competing-reservations records (assoc btc-perp :coin "ETH" :base-token-id "perp:ETH"))))))
  (testing "an intent without market identity still counts, and the caller's own operation does not"
    (let [records [(intent "old" {:account-address "0xabc"} "10" "3") (intent "mine" syn-spot "5" "5")]]
      (is (= {:usdc "10" :base "3" :operation-ids ["old"]}
             (jr/competing-reservations records syn-spot {:exclude-operation-id "mine"})))))
  (testing "another account never counts"
    (is (= {:usdc "0" :base "0" :operation-ids []}
           (jr/competing-reservations [(intent "x" (assoc purr-spot :account-address "0xdef") "40" "130")]
                                      syn-spot)))))

(def ^:private xyz-perp
  (assoc btc-perp :dex "xyz" :coin "xyz:NVDA" :base-token-id "perp:xyz:NVDA"))

(def ^:private eth-perp
  (assoc btc-perp :coin "ETH" :base-token-id "perp:ETH" :dex nil))

(deftest perp-usdc-competes-within-a-dex-only-where-dexes-hold-their-own-usdc-test
  (let [records [(intent "xyz" xyz-perp "500" "1") (intent "btc" btc-perp "700" "0.1")]]
    (testing "standard mode: another dex's margin is another balance; the first dex is \"\" with or without a dex"
      (doseq [mode ["disabled" " disabled "]]
        (is (= {:usdc "700" :base "0" :operation-ids ["btc"]}
               (jr/competing-reservations records eth-perp {:raw-account-mode mode}))
            mode)
        (is (= {:usdc "500" :base "0" :operation-ids ["xyz"]}
               (jr/competing-reservations records (assoc xyz-perp :coin "xyz:TSLA" :base-token-id "perp:xyz:TSLA")
                                          {:raw-account-mode mode}))
            mode)))
    (testing "dexAbstraction, the undocumented default, or an unknown mode pools perp USDC across dexes"
      (doseq [mode ["dexAbstraction" "default" nil "somethingNew"]]
        (is (= {:usdc "1200" :base "0" :operation-ids ["xyz" "btc"]}
               (jr/competing-reservations records eth-perp {:raw-account-mode mode}))
            (pr-str mode))))
    (testing "the dex split never touches spot USDC"
      (is (= {:usdc "40" :base "0" :operation-ids ["purr"]}
             (jr/competing-reservations (conj records (intent "purr" purr-spot "40" "130")) syn-spot
                                        {:raw-account-mode "disabled"}))))))

(defn- capturing-competing-reservations!
  "Replace `jr/competing-reservations` with a pass-through that records each
  call's options; returns [calls-atom restore-fn]."
  []
  (let [orig jr/competing-reservations
        calls (atom [])]
    (set! jr/competing-reservations
          (fn
            ([records scope] (swap! calls conj {}) (orig records scope))
            ([records scope opts] (swap! calls conj opts) (orig records scope opts))))
    [calls #(set! jr/competing-reservations orig)]))

(defn- seed-intent! [s record]
  (swap! s update :journal assoc (:record-id record) (pr-str record)))

(defn- fail [done] (fn [e] (is false (str e (when (instance? js/Error e) (.-stack e)))) (done)))

(deftest a-pending-perp-intent-does-not-refuse-a-spot-ladder-test
  (async done
    (locks/reset-in-tab-state!)
    (let [s (sim/new-sim)]
      (seed-intent! s (intent "perp-op" btc-perp "2000" "0"))
      (sim/script! s {:kind :normal})
      (-> (place/place! (sim/deps s) {:frozen-plan (sim/frozen-plan s) :frozen-scope sim/scope})
          (.then (fn [{:keys [status errors]}]
                   (is (= :live status) (pr-str errors))
                   (is (= 1 (count (sim/order-sends s))))
                   (done)))
          (.catch (fail done))))))

(deftest a-pending-spot-intent-on-another-pair-still-holds-its-usdc-test
  (async done
    (locks/reset-in-tab-state!)
    (let [s (sim/new-sim)]
      (seed-intent! s (intent "purr-op" purr-spot "2000" "0"))
      (sim/script! s {:kind :normal})
      (-> (place/place! (sim/deps s) {:frozen-plan (sim/frozen-plan s) :frozen-scope sim/scope})
          (.then (fn [{:keys [status]}]
                   (is (= :admission-failed status))
                   (is (empty? (sim/order-sends s)))
                   (done)))
          (.catch (fail done))))))

(deftest placement-checks-pass-the-account-mode-to-the-reservation-match-test
  (async done
    (locks/reset-in-tab-state!)
    (let [s (sim/new-sim)
          [calls restore!] (capturing-competing-reservations!)]
      (swap! s assoc :live {:raw-account-mode "disabled"})
      (sim/script! s {:kind :normal})
      (-> (place/place! (sim/deps s) {:frozen-plan (sim/frozen-plan s) :frozen-scope sim/scope})
          (.then (fn [{:keys [status]}]
                   (is (= :live status))
                   (is (<= 2 (count @calls)) "admission and the final pre-send guard")
                   (is (every? #(= "disabled" (:raw-account-mode %)) @calls) (pr-str @calls))
                   (is (some :exclude-operation-id @calls) "the final guard leaves its own intent out")))
          (.catch (fn [e] (is false (str e))))
          (.finally (fn [] (restore!) (done)))))))
