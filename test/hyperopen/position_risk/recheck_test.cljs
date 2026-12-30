(ns hyperopen.position-risk.recheck-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.position-risk.continuity-test
             :refer [asked beat! fill! notice remind! resize! row watch-detail! watch-then-close]]
            [hyperopen.position-risk.controls :as controls]
            [hyperopen.position-risk.requests :as requests]
            [hyperopen.position-risk.runtime-test :as risk
             :refer [alice analytics detail figures? later! now opened release! run-steps show!]]
            [hyperopen.position-risk.storage :as storage]))

(def hype-fill {:coin "@107" :tid 77 :time opened :startPosition 0 :sz 10 :side "B" :px 100 :fee 0 :feeToken "USDC"})
(def hype-sent {:time (+ opened 1000) :hash "0xa"
                :delta {:type "send" :user alice :destination "0x9" :token "HYPE:0x1" :amount "2"}})

(defn holding [run] (:holding (analytics run)))
(def loaded? (juxt :loading? (comp some? :key)))

(defn hold-hype! [{:keys [store replies]}]
  (reset! replies [hype-fill])
  (swap! store #(-> %
                    (assoc-in [:spot :meta] {:tokens [{:index 0 :name "USDC"} {:index 150 :name "HYPE"}]
                                             :universe [{:name "@107" :tokens [150 0] :index 107}]})
                    (assoc-in [:spot :clearinghouse-state :balances]
                              [{:coin "HYPE" :token 150 :total "10" :entryNtl "1000"}])
                    (assoc-in [:active-assets :contexts "@107"] {:mark 105})
                    (assoc-in [:market-observations :active-asset-ctx "@107"] now)
                    (assoc-in [:account-info :selected-tab] :balances)
                    (assoc-in (conj controls/path :holding) [(controls/scope %) "HYPE"]))))

(defn spot-steps [done steps]
  (let [transfers! requests/transfers!]
    (set! requests/transfers! (fn [& _] (js/Promise.resolve {:rows [] :partial? false})))
    (run-steps #(do (set! requests/transfers! transfers!) (done)) {} steps)))

(defn sent! [{:keys [store]}] (swap! store assoc-in [:orders :ledger] [hype-sent]))

(deftest a-spot-notice-lasts-until-the-holding-is-sold
  (async done
    (spot-steps done
                [hold-hype!
                 beat!
                 #(do (remind! % "@107" 15) (beat! %))
                 (fn [run]
                   (later! run (* 6 60000))
                   (swap! (:store run) assoc-in [:market-observations :active-asset-ctx "@107"] @(:clock run))
                   (beat! run))
                 #(is (= ["@107"] (notice %)))
                 #(do (fill! % "ETH" 7) (beat! %))
                 beat!
                 (fn [run]
                   (is (= ["@107"] (notice run)))
                   (swap! (:store run) assoc-in [:spot :clearinghouse-state :balances] [])
                   (beat! run))
                 #(is (= [] (notice %)))])))

(deftest a-transfer-after-a-skipped-download-reloads-its-holding
  (async done
    (spot-steps done
                [hold-hype!
                 beat!
                 (fn [run]
                   (is (= [false true] (loaded? (holding run))))
                   (swap! (:held run) assoc :fills [])
                   (fill! run "ETH" 7)
                   (beat! run))
                 (fn [run]
                   (is (= [false true] (loaded? (holding run))))
                   (fill! run "ETH" 8)
                   (release! run :fills))
                 (fn [run]
                   (swap! (:held run) assoc :fills [])
                   (sent! run)
                   (beat! run))
                 #(is (= [true false] (loaded? (holding %))))])))

(deftest a-transfer-during-the-first-download-asks-again
  (async done
    (spot-steps done
                [(fn [run]
                   (swap! (:held run) assoc :fills [])
                   (hold-hype! run)
                   (beat! run))
                 #(do (sent! %) (release! % :fills))
                 beat!
                 #(is (= 2 (asked % :fills)))])))

(defn remind-open-btc! [run] (remind! run "BTC" 15) (beat! run))

(deftest a-reminder-claimed-before-a-new-fill-waits-for-the-download
  (async done
    (let [claims (atom [])]
      (run-steps done {}
                 [#(show! % "BTC")
                  remind-open-btc!
                  (fn [run]
                    (set! storage/claim! (fn [& _] (js/Promise. (fn [resolve _] (swap! claims conj resolve)))))
                    (later! run (* 6 60000))
                    (beat! run))
                  (fn [run]
                    (is (= 1 (count @claims)))
                    (swap! (:held run) assoc :fills [])
                    (fill! run "ETH" 7)
                    (beat! run))
                  (fn [_] ((first @claims) true))
                  (fn [run]
                    (is (figures? run))
                    (is (= [] (notice run)))
                    (release! run :fills))
                  beat!
                  (fn [_] ((last @claims) true))
                  (fn [run]
                    (is (= 2 (count @claims)))
                    (is (= ["BTC"] (notice run))))]))))

(deftest a-reminder-claimed-before-a-new-fill-waits-for-the-next-beat
  (async done
    (let [claimed (atom nil)]
      (run-steps done {}
                 [#(show! % "BTC")
                  remind-open-btc!
                  (fn [run]
                    (set! storage/claim! (fn [& _] (js/Promise. (fn [resolve _] (reset! claimed resolve)))))
                    (later! run (* 6 60000))
                    (beat! run))
                  (fn [run]
                    (fill! run "ETH" 7)
                    (@claimed true))
                  (fn [run]
                    (is (= [] (notice run)))
                    (is (= 2 (asked run :fills)) "no download has started yet"))]))))

(deftest a-new-fill-after-a-failed-download-shows-loading-again
  (async done
    (run-steps done {:fills []}
               [(fn [run]
                  (swap! (:broken run) conj :fills)
                  (show! run "BTC"))
                #(release! % :fills)
                (fn [run]
                  (is (= [true false] ((juxt :failed? :loading?) (detail run))))
                  (swap! (:held run) assoc :fills [])
                  (fill! run "BTC" 7)
                  (beat! run))
                #(is (= [false true] ((juxt :failed? :loading?) (detail %))))])))

(defn waits-for-fills [done before resume!]
  (run-steps done {}
             (concat [#(show! % "BTC") remind-open-btc!]
                     before
                     [(fn [run]
                        (is (= [] (notice run)))
                        (swap! (:held run) assoc :fills [])
                        (later! run (* 6 60000))
                        (resume! run)
                        (beat! run))
                      (fn [run]
                        (is (= [] (notice run)))
                        (release! run :fills))
                      #(is (= ["BTC"] (notice %)))])))

(defn connection! [{:keys [store]} status]
  (swap! store assoc-in [:websocket :health :transport :state] status))

(deftest a-reminder-due-after-sleep-waits-for-the-download
  (async done (waits-for-fills done [] identity)))

(deftest a-reminder-due-after-reconnecting-waits-for-the-download
  (async done (waits-for-fills done [#(do (connection! % :disconnected) (beat! %))] #(connection! % :connected))))

(deftest a-failed-download-is-retried-before-any-reminder
  (async done
    (run-steps done {}
               (concat [#(show! % "BTC")
                        remind-open-btc!
                        (fn [run]
                          (swap! (:broken run) conj :fills)
                          (later! run (* 6 60000))
                          (beat! run))]
                       (repeat 3 #(do (later! % 5000) (beat! %)))
                       [(fn [run]
                          (is (= 2 (asked run :fills)) "it waits 15 seconds")
                          (is (= [] (notice run)))
                          (swap! (:broken run) disj :fills)
                          (later! run 5000)
                          (beat! run))
                        (fn [run]
                          (is (= 3 (asked run :fills)))
                          (is (figures? run))
                          (is (= ["BTC"] (notice run))))]))))

(defn loads-again [done coin before]
  (let [seen (atom nil)]
    (run-steps done {}
               (into before
                     [(fn [run]
                        (is (figures? run))
                        (reset! seen (watch-detail! run))
                        (show! run nil)
                        (beat! run))
                      #(show! % coin)
                      (fn [run]
                        (is (figures? run))
                        (is (some :loading? @@seen))
                        (is (not-any? #(and % (nil? (:key %)) (not (:loading? %))) @@seen)
                            "it never says the history is incomplete"))]))))

(deftest reopening-the-only-row-loads-it-again
  (async done (loads-again done "BTC" [#(show! % "BTC")])))

(deftest reopening-a-second-row-loads-it-again
  (async done (loads-again done "ETH" (into watch-then-close [#(show! % "ETH")]))))

(deftest clearing-the-history-loads-the-open-row-again
  (async done
    (let [seen (atom nil)]
      (run-steps done {}
                 [#(show! % "BTC")
                  (fn [run]
                    (reset! seen (watch-detail! run))
                    (swap! (:store run) assoc-in (conj controls/path :risk-intent) [:clear-history nil])
                    (beat! run))
                  beat!
                  (fn [run]
                    (is (figures? run))
                    (is (some :loading? @@seen))
                    (is (not-any? #(and % (nil? (:key %)) (not (:loading? %))) @@seen)))]))))

(deftest clearing-the-history-and-closing-the-row-reloads-the-others
  (async done
    (run-steps done {}
               (into watch-then-close
                     [#(show! % "ETH")
                      (fn [run]
                        (is (figures? run))
                        (swap! (:store run) assoc-in (conj controls/path :risk-intent) [:clear-history nil])
                        (show! run nil)
                        (beat! run))
                      beat!
                      (fn [run]
                        (is (= [false true] (loaded? (row run "BTC"))))
                        (is (= 2 (asked run :fills))))]))))

(deftest the-same-position-on-another-account-loads-its-own-fills
  (async done
    (run-steps done {}
               [#(show! % "BTC")
                (fn [run]
                  (swap! (:held run) assoc :fills [])
                  (swap! (:store run) assoc-in [:wallet :address] risk/bob)
                  (show! run "BTC")
                  (beat! run))
                (fn [run]
                  (is (= [true false] (loaded? (detail run))))
                  (is (nil? (:mfe (detail run)))))])))

(deftest a-price-from-before-a-fill-does-not-count-at-the-new-size
  (async done
    (run-steps done {}
               [#(show! % "BTC")
                (fn [run]
                  (swap! (:store run) assoc-in [:active-assets :contexts "BTC" :mark] 150)
                  (beat! run))
                (fn [{:keys [clock replies] :as run}]
                  (is (= 50 (:mfe (detail run))))
                  (reset! replies [(risk/fill "BTC")
                                   (assoc (risk/fill "BTC") :tid 8 :time (swap! clock + 1000) :startPosition 1)])
                  (resize! run 0 "2")
                  (fill! run "BTC" 8)
                  (swap! clock + 130000)
                  (beat! run))
                #(is (= [true false 2 5] ((juxt :stale? :pricing? :q :mfe) (detail %))))])))
