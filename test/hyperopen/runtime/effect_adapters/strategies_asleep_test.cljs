(ns hyperopen.runtime.effect-adapters.strategies-asleep-test
  "The computer falls asleep in the middle of a pass. What the pass had read by then is old
  when it wakes up, so nothing is sent by it."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.api.default.state :as api-state]
            [hyperopen.platform.locks :as locks]
            [hyperopen.runtime.effect-adapters.strategies-exit-test :as exit-test]
            [hyperopen.strategies.application.inbox-model :as inbox-model]
            [hyperopen.strategies.simulator :as sim]))

(def ^:private a-day-ms (* 24 60 60000))

(def ^:private sold-by-hand
  "What the user holds after closing everything on another device and selling again."
  {exit-test/short-coin -5})

(defn- while-another-tab-is-at-work
  [_ sleep!]
  (let [lock! locks/with-exclusive-lock!]
    (set! locks/with-exclusive-lock!
          (fn [lock-name f]
            (set! locks/with-exclusive-lock! lock!)
            (sleep!)
            (lock! lock-name f)))))

(defn- after-the-account-was-read
  [{:keys [on-read]} sleep!]
  (reset! on-read (fn []
                    (reset! on-read (fn [] nil))
                    (sleep!))))

(defn- while-the-account-is-read
  "The read breaks off."
  [_ sleep!]
  (let [read! api-state/post-info!]
    (set! api-state/post-info!
          (fn [& _]
            (set! api-state/post-info! read!)
            (sleep!)
            (js/Promise.reject (js/Error. "Failed to fetch"))))))

(defn- each-time!
  "Runs `(f sim fall-asleep!)` with a new account for each of the `moments`."
  [done opts moments f]
  (-> (reduce (fn [chain [label fall-asleep!]]
                (.then chain
                       (fn [_]
                         (sim/with-runtime opts
                           (fn [s] (testing label (f s fall-asleep!)))))))
              (js/Promise.resolve nil)
              moments)
      (.finally done)))

(defn- trades-until!
  "It is `at-ms` when the computer wakes up, and the user has traded on another device."
  [s at-ms]
  (sim/at! s at-ms)
  (swap! (:venue s) assoc-in [sim/owner :positions] sold-by-hand))

(defn- entries [tab]
  (:entries (inbox-model/inbox-model @(:store tab))))

(deftest a-flatten-that-was-slept-through-closes-nothing-test
  (async done
    (let [pressed-at-ms (+ sim/window-end-ms 41000)
          woke-at-ms (+ pressed-at-ms a-day-ms)]
      (each-time!
       done {:open-orders {sim/owner [exit-test/own-order]}}
       {"while another tab is at work" while-another-tab-is-at-work
        "while the account is read" while-the-account-is-read
        "after the account was read" after-the-account-was-read}
       (fn [s fall-asleep!]
         (-> (sim/entered-tab! s)
             (.then (fn [tab] (sim/dispatch! tab [:actions/strategies-flatten sim/sleeve-id])))
             (.then (fn [tab]
                      (fall-asleep! s #(trades-until! s woke-at-ms))
                      (sim/tick! s tab pressed-at-ms)))
             (.then (fn [tab] (sim/ticks! s tab [(+ woke-at-ms 20000) (+ woke-at-ms 40000)])))
             (.then (fn [tab]
                      (is (= sold-by-hand (sim/positions s sim/owner)))
                      (is (= [exit-test/own-order] (get-in @(:venue s) [sim/owner :open-orders])))
                      (is (= ["Flatten again"] (keep :action-label (entries tab))))))))))))

(deftest a-closing-pass-that-was-slept-through-asks-first-test
  (async done
    (let [tuesday (+ sim/sunday-20-00 (* 2 a-day-ms))]
      (each-time!
       done {}
       {"while another tab is at work" while-another-tab-is-at-work
        "after the account was read" after-the-account-was-read}
       (fn [s fall-asleep!]
         (-> (sim/entered-tab! s)
             (.then (fn [tab] (sim/tick! s tab (+ sim/sunday-20-00 1000))))
             (.then (fn [tab]
                      (is (= :exit-submitted (:state (sim/run-of tab))))
                      (fall-asleep! s #(trades-until! s tuesday))
                      (sim/tick! s tab (+ sim/sunday-20-00 21000))))
             (.then (fn [tab]
                      (is (= sold-by-hand (sim/positions s sim/owner)))
                      (is (= ["Closes could not be sent: The time for these orders had passed. Nothing was sent."]
                             (map :message (entries tab))))
                      (sim/tick! s tab (+ tuesday 20000))))
             (.then (fn [tab]
                      (is (= sold-by-hand (sim/positions s sim/owner)))
                      (is (= ["Confirm and close now"] (keep :action-label (entries tab))))))))))))

(deftest an-entry-does-not-go-out-at-prices-from-before-a-sleep-test
  (async done
    (let [ends (atom [])
          six-minutes-later (+ sim/saturday-12-00 (* 6 sim/minute-ms))]
      (each-time!
       (fn []
         (is (= [[10 :reconciled []]
                 [0 :skipped ["No entry order was sent this weekend. The run has ended without opening anything."]]]
                @ends)
             "waiting for the other tab, it had not read any prices yet")
         (done))
       {}
       [["while another tab is at work" while-another-tab-is-at-work]
        ["after the prices were read" after-the-account-was-read]]
       (fn [s fall-asleep!]
         (-> (sim/approved-tab! s)
             (.then (fn [tab]
                      (fall-asleep! s #(sim/at! s six-minutes-later))
                      (sim/tick! s tab (+ sim/saturday-12-00 1000))))
             (.then (fn [tab] (sim/ticks! s tab [(+ six-minutes-later 20000) (+ sim/window-end-ms 1000) (+ sim/window-end-ms 21000)])))
             (.then (fn [tab]
                      (let [entered (count (sim/orders-sent s))]
                        (.then (sim/sunday-exit! s tab)
                               (fn [tab]
                                 (is (= {} (sim/positions s sim/owner)))
                                 (swap! ends conj [entered (:state (sim/run-of tab)) (mapv :message (entries tab))]))))))))))))
