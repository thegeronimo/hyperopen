(ns hyperopen.margin-rec.shared-collateral-test
  "Auto and batch top-ups act only on a recommendation computed for the live
   position, and never send more than the collateral balance they draw on,
   whether that balance is one dex's clearinghouse or a unified account's
   spot balance shared by several dexes."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.margin-rec.actions :as actions]
            [hyperopen.margin-rec.state :as state]))

(def ^:private now 1780000000000)

(defn- isolated
  [coin szi position-value margin-used]
  {:coin coin :szi szi :entryPx "100" :positionValue position-value
   :liquidationPx "90" :marginUsed margin-used :maxLeverage 10
   :leverage {:type "isolated" :value 10}})

(def ^:private markets
  {"perp:BTC" {:market-type :perp :coin "BTC" :asset-id 0 :quote "USDC" :maxLeverage 10}
   "perp:xyz:TSM" {:market-type :perp :coin "xyz:TSM" :dex "xyz" :asset-id 100001
                   :quote "USDC" :maxLeverage 10}
   "perp:xyz:NVDA" {:market-type :perp :coin "xyz:NVDA" :dex "xyz" :asset-id 100002
                    :quote "USDC" :maxLeverage 10}})

(defn- base-state
  [base-positions xyz-positions xyz-withdrawable]
  {:webdata2 {:clearinghouseState {:assetPositions (mapv #(hash-map :position %) base-positions)
                                   :withdrawable "800"}}
   :perp-dex-clearinghouse {"xyz" {:assetPositions (mapv #(hash-map :position %) xyz-positions)
                                   :withdrawable xyz-withdrawable}}
   :asset-selector {:market-by-key markets}
   :trading-settings {}
   :margin-rec (state/default-state)
   :candles {}})

(defn- with-rec
  [s position-key sig result]
  (assoc-in s (conj state/recs-path position-key)
            {:status :ok :structural-sig sig :result result}))

(defn- with-intent
  [s fields]
  (assoc-in s (conj state/intents-path (:position-key fields))
            (state/make-intent (account-requests/for-this-account s fields) now)))

(defn- submitted-ntlis
  [effects]
  (keep (fn [[effect-id request]]
          (when (= :effects/api-submit-position-margin effect-id)
            (get-in request [:action :ntli])))
        effects))

(deftest a-recommendation-for-the-pre-fill-position-never-resolves-an-intent-test
  (let [grown (base-state [] [(isolated "xyz:TSM" "4" "428" "36.40")] "500")
        stale-sig [200000000 1499]
        fresh-sig [400000000 3640]
        intent {:position-key "xyz:TSM|xyz" :coin "xyz:TSM" :dex "xyz"
                :size-before 2 :expected-size 4
                :target-equity nil :max-add 214 :source :trade}
        stale (-> grown
                  (with-rec "xyz:TSM|xyz" stale-sig {:recommended {:equity 26.21}})
                  (with-intent intent))]
    (testing "while the recompute for the grown position runs, the intent waits"
      (is (nil? (state/ready-recommended-equity stale "xyz:TSM|xyz")))
      (is (= [] (actions/margin-rec-process-intents stale (+ now 5000)))))
    (testing "the fresh recommendation then drives the top-up"
      (let [fresh (with-rec stale "xyz:TSM|xyz" fresh-sig {:recommended {:equity 52.42}})]
        (is (= 52.42 (state/ready-recommended-equity fresh "xyz:TSM|xyz")))
        (is (= [16020000] (submitted-ntlis (actions/margin-rec-process-intents
                                            fresh (+ now 5000)))))))
    (testing "a stale recommendation is neither a batch candidate nor counted as resolved"
      (let [high {:risk-level :high :p-now 0.2 :recommended {:equity 60 :additional 23.6}}
            s (with-rec grown "xyz:TSM|xyz" stale-sig high)]
        (is (empty? (state/batch-candidates s :balanced)))
        (is (= 1 (state/batch-computing-count s)))))))

(deftest unified-dexes-sharing-usdc-share-one-pool-test
  (let [high {:risk-level :high :p-now 0.2 :recommended {:equity 700 :additional 600}}
        s (-> (base-state [(isolated "BTC" "1" "1000" "100")]
                          [(isolated "xyz:TSM" "1" "1000" "100")]
                          "500")
              (assoc :account {:mode :unified}
                     :spot {:clearinghouse-state {:balances [{:coin "USDC" :total "1000" :hold "0"}]}})
              (with-rec "BTC|default" [100000000 10000] high)
              (with-rec "xyz:TSM|xyz" [100000000 10000] high))
        candidates (state/batch-candidates s :balanced)
        pools (state/batch-available-pools s candidates)]
    (is (= {[:spot "USDC"] 1000} pools))
    (is (= [600000000 400000000]
           (mapv #(get-in % [:request :action :ntli])
                 (:submits (actions/margin-rec-batch-plan s)))))))

(deftest one-intent-pass-drains-the-pool-it-shares-test
  (let [s (-> (base-state [] [(isolated "xyz:TSM" "2" "220" "88")
                              (isolated "xyz:NVDA" "4" "180" "72")]
                          "100")
              (with-intent {:position-key "xyz:TSM|xyz" :coin "xyz:TSM" :dex "xyz"
                            :size-before 0 :expected-size 2 :target-equity 220
                            :max-add 440 :source :optimizer})
              (with-intent {:position-key "xyz:NVDA|xyz" :coin "xyz:NVDA" :dex "xyz"
                            :size-before 0 :expected-size 4 :target-equity 180
                            :max-add 360 :source :optimizer}))
        effects (actions/margin-rec-process-intents s (+ now 5000))
        saved (nth (first effects) 2)]
    (is (= [100000000] (submitted-ntlis effects)))
    (is (= #{:submitted :skipped} (set (map :status (vals saved)))))
    (is (= [:insufficient-available]
           (keep :skip-reason (vals saved))))))
