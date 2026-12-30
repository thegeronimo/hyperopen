(ns hyperopen.position-risk.runtime-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.platform :as platform]
            [hyperopen.position-risk.controls :as controls]
            [hyperopen.position-risk.replay :as replay]
            [hyperopen.position-risk.replay-test :as sample]
            [hyperopen.position-risk.requests :as requests]
            [hyperopen.position-risk.runtime :as runtime]
            [hyperopen.position-risk.storage :as storage]
            [hyperopen.position-risk.volatility :as vol]
            [hyperopen.websocket.active-asset-ctx :as contexts]))

(def now (+ (* 500000 vol/hour) (* 20 60000)))
(def opened (- now (* 10 60000)))
(def alice "0x1111111111111111111111111111111111111111")
(def bob "0x2222222222222222222222222222222222222222")

(defn fill [coin]
  {:coin coin :tid (hash coin) :time opened :startPosition 0 :sz 1 :side "B" :px 100 :fee 1 :feeToken "USDC"})

(defn position [coin]
  {:position {:coin coin :szi "1" :entryPx "100" :leverage {:type "cross"} :cumFunding {:sinceOpen "1"}}})

(defn state-with-positions []
  {:wallet {:address alice}
   :websocket {:health {:transport {:state :connected}}}
   :webdata2 {:clearinghouseState {:time now :assetPositions (mapv position ["BTC" "ETH"])}}
   :active-assets {:contexts {"BTC" {:mark 105} "ETH" {:mark 105}}}
   :market-observations {:active-asset-ctx {"BTC" now "ETH" now}}
   :orders {:fills [{:tid 1}] :ledger []}
   :account-info {:selected-tab :positions :positions {:risk? true}}})

(defn stub! [{:keys [beat asked held broken replies ticks clock reminders]}]
  (let [originals [platform/set-interval! platform/now-ms requests/individual-fills! requests/candles!
                   requests/forecast! requests/funding! storage/restore! storage/record! storage/save! storage/prune!
                   storage/read-reminder storage/write-reminder! storage/claim! storage/forget!
                   platform/confirm! storage/clear! contexts/sync-owner-subscriptions!]
        ask! (fn [kind active? answer]
               (swap! asked update kind (fnil inc 0))
               (js/Promise.
                (fn [resolve reject]
                  (let [reply #(cond (contains? @broken kind) (reject (js/Error. "Offline"))
                                     (active?) (resolve (answer))
                                     :else (reject (doto (js/Error. "Skipped") (aset "inactiveRequest" true))))]
                    (if (contains? @held kind)
                      (swap! held update kind conj reply)
                      (.then (platform/yield-to-main!) reply))))))
        install! (fn [[interval current-time fills candles forecast funding restore record save prune
                       read-reminder write-reminder claim forget confirm clear subscribe]]
                   (set! platform/set-interval! interval)
                   (set! platform/now-ms current-time)
                   (set! requests/individual-fills! fills)
                   (set! requests/candles! candles)
                   (set! requests/forecast! forecast)
                   (set! requests/funding! funding)
                   (set! storage/restore! restore)
                   (set! storage/record! record)
                   (set! storage/save! save)
                   (set! storage/prune! prune)
                   (set! storage/read-reminder read-reminder)
                   (set! storage/write-reminder! write-reminder)
                   (set! storage/claim! claim)
                   (set! storage/forget! forget)
                   (set! platform/confirm! confirm)
                   (set! storage/clear! clear)
                   (set! contexts/sync-owner-subscriptions! subscribe))
        saved (fn [& _] (js/Promise.resolve nil))]
    (install! [(fn [run _] (reset! beat run) 1)
               #(deref clock)
               (fn [_ _ active?] (ask! :fills active? #(or @replies (mapv fill ["BTC" "ETH"]))))
               (fn [coin window active?] (ask! :candles active? #(sample/bars coin window active?)))
               (fn [_ coin _ active?]
                 (ask! :forecast active? #(hash-map :coin coin :origin (vol/boundary now vol/hour)
                                                    :annual 0.5 :hourly-variance 0.00001)))
               (fn [_ from through active?] (ask! :funding active? #(hash-map :from from :through through :rows [])))
               saved saved saved saved (fn [[_ address] coin] (get-in @reminders [address coin]))
               (fn [[_ address] coin value]
                 (if value (swap! reminders assoc-in [address coin] value) (swap! reminders update address dissoc coin)))
               (fn [& _] (js/Promise.resolve true)) saved (constantly true) saved
               (fn [& _] (swap! ticks inc))])
    #(install! originals)))

(defn until-quiet [{:keys [ticks asked store]}]
  (js/Promise.
   (fn [resolve reject]
     (letfn [(turn! [seen quiet turns]
               (let [current [@ticks @asked @store]
                     quiet (if (= seen current) (inc quiet) 0)]
                 (cond
                   (= quiet 10) (resolve nil)
                   (= turns 500) (reject (js/Error. "Updates never stopped"))
                   :else (js/setTimeout #(turn! current quiet (inc turns)) 2))))]
       (turn! nil 0 0)))))

(defn run-steps [done held steps]
  (let [run {:beat (atom nil) :asked (atom {}) :held (atom held) :broken (atom #{}) :replies (atom nil) :ticks (atom 0)
             :clock (atom now) :reminders (atom {}) :store (atom (state-with-positions))}
        restore! (stub! run)]
    (runtime/start! (:store run))
    (@(:beat run))
    (-> (reduce (fn [previous step] (.then (.then previous #(step run)) #(until-quiet run)))
                (until-quiet run) steps)
        (.catch (fn [error] (is (nil? error))))
        (.finally (fn [] (restore!) (done))))))

(defn analytics [{:keys [store]}] (get-in @store (conj controls/path :analytics)))
(defn detail [run] (:detail (analytics run)))
(defn figures? [run]
  (let [shown (detail run)]
    (and (= 105 (:mark shown)) (number? (:mfe shown)) (= 0.5 (:annual shown))
         (not-any? shown [:loading? :pricing? :forecasting?]))))

(defn show! [{:keys [store]} coin]
  (swap! store update-in controls/path assoc :expanded-scope (controls/scope @store) :expanded-risk coin))

(defn release! [{:keys [held]} kind]
  (let [replies (get @held kind)]
    (swap! held dissoc kind)
    (doseq [reply replies] (reply))))

(defn new-fill! [{:keys [store]} id]
  (swap! store assoc-in [:orders :fills] [{:tid id}]))

(deftest an-opened-row-fills-in-without-another-beat
  (async done
    (run-steps done {}
               [(fn [run]
                  (is (= {} (select-keys @(:asked run) [:fills :candles])))
                  (show! run "BTC"))
                (fn [run]
                  (is (figures? run))
                  (is (= {:fills 1 :candles 1 :forecast 1} @(:asked run)))
                  (show! run nil))
                (fn [run] (show! run "BTC"))
                (fn [run]
                  (is (figures? run))
                  (is (= {:fills 1 :candles 1 :forecast 1} @(:asked run))))])))

(deftest nothing-repeats-once-everything-has-answered
  (async done
    (let [settled (atom nil)
          activity (fn [{:keys [ticks asked] :as run}] [@ticks @asked (analytics run)])]
      (run-steps done {}
                 [#(show! % "BTC")
                  #(reset! settled (activity %))
                  (fn [run]
                    (is (figures? run))
                    (is (= @settled (activity run)))
                    (new-fill! run 1)
                    (@(:beat run)))
                  (fn [run]
                    (is (= 1 (:fills @(:asked run))) "the same fills arriving again are not new"))]))))

(deftest every-row-opened-after-a-beat-fills-in-without-another
  (async done
    (run-steps done {}
               [#(show! % "BTC")
                #(@(:beat %))
                #(show! % "ETH")
                (fn [run]
                  (is (= "ETH" (:coin (detail run))))
                  (is (figures? run)))])))

(defn price! [{:keys [store]} received]
  (swap! store assoc-in [:market-observations :active-asset-ctx "BTC"] received))

(defn open-during-a-price [done open!]
  (run-steps done {}
             [(fn [run] (price! run nil) (show! run "BTC"))
              #(@(:beat %))
              open!
              (fn [run]
                (is (= "ETH" (:coin (detail run))))
                (is (figures? run)))]))

(deftest opening-a-row-outranks-a-price-that-came-first
  (async done
    (open-during-a-price done (fn [run] (price! run now) (show! run "ETH")))))

(deftest opening-a-row-outranks-a-price-that-follows
  (async done
    (open-during-a-price done (fn [run] (show! run "ETH") (price! run now)))))

(defn later! [{:keys [clock store]} ms]
  (let [at (swap! clock + ms)]
    (swap! store #(-> %
                      (assoc-in [:webdata2 :clearinghouseState :time] at)
                      (assoc-in [:market-observations :active-asset-ctx] {"BTC" at "ETH" at})))))

(deftest figures-from-before-a-long-gap-are-not-shown-as-current
  (async done
    (run-steps done {}
               [#(show! % "BTC")
                (fn [run]
                  (is (figures? run))
                  (swap! (:held run) assoc :candles [])
                  (later! run (* 30 60000))
                  (@(:beat run)))
                (fn [run]
                  (is (:pricing? (detail run)))
                  (is (nil? (:mfe (detail run))))
                  (release! run :candles))
                (fn [run] (is (figures? run)))])))

(deftest reopening-a-watched-row-after-a-gap-waits-for-the-missing-prices
  (async done
    (run-steps done {}
               [#(show! % "BTC")
                (fn [run]
                  (swap! (:reminders run) assoc-in [alice "BTC"] {:trade (pr-str (:key (detail run))) :revision "1"
                                                       :deadline (+ now vol/hour)})
                  (later! run 31000)
                  (@(:beat run)))
                (fn [run]
                  (show! run nil)
                  (@(:beat run)))
                (fn [run]
                  (later! run (* 3 60000))
                  (@(:beat run)))
                (fn [run]
                  (is (number? (get-in (analytics run) [:rows "BTC" :observed :mfe])))
                  (swap! (:held run) assoc :candles [])
                  (show! run "BTC"))
                (fn [run]
                  (is (:pricing? (detail run)))
                  (is (nil? (:mfe (detail run))))
                  (release! run :candles))
                (fn [run] (is (figures? run)))])))

(deftest figures-stay-during-a-short-top-up
  (async done
    (run-steps done {}
               [#(show! % "BTC")
                (fn [run]
                  (swap! (:held run) assoc :candles [])
                  (later! run 61000)
                  (@(:beat run)))
                (fn [run]
                  (is (seq (:candles @(:held run))))
                  (is (figures? run)))])))

(deftest a-skipped-request-is-repeated-on-the-next-beat
  (async done
    (run-steps done {:fills []}
               [#(show! % "BTC")
                (fn [{:keys [store] :as run}]
                  (swap! store assoc-in [:webdata2 :clearinghouseState :assetPositions 1 :position :szi] "2")
                  (@(:beat run)))
                #(release! % :fills)
                (fn [run]
                  (is (:loading? (detail run)))
                  (is (= 1 (:fills @(:asked run))))
                  (@(:beat run)))
                (fn [run]
                  (is (= 2 (:fills @(:asked run))))
                  (is (figures? run)))])))

(deftest late-forecasts-and-funding-appear-on-arrival
  (async done
    (run-steps done {:forecast [] :funding []}
               [(fn [{:keys [store] :as run}]
                  (swap! store update-in [:webdata2 :clearinghouseState :assetPositions 0 :position] dissoc :cumFunding)
                  (show! run "BTC"))
                (fn [run]
                  (is (number? (:mfe (detail run))))
                  (is (:forecasting? (detail run)))
                  (is (nil? (:net (detail run))))
                  (release! run :forecast))
                (fn [run]
                  (is (figures? run))
                  (is (nil? (:net (detail run))))
                  (release! run :funding))
                (fn [run] (is (= 4 (:net (detail run)))))])))

(deftest new-fills-are-requested-once-per-beat
  (async done
    (let [fills #(:fills @(:asked %))]
      (run-steps done {}
                 [#(show! % "BTC")
                  (fn [run]
                    (is (= 1 (fills run)))
                    (new-fill! run 2)
                    (show! run "ETH"))
                  (fn [run] (new-fill! run 3) (show! run "BTC"))
                  (fn [run]
                    (is (= 1 (fills run)))
                    (@(:beat run)))
                  (fn [run]
                    (is (= 2 (fills run)))
                    (is (figures? run)))]))))

(deftest answers-during-a-trade-change-leave-the-old-trade-alone
  (async done
    (let [before (atom nil)]
      (run-steps done {:candles []}
                 [#(show! % "BTC")
                  (fn [run]
                    (is (:pricing? (detail run)))
                    (reset! before (analytics run))
                    (new-fill! run 2)
                    (release! run :candles))
                  (fn [run]
                    (is (= @before (analytics run)))
                    (@(:beat run)))
                  (fn [run]
                    (is (figures? run))
                    (is (= 2 (:fills @(:asked run)))))]))))

(deftest answers-for-the-previous-account-are-dropped
  (async done
    (let [before (atom nil)]
      (run-steps done {:candles []}
                 [#(show! % "BTC")
                  (fn [run]
                    (reset! before (analytics run))
                    (swap! (:store run) assoc-in [:wallet :address] bob)
                    (show! run "ETH")
                    (release! run :candles))
                  (fn [run]
                    (is (= @before (analytics run)))
                    (is (= 1 (:fills @(:asked run))))
                    (@(:beat run)))
                  (fn [run]
                    (is (= bob (second (:scope (analytics run)))))
                    (is (= "ETH" (:coin (detail run))))
                    (is (nil? (get-in (analytics run) [:rows "BTC"]))))]))))

(deftest only-the-first-fresh-price-updates-early
  (async done
    (let [ticks (atom nil)]
      (run-steps done {}
                 [(fn [run] (price! run nil) (show! run "BTC"))
                  (fn [run]
                    (is (nil? (:mark (detail run))))
                    (reset! ticks @(:ticks run))
                    (price! run (- now 100)))
                  (fn [run]
                    (is (= (inc @ticks) @(:ticks run)))
                    (doseq [age (range 99 0 -1)] (price! run (- now age))))
                  (fn [run] (is (= (inc @ticks) @(:ticks run))))]))))

(deftest a-failed-update-does-not-block-the-next
  (async done
    (run-steps done {}
               [(fn [run]
                  (let [subscribe contexts/sync-owner-subscriptions!]
                    (set! contexts/sync-owner-subscriptions!
                          (fn [& _]
                            (set! contexts/sync-owner-subscriptions! subscribe)
                            (throw (js/Error. "Unavailable")))))
                  (show! run "ETH"))
                (fn [run]
                  (is (nil? (:key (detail run))))
                  (show! run "BTC"))
                (fn [run] (is (figures? run)))])))

(deftest an-early-update-needs-a-known-trade-or-a-newly-opened-row
  (let [known {:target [{"BTC" [1 100]} 0 true]}
        changed [{"BTC" [1 100]} 1 true]]
    (is (replay/runs? known (:target known) :arrival))
    (is (not (replay/runs? known changed :arrival)))
    (is (replay/runs? known changed :open))
    (is (not (replay/runs? (assoc known :asked? true) changed :open)))
    (is (replay/runs? (assoc known :asked? true) changed :beat))))

(deftest opening-a-detail-is-not-closing-or-renaming-it
  (let [closed (state-with-positions)
        shown (fn [id] (update-in closed controls/path assoc
                                  :expanded-scope (controls/scope closed) :expanded-risk id))
        holding (-> closed
                    (assoc-in [:account-info :selected-tab] :balances)
                    (assoc-in (conj controls/path :holding) [(controls/scope closed) "HYPE"]))]
    (is (controls/opened? closed (shown "BTC")))
    (is (controls/opened? (shown "ETH") (shown "BTC")))
    (is (controls/opened? closed holding))
    (is (not (controls/opened? (shown "BTC") closed)))
    (is (not (controls/opened? (shown "BTC") (shown [:trade 1 2 "BTC"]))))
    (is (not (controls/opened? (shown "BTC") (assoc-in (shown "BTC") (conj controls/path :analytics) {}))))
    (is (not (controls/opened? closed (assoc-in (shown "BTC") [:wallet :address] bob))))))
