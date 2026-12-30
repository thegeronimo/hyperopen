(ns hyperopen.position-risk.hidden-tab-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.platform :as platform]
            [hyperopen.position-risk.controls :as controls]
            [hyperopen.position-risk.continuity-test
             :refer [asked beat! close-position! excursions fill! notice remind! row watch-then-close]]
            [hyperopen.position-risk.recheck-test :refer [connection!]]
            [hyperopen.position-risk.runtime-test :refer [alice detail figures? later! now run-steps show!]]
            [hyperopen.position-risk.storage :as storage]))

(defn price-at [ms]
  (if (< 25000 (mod ms 60000) 32000) (+ 110 (quot (- ms now) 60000)) 105))

(defn second! [{:keys [store clock]} prices?]
  (let [at (swap! clock + 1000)]
    (swap! store #(cond-> (assoc-in % [:webdata2 :clearinghouseState :time] at)
                    prices? (-> (assoc-in [:active-assets :contexts "BTC" :mark] (price-at at))
                                (assoc-in [:market-observations :active-asset-ctx] {"BTC" at "ETH" at}))))))

(defn timer! [{:keys [clock] :as run}]
  (swap! clock + 300)
  (beat! run)
  (swap! clock - 300))

(defn seconds!
  "Lets time pass one task at a time, with the timer running every `every` seconds."
  ([run n every] (seconds! run n every true))
  ([run n every prices?]
   (reduce (fn [previous i]
             (-> previous
                 (.then #(do (second! run prices?) (platform/yield-to-main!)))
                 (.then platform/yield-to-main!)
                 (.then #(when (zero? (mod i every)) (timer! run) (platform/yield-to-main!)))))
           (js/Promise.resolve nil) (range 1 (inc n)))))

(defn record! [saved]
  (fn [_]
    (set! storage/record! (fn [_ coin sample]
                            (swap! saved conj [coin sample])
                            (js/Promise.resolve nil)))))

(defn background! [every results check]
  (js/Promise.
   (fn [resolve]
     (let [saved (atom []) before (atom nil)]
       (run-steps #(resolve nil) {}
                  (into watch-then-close
                        [(record! saved)
                         #(seconds! % 37 1)
                         (fn [run] (reset! before @(:ticks run)))
                         #(seconds! % 180 every)
                         (fn [run]
                           (swap! results conj [@saved (excursions (row run "BTC"))])
                           (check run (- @(:ticks run) @before))
                           (show! run "BTC"))
                         (fn [run]
                           (is (= (peek (peek @results)) (excursions (detail run))) "opening the row changes nothing")
                           (is (= [1 1] [(asked run :fills) (asked run :candles)])))]))))))

(deftest a-slowed-timer-saves-the-same-prices
  (async done
    (let [results (atom [])]
      (-> (background! 1 results #(is (= 180 %2) "prices add no work while the timer is on time"))
          (.then #(background! 60 results (fn [_ ticks] (is (<= 60 ticks 65)))))
          (.then (fn []
                   (let [[[prices figures] slowed] @results]
                     (is (= 43 (count prices)))
                     (is (= [-1 13 8] (take 3 figures)))
                     (is (= :estimated (peek figures)))
                     (is (= [prices figures] slowed)))))
          (.finally done)))))

(deftest a-fill-elsewhere-is-checked-while-the-timer-is-slow
  (async done
    (let [saved (atom [])]
      (run-steps done {}
                 (into watch-then-close
                       [(record! saved)
                        #(seconds! % 37 1)
                        #(seconds! % 5 60)
                        #(fill! % "ETH" 7)
                        #(seconds! % 58 60)
                        (fn [run]
                          (is (= 20 (count @saved)))
                          (is (= 2 (asked run :fills)))
                          (is (= :estimated (:coverage (row run "BTC")))))])))))

(def reminded-at-five-minutes
  [#(show! % "BTC")
   #(do (remind! % "BTC" 15) (beat! %))
   #(do (show! % nil) (beat! %))
   #(seconds! % 299 60)
   #(is (= [] (notice %)))])

(deftest a-reminder-is-on-time-while-the-timer-is-slow
  (async done
    (run-steps done {}
               (into reminded-at-five-minutes
                     [#(fill! % "ETH" 7)
                      #(seconds! % 5 60)
                      #(is (= ["BTC"] (notice %)))]))))

(deftest a-hidden-tab-leaves-a-reminder-to-the-tab-in-view
  (async done
    (let [hidden? platform/hidden?]
      (run-steps #(do (set! platform/hidden? hidden?) (done)) {}
                 (into reminded-at-five-minutes
                       [(fn [run] (set! platform/hidden? (constantly true)) (seconds! run 9 60))
                        (fn [run]
                          (is (= [] (notice run)))
                          (seconds! run 5 60))
                        #(is (= ["BTC"] (notice %)))])))))

(deftest a-hidden-tab-waits-again-after-reconnecting
  (async done
    (let [hidden? platform/hidden?]
      (run-steps #(do (set! platform/hidden? hidden?) (done)) {}
                 (into reminded-at-five-minutes
                       [(fn [run]
                          (set! platform/hidden? (constantly true))
                          (connection! run :disconnected)
                          (seconds! run 30 5 false))
                        #(do (connection! % :connected) (seconds! % 9 60))
                        (fn [run]
                          (is (= [] (notice run)))
                          (seconds! run 10 60))
                        #(is (= ["BTC"] (notice %)))])))))

(def both-due
  [#(show! % "BTC")
   #(do (remind! % "BTC" 15) (beat! %))
   #(show! % "ETH")
   #(do (remind! % "ETH" 15) (beat! %))
   #(do (show! % nil) (beat! %))
   #(seconds! % 299 60)
   #(is (= [] (notice %)))])

(deftest a-second-reminder-joins-an-open-notice
  (async done
    (run-steps done {}
               (into both-due
                     [#(do (swap! (:reminders %) update-in [alice "ETH" :deadline] + 60000) (seconds! % 5 1))
                      (fn [run]
                        (is (= ["BTC"] (notice run)))
                        (seconds! run 60 1))
                      (fn [{:keys [store] :as run}]
                        (is (= ["BTC" "ETH"] (notice run)))
                        (let [[[_ path left]] (controls/action @store :dismiss (:revision (first (:risk-notices @store))))]
                          (swap! store assoc-in path left)
                          (is (= ["ETH"] (notice run))))
                        (seconds! run 20 1))
                      #(is (= ["ETH"] (notice %)) "a dismissed reminder stays away")]))))

(deftest a-notice-ends-alone
  (async done
    (run-steps done {}
               (into both-due
                     [#(seconds! % 5 1)
                      #(is (= ["BTC" "ETH"] (sort (notice %))))
                      #(do (close-position! % "ETH") (seconds! % 5 1))
                      #(is (= ["BTC"] (notice %)))]))))

(deftest a-reminder-that-cannot-be-saved-shows-once
  (async done
    (run-steps done {}
               (into reminded-at-five-minutes
                     [(fn [run]
                        (set! storage/write-reminder! (fn [& _] (throw (js/Error. "Full"))))
                        (seconds! run 20 1))
                      #(is (= ["BTC"] (notice %)))]))))

(deftest a-reminder-appears-at-once-when-the-tab-comes-into-view
  (async done
    (let [hidden? platform/hidden?]
      (run-steps #(do (set! platform/hidden? hidden?) (done)) {}
                 (into reminded-at-five-minutes
                       [(fn [run] (set! platform/hidden? (constantly true)) (seconds! run 5 60))
                        (fn [run]
                          (is (= [] (notice run)))
                          (set! platform/hidden? (constantly false))
                          (beat! run))
                        #(is (= ["BTC"] (notice %)))])))))

(defn overdue-while-opening [done order]
  (run-steps done {}
             (into watch-then-close
                   [#(do (fill! % "ETH" 7) (show! % "ETH"))
                    (fn [run]
                      (is (= 2 (asked run :fills)) "opening used this beat's one early download")
                      (fill! run "BTC" 8)
                      (doseq [change! (order [#(show! run "BTC") #(later! run 3000)])] (change!)))
                    (fn [run]
                      (is (= 3 (asked run :fills)))
                      (is (figures? run)))])))

(deftest an-overdue-price-outranks-an-earlier-opening
  (async done (overdue-while-opening done identity)))

(deftest an-overdue-price-outranks-a-later-opening
  (async done (overdue-while-opening done reverse)))

(deftest opening-fills-a-gap-without-a-whole-clock-minute
  (async done
    (run-steps done {}
               (into watch-then-close
                     [#(seconds! % 37 1)
                      #(seconds! % 70 60 false)
                      #(seconds! % 30 1)
                      (fn [run]
                        (is (= :partial (:coverage (row run "BTC"))))
                        (show! run "BTC"))
                      (fn [run]
                        (is (= [:estimated nil] ((juxt :coverage :observed) (detail run))))
                        (is (= 2 (asked run :candles))))]))))
