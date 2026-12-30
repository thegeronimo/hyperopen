(ns hyperopen.position-risk.replay-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.replay :as replay]
            [hyperopen.position-risk.requests :as requests]
            [hyperopen.position-risk.storage :as storage]
            [hyperopen.position-risk.trade :as trade]))

(def opened 600000)
(def now (+ opened (* 10 60000)))

(def btc
  (trade/reconcile ["mainnet" "alice"] {:coin "BTC" :szi 1 :entryPx 100}
                   [{:coin "BTC" :tid 1 :time opened :startPosition 0 :sz 1 :side "B" :px 100
                     :fee 1 :feeToken "USDC"}]
                   nil))

(defn session [open? marks]
  (atom {:active? true :focus "BTC" :inspecting? (fn [_] @open?) :cursor 1
         :trades {"BTC" btc} :marks {"BTC" marks}}))

(defn prepare! [current at]
  (with-redefs [storage/save! (fn [& _] (js/Promise.resolve nil))]
    (replay/prepare! current "BTC" at)))

(defn settled? [current] (boolean (get-in @current [:paths "BTC" :settled?])))

(deftest prices-that-need-no-download-are-ready-at-once
  (let [marks (vec (for [at (range opened (inc now) history/grid)] (history/sample at [at 100])))
        current (session (atom true) marks)]
    (with-redefs [requests/candles! (fn [& _] (throw (js/Error. "Unexpected request")))]
      (prepare! current now))
    (is (settled? current))))

(deftest figures-wait-for-the-first-download-even-when-it-fails
  (async done
    (let [requested (atom 0)
          run (fn [answer open?]
                (let [current (session (atom true) [])
                      open (:inspecting? @current)]
                  (with-redefs [requests/candles! (fn [& _] (swap! requested inc) (answer))]
                    (prepare! current now))
                  (is (not (settled? current)))
                  (when-not open? (swap! current assoc :inspecting? (constantly false)))
                  (-> (js/Promise. (fn [resolve _] (js/setTimeout resolve 0)))
                      (.then (fn [_]
                               (swap! current assoc :inspecting? open)
                               (with-redefs [requests/candles! (fn [& _] (swap! requested inc) (answer))]
                                 (prepare! current now))
                               current)))))]
      (-> (run #(js/Promise.resolve {}) true)
          (.then (fn [current]
                   (is (settled? current))
                   (is (= 1 @requested))
                   (run #(js/Promise.reject (js/Error. "offline")) true)))
          (.then (fn [current]
                   (is (settled? current))
                   (is (= 2 @requested))
                   (run #(js/Promise.resolve {}) false)))
          (.then (fn [current]
                   (is (= 4 @requested) "opening it again asks for the prices again")
                   (is (not (settled? current)))))
          (.catch (fn [error] (is (nil? error))))
          (.finally done)))))

(defn bars [_ [step end amount] _]
  (into {} (for [from (range (- end (* amount 60000)) end 60000)]
             [[step from] {:at (+ from 60000) :from from :price 101 :high 102 :low 99 :source step}])))

(defn turn [value]
  (js/Promise. (fn [resolve _] (js/setTimeout #(resolve value) 0))))

(deftest finished-figures-stay-while-a-later-minute-downloads
  (async done
    (let [current (session (atom true) [])
          release (atom nil)
          later (+ now 61000)
          coverage #(get-in @current [:paths "BTC" :coverage])
          at #(get-in @current [:paths "BTC" :as-of])]
      (with-redefs [requests/candles! (fn [& args] (js/Promise.resolve (apply bars args)))]
        (prepare! current now))
      (-> (turn nil)
          (.then (fn [_]
                   (prepare! current now)
                   (is (settled? current))
                   (is (= :estimated (coverage)))
                   (with-redefs [requests/candles!
                                 (fn [& args]
                                   (js/Promise. (fn [resolve _] (reset! release #(resolve (apply bars args))))))]
                     (prepare! current later)
                     (prepare! current (+ later history/grid)))
                   (is (= [:estimated now] [(coverage) (at)]))
                   (@release)
                   (turn nil)))
          (.then (fn [_]
                   (prepare! current (+ later history/grid))
                   (is (= [:estimated (+ now 60000)] [(coverage) (at)]))))
          (.catch (fn [error] (is (nil? error))))
          (.finally done)))))

(deftest a-requested-update-does-not-hold-up-the-next
  (async done
    (let [marks (vec (for [at (range opened (inc now) history/grid)] (history/sample at [at 100])))
          current (session (atom true) marks)
          save! storage/save!]
      (set! storage/save! (fn [& _] (js/Promise.resolve nil)))
      (swap! current assoc :on-arrival #(js/Promise. (fn [_ _])))
      (replay/schedule! current ["BTC"] now)
      (letfn [(check! [turns]
                (if (and (:preparing? @current) (pos? turns))
                  (js/setTimeout #(check! (dec turns)) 2)
                  (do (is (settled? current))
                      (is (not (:preparing? @current)))
                      (set! storage/save! save!)
                      (done))))]
        (check! 500)))))

(deftest reopening-waits-for-the-prices-missed-while-closed
  (async done
    (let [current (session (atom true) [])
          pending (fn [& _] (js/Promise. (fn [_ _])))
          answered (fn [& args] (js/Promise.resolve (apply bars args)))
          prepare-with! (fn [answer at] (with-redefs [requests/candles! answer] (prepare! current at)))]
      (prepare-with! answered now)
      (-> (turn nil)
          (.then (fn [_]
                   (prepare! current now)
                   (is (settled? current))
                   (swap! current assoc :paths {} :last-window {} :cursor 2)
                   (prepare-with! pending (+ now 61000))
                   (is (not (settled? current)))
                   (swap! current assoc :paths {} :last-window {} :cursor 3)
                   (prepare-with! answered (+ now 61000))
                   (is (not (settled? current)))
                   (turn nil)))
          (.then (fn [_]
                   (prepare! current (+ now 61000))
                   (is (settled? current))
                   (is (= :estimated (get-in @current [:paths "BTC" :coverage])))))
          (.catch (fn [error] (is (nil? error))))
          (.finally done)))))

(deftest a-skipped-request-is-not-a-failure
  (async done
    (let [skipped (doto (js/Error. "Skipped") (aset "inactiveRequest" true))
          outcome (fn [error]
                    (let [updates (atom 0)
                          current (atom {:active? true :scope ["mainnet" "alice"] :restored #{"BTC"}
                                         :on-arrival #(swap! updates inc)})]
                      (with-redefs [requests/individual-fills! (fn [& _] (js/Promise.reject error))]
                        (-> (replay/refresh! current {"BTC" {:szi 1 :entryPx 100}} [{} 0 true] now)
                            (.then (fn [_] [(:fills-failed? @current) @updates]))))))]
      (-> (js/Promise.all #js [(outcome skipped) (outcome (js/Error. "offline"))])
          (.then (fn [results] (is (= [[nil 0] [true 1]] (vec results)))))
          (.catch (fn [error] (is (nil? error))))
          (.finally done)))))

(deftest a-refresh-keeps-only-finished-paths
  (async done
    (let [positions {"BTC" {:szi 1 :entryPx 100 :coin "BTC"}}
          kept (fn [settled?]
                 (let [current (atom {:active? true :scope ["mainnet" "alice"] :restored #{"BTC"}
                                      :reconciled {"BTC" 1} :trades {"BTC" btc}
                                      :paths {"BTC" {:bucket 1 :settled? settled?}}})]
                   (with-redefs [requests/individual-fills!
                                 (fn [& _]
                                   (js/Promise.resolve
                                    [{:coin "BTC" :tid 1 :time opened :startPosition 0 :sz 1 :side "B" :px 100
                                      :fee 1 :feeToken "USDC"}]))]
                     (-> (replay/refresh! current positions [{"BTC" 1} 0 true] now)
                         (.then (fn [_]
                                  (is (= btc (get-in @current [:trades "BTC"])))
                                  (contains? (:paths @current) "BTC")))))))]
      (-> (js/Promise.all #js [(kept true) (kept false)])
          (.then (fn [results] (is (= [true false] (vec results)))))
          (.catch (fn [error] (is (nil? error))))
          (.finally done)))))
