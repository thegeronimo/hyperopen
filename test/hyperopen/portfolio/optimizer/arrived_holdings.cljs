(ns hyperopen.portfolio.optimizer.arrived-holdings
  "Account data for tests: all that the optimizer waits for before it fills in
  the holdings, and the same with one part still on its way.")

(defn with-arrived-holdings
  "Adds what `state` lacks of an account that has arrived in full. The account
  itself comes from `state`."
  [state]
  (-> state
      (update :account #(merge {:mode :classic :abstraction-raw "default"} %))
      (update-in [:spot :clearinghouse-state] #(or % {:balances []}))
      (update-in [:webdata2 :clearinghouseState]
                 #(or % {:marginSummary {:accountValue "1000"}
                         :assetPositions []}))
      (update :perp-dexs #(or (not-empty %) ["xyz"]))
      (update :perp-dex-clearinghouse #(or % {"xyz" {:assetPositions []}}))
      (assoc-in [:asset-selector :loaded-phase] :full)))

(defn- perps-state
  [& coins]
  {:marginSummary {:accountValue "1000"}
   :assetPositions (mapv (fn [coin]
                           {:position {:coin coin :szi "1" :positionValue "100"}})
                         coins)})

(def with-spot-tokens
  "A perp on the base perps and one on a venue, and spot tokens. Until the full
  market list is there, UBTC has no price, and PURR only that of the perp of
  that name."
  {:webdata2 {:clearinghouseState (perps-state "BTC")}
   :perp-dex-clearinghouse {"xyz" (perps-state "xyz:CRCL")}
   :spot {:meta {:tokens [{:name "UBTC" :index 197} {:name "PURR" :index 1}]}
          :clearinghouse-state {:balances [{:coin "USDC" :token 0 :total "500" :hold "0"}
                                           {:coin "UBTC" :token 197 :total "0.01" :hold "0"}
                                           {:coin "PURR" :token 1 :total "10" :hold "0"}]}}
   :asset-selector
   {:market-by-key
    {"perp:BTC" {:key "perp:BTC" :coin "BTC" :symbol "BTC-USDC" :market-type :perp :mark 100000}
     "perp:PURR" {:key "perp:PURR" :coin "PURR" :symbol "PURR-USDC" :market-type :perp :mark 0.5}
     "perp:xyz:CRCL" {:key "perp:xyz:CRCL" :coin "xyz:CRCL" :dex "xyz" :symbol "CRCL-USDC"
                      :market-type :perp :mark 100}
     "spot:UBTC/USDC" {:key "spot:UBTC/USDC" :coin "UBTC/USDC" :symbol "UBTC/USDC"
                       :base "UBTC" :quote "USDC" :market-type :spot :mark 100000}
     "spot:PURR/USDC" {:key "spot:PURR/USDC" :coin "PURR/USDC" :symbol "PURR/USDC"
                       :base "PURR" :quote "USDC" :market-type :spot :mark 0.5}}}})

(def awaited-parts
  "What every account is waited for."
  [:account-type :spot-balances :base-perps :venue-list :venue])

(def awaited-parts-with-spot-tokens
  (conj awaited-parts :market-list))

(defn- startup-markets
  [market-by-key]
  (into {}
        (filter (fn [[_ {:keys [market-type dex]}]]
                  (and (= :perp market-type) (nil? dex))))
        market-by-key))

(defn without-part
  [state part]
  (case part
    :account-type (assoc-in state [:account :abstraction-raw] nil)
    :spot-balances (assoc-in state [:spot :clearinghouse-state] nil)
    :base-perps (assoc state :webdata2 nil)
    :venue-list (assoc state :perp-dexs [])
    :venue (assoc state :perp-dex-clearinghouse {})
    :market-list (-> state
                     (update :spot dissoc :meta)
                     (update-in [:asset-selector :market-by-key] startup-markets)
                     (assoc-in [:asset-selector :loaded-phase] :bootstrap))))

(def ^:private part-paths
  "Where a part is written, in the order the app writes it."
  {:account-type [[:account :abstraction-raw]]
   :spot-balances [[:spot :clearinghouse-state]]
   :base-perps [[:webdata2]]
   :venue-list [[:perp-dexs]]
   :venue [[:perp-dex-clearinghouse]]
   :market-list [[:spot :meta] [:asset-selector]]})

(defn arrives!
  "Writes `part` of the `arrived` account to the `store`."
  [store arrived part]
  (doseq [path (part-paths part)]
    (swap! store assoc-in path (get-in arrived path))))
