(ns hyperopen.position-risk.account-switch-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.position-risk.continuity-test
             :refer [beat! close-position! notice remind! resize! row until-reminded watch-then-close]]
            [hyperopen.position-risk.recheck-test :refer [connection!]]
            [hyperopen.position-risk.runtime-test :refer [alice analytics bob detail later! run-steps show!]]
            [hyperopen.position-risk.storage :as storage]))

(defn switch! [{:keys [store] :as run} address]
  (swap! store assoc-in [:wallet :address] address)
  (beat! run))

(defn account
  "Whose figures are shown: nil while no row of the account is open or has a reminder."
  [run]
  (second (:scope (analytics run))))
(defn saved [{:keys [reminders]} address coin] (get-in @reminders [address coin]))
(defn waiting? [run] (boolean (:watching? (row run "BTC"))))
(defn minutes! [run n] (later! run (* n 60000)) (beat! run))

(deftest leaving-an-account-keeps-its-reminder
  (async done
    (let [before (atom nil)]
      (run-steps done {}
                 (into watch-then-close
                       [#(do (reset! before (saved % alice "BTC")) (switch! % bob))
                        (fn [run]
                          (is (= 120 (:duration @before)))
                          (is (= @before (saved run alice "BTC")))
                          (show! run "BTC"))
                        (fn [run]
                          (is (= [bob "BTC" nil] [(account run) (:coin (detail run)) (:reminder (detail run))]))
                          (show! run nil)
                          (switch! run alice))
                        (fn [run]
                          (is (= [alice true] [(account run) (waiting? run)]) "the closed row still has its reminder")
                          (show! run "BTC"))
                        #(is (= @before (:reminder (detail %))))])))))

(deftest a-reminder-due-on-another-account-waits-for-the-return
  (async done
    (run-steps done {}
               [#(show! % "BTC")
                #(do (remind! % "BTC" 15) (beat! %))
                #(do (show! % nil) (switch! % bob))
                #(minutes! % 6)
                (fn [run]
                  (is (= [nil []] [(account run) (notice run)]))
                  (switch! run alice))
                beat!
                #(is (= ["BTC"] (notice %)))])))

(deftest closing-a-position-elsewhere-keeps-this-accounts-reminder
  (async done
    (run-steps done {}
               (into watch-then-close
                     [#(switch! % bob)
                      #(show! % "BTC")
                      #(do (remind! % "BTC" 60) (beat! %))
                      #(do (show! % nil) (beat! %))
                      (fn [run]
                        (is (= [120 60] (map (fn [address] (:duration (saved run address "BTC"))) [alice bob])))
                        (close-position! run "BTC")
                        (beat! run))
                      #(is (= [120 nil] (map (fn [address] (:duration (saved % address "BTC"))) [alice bob])))]))))

(defn returns-to-leftovers
  "Comes back while the account data is still that of the other account, as `change!` leaves it."
  [done change!]
  (let [own (atom nil)]
    (run-steps done {}
               (into watch-then-close
                     [(fn [run]
                        (reset! own (:webdata2 @(:store run)))
                        (switch! run bob))
                      #(do (change! %) (beat! %))
                      #(switch! % alice)
                      beat!
                      (fn [run]
                        (is (= 120 (:duration (saved run alice "BTC"))))
                        (swap! (:store run) assoc :webdata2 nil)
                        (beat! run))
                      (fn [run]
                        (swap! (:store run) assoc :webdata2 @own)
                        (beat! run))
                      beat!
                      (fn [run]
                        (is (= 120 (:duration (saved run alice "BTC"))))
                        (is (waiting? run)))]))))

(deftest a-reminder-survives-returning-to-another-accounts-positions
  (async done (returns-to-leftovers done #(close-position! % "BTC"))))

(deftest a-reminder-survives-returning-to-another-accounts-size
  (async done (returns-to-leftovers done #(resize! % 0 "2"))))

(deftest a-dismissed-reminder-stays-away-after-a-return
  (async done
    (run-steps done {}
               (into until-reminded
                     [(fn [run]
                        (swap! (:store run) assoc :risk-notices [])
                        (switch! run bob))
                      #(switch! % alice)
                      #(minutes! % 1)
                      #(is (= [alice []] [(account %) (notice %)]))]))))

(deftest an-open-notice-is-back-after-a-return
  (async done
    (run-steps done {}
               (into until-reminded
                     [#(switch! % bob)
                      (fn [run]
                        (is (= [nil []] [(account run) (notice run)]))
                        (switch! run alice))
                      (fn [run]
                        (is (= [alice ["BTC"]] [(account run) (notice run)]))
                        (minutes! run 1))
                      (fn [run]
                        (is (= ["BTC"] (notice run)))
                        (switch! run nil))
                      (fn [run]
                        (is (= [] (notice run)))
                        (switch! run alice))
                      #(is (= ["BTC"] (notice %)) "also after disconnecting the wallet")]))))

(deftest a-notice-that-ended-meanwhile-does-not-come-back
  (async done
    (run-steps done {}
               (into until-reminded
                     [#(switch! % bob)
                      #(do (swap! (:reminders %) update alice dissoc "BTC") (switch! % alice))
                      #(show! % "BTC")
                      #(is (= [alice []] [(account %) (notice %)]))]))))

(defn returns-while-disconnected
  "The account data is cleared only once the connection is back."
  [done change!]
  (let [own (atom nil)]
    (run-steps done {}
               (into until-reminded
                     [(fn [run]
                        (reset! own (:webdata2 @(:store run)))
                        (switch! run bob))
                      #(do (change! %) (connection! % :disconnected) (beat! %))
                      #(switch! % alice)
                      (fn [run]
                        (is (= ["BTC"] (notice run)))
                        (swap! (:store run) assoc :webdata2 nil)
                        (connection! run :connected)
                        (beat! run))
                      (fn [run]
                        (swap! (:store run) assoc :webdata2 @own)
                        (beat! run))
                      beat!
                      (fn [run]
                        (is (= [alice ["BTC"]] [(account run) (notice run)]))
                        (close-position! run "BTC")
                        (beat! run))
                      #(is (= [] (notice %)))]))))

(deftest an-open-notice-ignores-another-accounts-positions
  (async done (returns-while-disconnected done #(close-position! % "BTC"))))

(deftest an-open-notice-ignores-another-accounts-side
  (async done (returns-while-disconnected done #(resize! % 0 "-1"))))

(deftest clearing-a-reminder-ends-its-notice-while-disconnected
  (async done
    (run-steps done {}
               (into until-reminded
                     [#(do (connection! % :disconnected) (beat! %))
                      (fn [run]
                        (is (= ["BTC"] (notice run)))
                        (swap! (:reminders run) update alice dissoc "BTC")
                        (beat! run))
                      #(is (= [] (notice %)))]))))

(deftest a-reminder-on-its-way-during-a-switch-is-not-lost
  (async done
    (let [allow (atom nil)]
      (run-steps done {}
                 [#(show! % "BTC")
                  #(do (remind! % "BTC" 15) (beat! %))
                  (fn [run]
                    (set! storage/claim! (fn [& _] (js/Promise. (fn [resolve] (reset! allow resolve)))))
                    (minutes! run 6))
                  #(switch! % bob)
                  (fn [run]
                    (is (fn? @allow))
                    (@allow true)
                    (set! storage/claim! (fn [& _] (js/Promise.resolve true)))
                    (beat! run))
                  (fn [run]
                    (is (= [] (notice run)))
                    (switch! run alice))
                  beat!
                  #(is (= ["BTC"] (notice %)))]))))

(deftest a-tab-only-reminder-is-kept-too
  (async done
    (let [full (fn [_] (set! storage/write-reminder! (fn [& _] (throw (js/Error. "Full")))))]
      (run-steps done {}
                 [full
                  #(show! % "BTC")
                  #(do (remind! % "BTC" 15) (beat! %))
                  (fn [run]
                    (is (= 15 (get-in (detail run) [:reminder :duration])))
                    (switch! run bob))
                  #(show! % "BTC")
                  (fn [run]
                    (is (= [bob nil] [(account run) (:reminder (detail run))]))
                    (is (not (:storage-error? (analytics run))))
                    (switch! run alice))
                  #(show! % "BTC")
                  (fn [run]
                    (is (= 15 (get-in (detail run) [:reminder :duration])))
                    (is (:storage-error? (analytics run)) "it still says that only this tab can remind you")
                    (minutes! run 6))
                  #(is (= ["BTC"] (notice %)))]))))
