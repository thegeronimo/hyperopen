(ns hyperopen.margin-rec.test-support
  "An account with two isolated positions that need a top-up, one on the base dex and
  one on the dex \"xyz\", and what the exchange tells about them later."
  (:require [hyperopen.margin-rec.batch-plan :as batch-plan]
            [hyperopen.margin-rec.state :as margin-rec-state]
            [hyperopen.test-support.exchange :as exchange]))

(def btc "BTC|default")
(def tsm "xyz:TSM|xyz")
(def btc-asset 0)
(def tsm-asset 110001)

(def master "0x1111111111111111111111111111111111111111")
(def subaccount "0x2222222222222222222222222222222222222222")

(def ^:private markets
  {"perp:BTC" {:market-type :perp :coin "BTC" :asset-id btc-asset :quote "USDC"
               :maxLeverage 10 :only-isolated? true}
   "perp:xyz:TSM" {:market-type :perp :coin "xyz:TSM" :dex "xyz" :asset-id tsm-asset
                   :quote "USDC" :maxLeverage 10 :only-isolated? true}
   "perp:abc:OIL" {:market-type :perp :coin "abc:OIL" :dex "abc" :asset-id 120002
                   :quote "USDC" :maxLeverage 10 :only-isolated? true}})

(defn- clearinghouse
  [at-ms coin {:keys [size margin]}]
  (cond-> {:withdrawable "1000"
           :assetPositions
           (if size
             [{:position {:coin coin
                          :szi (str size)
                          :entryPx "10"
                          :positionValue (str (* 10 (js/Math.abs size)))
                          :liquidationPx "9"
                          :marginUsed (str margin)
                          :maxLeverage 10
                          :leverage {:type "isolated" :value 10}}}]
             [])}
    at-ms (assoc :time at-ms)))

(defn with-account-data
  "New data from both dexes at the exchange's time `at-ms`. A position is given as
  {:size :margin}."
  [state at-ms {:keys [btc tsm]}]
  (-> state
      (assoc-in [:webdata2 :clearinghouseState] (clearinghouse at-ms "BTC" btc))
      (assoc-in [:perp-dex-clearinghouse "xyz"] (clearinghouse at-ms "xyz:TSM" tsm))))

(defn at-time
  "The same positions in data from the exchange's time `at-ms`."
  [state at-ms]
  (-> state
      (assoc-in [:webdata2 :clearinghouseState :time] at-ms)
      (assoc-in [:perp-dex-clearinghouse "xyz" :time] at-ms)))

(defn with-recommendations
  "Every position as it is now needs `additional` more margin."
  [state additional]
  (reduce (fn [state* {:keys [position-key equity] :as entry}]
            (assoc-in state* (conj margin-rec-state/recs-path position-key)
                      {:status :ok
                       :structural-sig (margin-rec-state/structural-sig entry)
                       :result {:status :ok
                                :risk-level :high
                                :p-now (if (= tsm position-key) 0.3 0.2)
                                :p-after 0.02
                                :recommended {:equity (+ equity additional)
                                              :additional additional}}}))
          state
          (margin-rec-state/isolated-positions state)))

(def positions
  {:btc {:size 100 :margin 60}
   :tsm {:size 100 :margin 40}})

(defn account-at-risk
  [at-ms]
  (-> {:wallet {:address master
                :connected? true
                :agent {:status :ready}}
       :asset-selector {:market-by-key markets}
       :trading-settings {}
       :margin-rec (margin-rec-state/default-state)
       :candles {}}
      (with-account-data at-ms positions)
      (with-recommendations 50)))

(defn select-subaccount
  [state]
  (assoc-in state [:account-context :subaccounts]
            {:selected-address subaccount
             :rows [{:sub-account-user subaccount :master master}]}))

(defn select-master
  [state]
  (assoc-in state [:account-context :subaccounts :selected-address] nil))

(defn spectate
  [state active?]
  (assoc-in state [:account-context :spectate-mode]
            {:active? active? :address "0x5555555555555555555555555555555555555555"}))

(defn recording
  "A handler that notes in `sent` which position got how much. The exchange takes every
  top-up at `now-ms` and answers at once."
  ([sent]
   (recording sent exchange/start-ms))
  ([sent now-ms]
   {:effects/api-submit-position-margin
    (fn [_ store {:keys [action] :as request}]
      (swap! store batch-plan/note-sent request now-ms)
      (swap! sent conj [(get {btc-asset btc tsm-asset tsm} (:asset action))
                        (/ (:ntli action) 1000000)])
      nil)}))
