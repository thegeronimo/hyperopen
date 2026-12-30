(ns hyperopen.position-risk.continuity-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.position-risk.controls :as controls]
            [hyperopen.position-risk.requests :as requests]
            [hyperopen.position-risk.runtime :as runtime]
            [hyperopen.position-risk.runtime-test :as risk
             :refer [analytics detail figures? later! opened release! run-steps show!]]
            [hyperopen.position-risk.storage :as storage]
            [hyperopen.views.account-info.risk-format :as f]))

(defn beat! [run] (@(:beat run)))
(defn row [run coin] (get-in (analytics run) [:rows coin]))
(defn asked [run kind] (get @(:asked run) kind 0))
(def excursions (juxt :mae :mfe :giveback :giveback-pct :coverage))

(defn remind! [{:keys [store]} coin minutes]
  (let [trade (get-in @store (conj controls/path :analytics :rows coin :key))]
    (swap! store assoc-in (conj controls/path :risk-intent) [:reminder [coin trade minutes]])))

(defn price! [{:keys [store] :as run} coin price]
  (swap! store assoc-in [:active-assets :contexts coin :mark] price)
  (later! run 5000)
  (beat! run))

(def watch-then-close
  [#(show! % "BTC")
   #(do (remind! % "BTC" 120) (beat! %))
   #(do (show! % nil) (beat! %))])

(deftest a-closed-row-remembers-the-best-and-worst-prices
  (async done
    (let [closed (atom nil)]
      (run-steps done {}
                 (into watch-then-close
                       [(fn [run]
                          (is (= 5 (:mfe (row run "BTC"))))
                          (price! run "BTC" 150))
                        #(price! % "BTC" 60)
                        #(price! % "BTC" 105)
                        (fn [run]
                          (reset! closed (excursions (row run "BTC")))
                          (is (= [-40 50 45 90 :estimated] @closed))
                          (show! run "BTC"))
                        (fn [run]
                          (is (figures? run))
                          (is (= @closed (excursions (detail run))) "opening the row changes nothing")
                          (is (= 1 (asked run :candles)) "a closed row downloads no prices"))])))))

(defn watch-detail! [{:keys [store]}]
  (let [seen (atom [])]
    (add-watch store ::detail
               (fn [_ _ _ state] (swap! seen conj (get-in state (conj controls/path :analytics :detail)))))
    seen))

(deftest a-closed-row-says-when-prices-are-missing
  (async done
    (let [seen (atom nil)]
      (run-steps done {}
                 (into watch-then-close
                       [(fn [run] (later! run (* 30 60000)) (beat! run))
                        (fn [run]
                          (let [{:keys [mfe giveback coverage observed]} (row run "BTC")]
                            (is (= [nil nil :partial] [mfe giveback coverage]))
                            (is (= 5 (:mfe observed))))
                          (price! run "BTC" 150))
                        #(price! % "BTC" 105)
                        (fn [run]
                          (is (= [50 45] ((juxt :mfe :giveback) (:observed (row run "BTC")))))
                          (is (= 1 (asked run :candles)))
                          (reset! seen (watch-detail! run))
                          (show! run "BTC"))
                        (fn [run]
                          (is (figures? run))
                          (is (= [50 45 :estimated] ((juxt :mfe :giveback :coverage) (detail run))))
                          (is (some :pricing? @@seen))
                          (is (not-any? :observed @@seen) "it loads instead of showing part of the history"))])))))

(defn silence! [{:keys [store clock]} ms]
  (swap! clock + ms)
  (swap! store assoc-in [:websocket :health :transport :state] :disconnected))

(defn partial-row? [run]
  (let [{:keys [mfe giveback observed coverage]} (row run "BTC")]
    (= [nil nil 5 :partial] [mfe giveback (:mfe observed) coverage])))

(defn silent-row [done silence!]
  (run-steps done {}
             (into watch-then-close
                   [#(do (silence! % 30000) (beat! %))
                    (fn [run]
                      (is (:stale? (row run "BTC")))
                      (is (= 5 (:mfe (row run "BTC"))) "half a minute is not a gap")
                      (silence! run 30000)
                      (beat! run))
                    (fn [run]
                      (is (partial-row? run))
                      (is (= "Partial · Mark unavailable" (f/quality (row run "BTC"))))
                      (show! run "BTC"))
                    (fn [run]
                      (swap! (:store run) assoc-in [:websocket :health :transport :state] :connected)
                      (later! run 5000)
                      (beat! run))
                    beat!
                    (fn [run]
                      (is (figures? run))
                      (is (= :estimated (:coverage (detail run)))))])))

(deftest a-closed-row-is-partial-while-disconnected
  (async done (silent-row done silence!)))

(deftest a-closed-row-is-partial-while-its-price-is-silent
  (async done
    (silent-row done (fn [{:keys [clock store]} ms]
                       (let [at (swap! clock + ms)]
                         (swap! store assoc-in [:webdata2 :clearinghouseState :time] (- at 20000)))))))

(deftest candles-replace-partial-figures-without-a-price
  (async done
    (run-steps done {}
               (into watch-then-close
                     [#(do (later! % (* 30 60000)) (beat! %))
                      (fn [run]
                        (is (partial-row? run))
                        (is (= "Partial · Reminder active" (f/quality (row run "BTC"))))
                        (swap! (:store run) #(-> (assoc-in % [:market-observations :active-asset-ctx] {})
                                                 (assoc-in [:webdata2 :clearinghouseState :time] 0)))
                        (show! run "BTC"))
                      (fn [run]
                        (is (:stale? (detail run)))
                        (is (= [5 nil :estimated] ((juxt :mfe :observed :coverage) (detail run)))))]))))

(deftest closing-again-before-prices-load-keeps-the-partial-figures
  (async done
    (run-steps done {}
               (into watch-then-close
                     [#(do (later! % (* 30 60000)) (beat! %))
                      (fn [run]
                        (swap! (:held run) assoc :candles [])
                        (show! run "BTC"))
                      beat!
                      (fn [run]
                        (is (:pricing? (detail run)))
                        (is (nil? (:observed (detail run))))
                        (show! run nil)
                        (beat! run))
                      #(is (partial-row? %))
                      #(release! % :candles)
                      #(show! % "BTC")
                      #(is (figures? %))]))))

(deftest closing-while-prices-reload-after-sleep-keeps-the-partial-figures
  (async done
    (run-steps done {}
               [#(show! % "BTC")
                #(do (remind! % "BTC" 120) (beat! %))
                (fn [run]
                  (swap! (:held run) assoc :candles [])
                  (later! run (* 30 60000))
                  (beat! run))
                (fn [run]
                  (is (:pricing? (detail run)))
                  (is (nil? (:mfe (detail run))))
                  (show! run nil)
                  (beat! run))
                (fn [run]
                  (is (partial-row? run))
                  (is (= "Partial · Reminder active" (f/quality (row run "BTC"))))
                  (release! run :candles))
                #(show! % "BTC")
                #(is (figures? %))])))

(defn peaks-at! [price]
  (let [candles! requests/candles!]
    (set! requests/candles!
          (fn [& args]
            (.then (apply candles! args)
                   (fn [bars] (into {} (map (fn [[k bar]] [k (assoc bar :high price)])) bars)))))))

(deftest candles-loaded-after-sleep-count-without-a-price
  (async done
    (run-steps done {}
               [#(show! % "BTC")
                (fn [run]
                  (is (= 5 (:mfe (detail run))))
                  (peaks-at! 150)
                  (later! run (* 30 60000))
                  (swap! (:store run) #(-> (assoc-in % [:market-observations :active-asset-ctx] {})
                                           (assoc-in [:webdata2 :clearinghouseState :time] 0)))
                  (beat! run))
                (fn [run]
                  (is (= [true false 50] ((juxt :stale? :pricing? :mfe) (detail run)))))])))

(defn peak-stays [done before after]
  (run-steps done {}
             (concat [#(show! % "BTC")]
                     before
                     [(fn [run]
                        (swap! (:store run) assoc-in [:active-assets :contexts "BTC" :mark] 150)
                        (beat! run))
                      #(is (= 50 (:mfe (detail %))))]
                     after
                     [#(is (= [true 50] ((juxt :stale? :mfe) (detail %))))])))

(defn disconnected [ms] #(do (silence! % ms) (beat! %)))

(deftest a-peak-seen-just-before-disconnecting-stays
  (async done (peak-stays done [] [(disconnected 1000)])))

(deftest a-peak-seen-just-before-prices-stop-stays
  (async done
    (peak-stays done []
                (cons #(swap! (:store %) assoc-in [:webdata2 :clearinghouseState :time] 0)
                      (repeat 3 #(do (swap! (:clock %) + 5000) (beat! %)))))))

(deftest a-peak-stays-when-the-connection-takes-a-download-with-it
  (async done
    (peak-stays done
                [#(do (swap! (:held %) assoc :candles []) (later! % 61000) (beat! %))]
                [(disconnected 1000)
                 #(do (swap! (:broken %) conj :candles) (release! % :candles))
                 (disconnected 1000)])))

(deftest a-peak-stays-after-reconnecting-without-a-price
  (async done
    (peak-stays done []
                [(disconnected 12000)
                 (fn [run]
                   (swap! (:store run) assoc-in [:websocket :health :transport :state] :connected)
                   (swap! (:clock run) + 5000)
                   (beat! run))])))

(deftest a-download-that-hangs-turns-old-figures-into-loading
  (async done
    (let [wait! (fn [run] (later! run 9000) (beat! run))]
      (run-steps done {}
                 (concat [#(show! % "BTC")
                          #(do (swap! (:held %) assoc :candles []) (later! % 90000) (beat! %))]
                         (repeat 3 wait!)
                         [(fn [run]
                            (is (figures? run))
                            (is (< 1 (asked run :candles)) "a download is waiting")
                            (wait! run))
                          #(is (= [true nil] ((juxt :pricing? :mfe) (detail %))))])))))

(defn fill! [{:keys [store clock]} coin id]
  (swap! store update-in [:orders :fills] #(into [{:coin coin :tid id :time @clock}] %)))

(defn resize! [{:keys [store]} index size]
  (swap! store assoc-in [:webdata2 :clearinghouseState :assetPositions index :position :szi] size))

(defn close-position! [{:keys [store]} coin]
  (swap! store update-in [:webdata2 :clearinghouseState :assetPositions]
         (fn [rows] (filterv #(not= coin (get-in % [:position :coin])) rows))))

(defn notice [{:keys [store]}] (mapv :coin (:risk-notices @store)))

(def until-reminded
  [#(show! % "BTC")
   #(do (remind! % "BTC" 15) (beat! %))
   #(do (later! % (* 6 60000)) (beat! %))
   #(is (= ["BTC"] (notice %)))])

(deftest a-notice-survives-a-failed-download
  (async done
    (run-steps done {}
               (into until-reminded
                     [(fn [run]
                        (swap! (:broken run) conj :fills)
                        (fill! run "BTC" 7)
                        (beat! run))
                      (fn [run]
                        (is (= [true false] ((juxt :failed? :loading?) (detail run))))
                        (is (= ["BTC"] (notice run)))
                        (swap! (:broken run) disj :fills)
                        (later! run 16000)
                        (beat! run))
                      (fn [run]
                        (is (figures? run))
                        (is (= ["BTC"] (notice run))))]))))

(deftest a-notice-survives-a-skipped-download
  (async done
    (run-steps done {}
               (into until-reminded
                     [(fn [run]
                        (swap! (:held run) assoc :fills [])
                        (fill! run "BTC" 7)
                        (beat! run))
                      (fn [run]
                        (is (= 3 (asked run :fills)))
                        (fill! run "ETH" 8)
                        (release! run :fills))
                      (fn [run]
                        (is (:loading? (detail run)))
                        (is (= ["BTC"] (notice run)))
                        (beat! run))
                      (fn [run]
                        (is (= 4 (asked run :fills)) "the skipped download is asked for again")
                        (is (figures? run))
                        (is (= ["BTC"] (notice run))))]))))

(defn notice-ends [done change!]
  (run-steps done {} (into until-reminded [#(do (change! %) (beat! %)) #(is (= [] (notice %)))])))

(deftest a-notice-ends-when-its-reminder-is-cleared
  (async done (notice-ends done #(remind! % "BTC" nil))))

(deftest a-notice-ends-when-another-tab-changes-its-reminder
  (async done (notice-ends done #(swap! (:reminders %) update-in [risk/alice "BTC"] assoc
                                    :revision "other" :deadline (+ @(:clock %) (* 60 60000))))))

(deftest a-notice-ends-when-its-position-closes
  (async done (notice-ends done #(close-position! % "BTC"))))

(deftest a-notice-ends-when-its-position-was-reopened
  (async done
    (notice-ends done (fn [run]
                        (reset! (:replies run) [(assoc (risk/fill "BTC") :tid 8 :time @(:clock run))])
                        (fill! run "BTC" 8)))))

(deftest a-notice-ends-with-its-position-even-if-the-reminder-cannot-be-deleted
  (async done
    (notice-ends done (fn [run]
                        (set! storage/write-reminder! (fn [& _] (throw (js/Error. "Storage is full"))))
                        (close-position! run "BTC")))))

(deftest a-notice-ends-with-its-trade-even-without-a-price
  (async done
    (notice-ends done (fn [run]
                        (reset! (:replies run) [(assoc (risk/fill "BTC") :tid 8 :time @(:clock run))])
                        (fill! run "BTC" 8)
                        (swap! (:store run) #(-> (assoc-in % [:webdata2 :clearinghouseState :time] 0)
                                                 (assoc-in [:market-observations :active-asset-ctx] {})))))))

(deftest a-notice-ends-when-its-position-changes-sides
  (async done
    (notice-ends done (fn [run]
                        (swap! (:broken run) conj :fills)
                        (resize! run 0 "-3")))))

(deftest a-notice-ends-when-the-account-changes
  (async done (notice-ends done #(swap! (:store %) assoc-in [:wallet :address] risk/bob))))

(deftest a-notice-ends-when-the-wallet-disconnects
  (async done (notice-ends done #(swap! (:store %) assoc-in [:wallet :address] nil))))

(deftest a-position-is-gone-only-when-its-account-data-says-so
  (let [gone? (fn [coin held state]
                (@#'runtime/gone? (atom {:book-signature (zipmap held (repeat [1])) :holdings (zipmap held (repeat {}))})
                 state coin))
        native [:webdata2 :clearinghouseState :assetPositions]
        venue [:perp-dex-clearinghouse "xyz" :assetPositions]
        balances [:spot :clearinghouse-state :balances]]
    (doseq [[coin path others] [["BTC" native [venue balances]]
                                ["xyz:GOLD" venue [native balances]]
                                ["@107" balances [native venue]]]]
      (is (gone? coin [] (assoc-in {} path [])) coin)
      (is (not (gone? coin [coin] (assoc-in {} path []))) coin)
      (is (not (gone? coin [] (reduce #(assoc-in %1 %2 []) {} others))) coin))))

(deftest a-notice-waits-while-positions-are-unknown
  (async done
    (run-steps done {}
               (into until-reminded
                     [#(do (swap! (:store %) assoc-in [:webdata2 :clearinghouseState] nil) (beat! %))
                      #(is (= ["BTC"] (notice %)))]))))

(defn stays-open [done change! finish!]
  (let [seen (atom nil)]
    (run-steps done {}
               [#(show! % "BTC")
                (fn [run]
                  (is (figures? run))
                  (reset! seen (watch-detail! run))
                  (swap! (:held run) assoc :fills [])
                  (change! run)
                  (beat! run))
                (fn [run]
                  (is (= 2 (asked run :fills)) "every fill still asks again")
                  (is (figures? run))
                  (finish! run))
                (fn [run]
                  (is (figures? run))
                  (is (seq @@seen))
                  (is (not-any? #(or (:loading? %) (:pricing? %) (:failed? %) (nil? (:mfe %))) @@seen)))])))

(deftest a-fill-elsewhere-keeps-the-open-row
  (async done
    (stays-open done #(do (fill! % "ETH" 7) (resize! % 1 "2")) #(release! % :fills))))

(deftest a-size-change-elsewhere-during-the-download-keeps-the-open-row
  (async done
    (stays-open done #(fill! % "ETH" 7)
                #(do (resize! % 1 "2") (release! % :fills) (beat! %)))))

(deftest a-failed-download-after-a-fill-elsewhere-keeps-the-open-row
  (async done
    (stays-open done #(do (fill! % "ETH" 7) (swap! (:broken %) conj :fills)) #(release! % :fills))))

(deftest a-skipped-download-after-a-fill-elsewhere-keeps-the-open-row
  (async done
    (stays-open done #(fill! % "ETH" 7) #(do (fill! % "ETH" 8) (release! % :fills)))))

(defn reloads [done change!]
  (run-steps done {}
             [#(show! % "BTC")
              (fn [run]
                (is (figures? run))
                (swap! (:held run) assoc :fills [])
                (change! run)
                (beat! run))
              (fn [run]
                (is (:loading? (detail run)))
                (is (nil? (:mfe (detail run)))))]))

(deftest a-fill-elsewhere-keeps-an-unverified-row
  (async done
    (run-steps done {}
               [(fn [run]
                  (reset! (:replies run) [])
                  (show! run "BTC"))
                (fn [run]
                  (is (= [false false nil] ((juxt :loading? :failed? :key) (detail run))))
                  (swap! (:held run) assoc :fills [])
                  (fill! run "ETH" 7)
                  (beat! run))
                (fn [run]
                  (is (= 2 (asked run :fills)))
                  (is (= [false false nil] ((juxt :loading? :failed? :key) (detail run)))))])))

(deftest reminders-wait-for-fills-elsewhere-to-load
  (async done
    (run-steps done {}
               [#(show! % "BTC")
                #(do (remind! % "BTC" 15) (beat! %))
                (fn [run]
                  (swap! (:held run) assoc :fills [])
                  (fill! run "ETH" 7)
                  (later! run (* 6 60000))
                  (beat! run))
                (fn [run]
                  (is (figures? run))
                  (is (= [] (notice run)))
                  (release! run :fills))
                beat!
                #(is (= ["BTC"] (notice %)))])))

(deftest a-fill-in-the-open-market-reloads-it
  (async done (reloads done #(fill! % "BTC" 7))))

(deftest a-size-change-in-the-open-market-reloads-it
  (async done (reloads done #(resize! % 0 "2"))))

(deftest a-fill-the-trade-already-includes-changes-nothing
  (async done
    (stays-open done
                (fn [{:keys [store]}]
                  (swap! store assoc-in [:orders :fills] [{:coin "BTC" :tid (hash "BTC") :time opened :oid 5}]))
                #(release! % :fills))))

(deftest a-fill-while-closed-does-not-bring-back-older-figures
  (async done
    (run-steps done {}
               (into watch-then-close
                     [(fn [run]
                        (is (= 5 (:mfe (row run "BTC"))))
                        (fill! run "BTC" 7)
                        (beat! run))
                      (fn [run]
                        (is (some? (:key (row run "BTC"))))
                        (is (nil? (:mfe (row run "BTC"))))
                        (silence! run 5000)
                        (beat! run))
                      (fn [run]
                        (is (:stale? (row run "BTC")))
                        (is (nil? (:mfe (row run "BTC")))))]))))

(deftest only-markets-with-new-activity-are-reloaded
  (let [session {:book-signature {"BTC" [1] "xyz:GOLD" [1] "@107" [1] "PURR/USDC" [1]}
                 :holdings {"@107" {:base "HYPE" :pairs #{"@107" "@232"}} "PURR/USDC" {:base "PURR" :pairs #{"PURR/USDC"}}}
                 :trades {"BTC" {:at 50 :segments [{:id 1} {:id 2}]} "@107" {:at 50 :segments [{:id 3}]}}}
        old {:orders {:fills [{:coin "BTC" :tid 1 :time 40}] :ledger [{:time 1 :delta {:token "HYPE:0x1"}}]}}
        reloaded (fn [kind & rows]
                   (set (@#'runtime/filled-coins session old (update-in old [:orders kind] #(into (vec rows) %)))))]
    (is (= #{} (reloaded :fills)))
    (is (= #{} (reloaded :fills {:coin "SOL" :tid 9 :time 60})))
    (is (= #{"BTC"} (reloaded :fills {:coin "BTC" :tid 9 :time 60})))
    (is (= #{"BTC"} (reloaded :fills {:coin "BTC" :tid 9 :time 50})) "another fill in the same instant")
    (is (= #{"BTC"} (reloaded :fills {:coin "BTC" :tid 9})) "a fill without a time")
    (is (= #{} (reloaded :fills {:coin "BTC" :tid 2 :time 50 :oid 7})) "the trade includes it")
    (is (= #{} (reloaded :fills {:coin "BTC" :tid 9 :time 30})) "it came before the trade")
    (is (= #{"xyz:GOLD"} (reloaded :fills {:coin "xyz:GOLD" :tid 9 :time 30})) "no trade is known")
    (is (= #{"@107"} (reloaded :fills {:coin "@232" :tid 9 :time 60})) "another pair of the holding")
    (is (= #{"@107" "BTC"} (reloaded :fills {:coin "@107" :tid 9 :time 60} {:coin "BTC" :tid 9 :time 60})))
    (is (= #{"PURR/USDC"} (reloaded :ledger {:time 60 :delta {:token "PURR:0x2"}})))
    (is (= #{} (reloaded :ledger {:time 60 :delta {:type "deposit" :usdc "5"}})))))
