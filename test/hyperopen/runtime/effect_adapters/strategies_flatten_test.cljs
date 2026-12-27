(ns hyperopen.runtime.effect-adapters.strategies-flatten-test
  "Flatten closes everything in the strategy's markets, in as many passes as that takes, but
  not long after it was pressed."
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.runtime.effect-adapters.strategies-exit-test :as exit-test]
            [hyperopen.strategies.application.inbox-model :as inbox-model]
            [hyperopen.strategies.domain.settlement :as settlement]
            [hyperopen.strategies.simulator :as sim]))

(deftest a-flatten-waits-for-an-entry-that-can-still-be-carried-out-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (let [carry-out-late! (sim/hold-back-next-order! s)]
              (-> (sim/approved-tab! s)
                  (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                  (.then (fn [_] (sim/open-tab! s)))
                  (.then (fn [tab] (sim/dispatch! tab [:actions/strategies-flatten sim/sleeve-id])))
                  (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 4000))))
                  (.then (fn [tab]
                           (is (= {} (sim/positions s sim/owner)))
                           (is (= :entry-approved (:state (sim/run-of tab))) "an empty account proves nothing yet")
                           (carry-out-late!)
                           (is (= 10 (count (sim/positions s sim/owner))))
                           (sim/ticks! s tab [(+ sim/saturday-12-00 24000) (+ sim/saturday-12-00 44000)])))
                  (.then (fn [tab]
                           (is (= {} (sim/positions s sim/owner)))
                           (is (= :aborted (:state (sim/run-of tab))))))))))
        (.finally done))))

(deftest a-flatten-goes-on-until-everything-in-its-markets-is-closed-test
  (async done
    (-> (sim/with-runtime exit-test/shared-account
          (fn [s]
            (-> (sim/entered-tab! s)
                (.then (fn [tab]
                         (reset! (:fill s) (fn [{:keys [coin]}] (if (= exit-test/short-coin coin) 0.7 1)))
                         (sim/dispatch! tab [:actions/strategies-flatten sim/sleeve-id])))
                (.then (fn [tab] (sim/tick! s tab (+ sim/window-end-ms 41000))))
                (.then (fn [tab]
                         (is (= [exit-test/short-coin] (keys (sim/positions s sim/owner))) "all of what the run opened there is closed, not all of what the user holds")
                         (is (= :holding (:state (sim/run-of tab))))
                         (reset! (:fill s) (constantly 1))
                         (sim/ticks! s tab [(+ sim/window-end-ms 61000) (+ sim/window-end-ms 81000)])))
                (.then (fn [tab]
                         (is (= {} (sim/positions s sim/owner)))
                         (is (= [:aborted "Flattened by the user"] ((juxt :state :abort-reason) (sim/run-of tab)))))))))
        (.finally done))))

(defn- after-an-interrupted-flatten!
  "Closes the page after a first pass that left something open. By hand the user closes that
  as well and buys. Opens the page again `later-ms` after the pass."
  [s bought later-ms]
  (let [pass-at-ms (+ sim/window-end-ms 41000)]
    (-> (sim/entered-tab! s)
        (.then (fn [tab]
                 (reset! (:fill s) (fn [{:keys [coin]}] (if (= exit-test/short-coin coin) 0.7 1)))
                 (sim/dispatch! tab [:actions/strategies-flatten sim/sleeve-id])))
        (.then (fn [tab] (sim/tick! s tab pass-at-ms)))
        (.then (fn [_]
                 (reset! (:fill s) (constantly 1))
                 (swap! (:venue s) assoc-in [sim/owner :positions] bought)
                 (sim/open-tab! s)))
        (.then (fn [tab] (sim/ticks! s tab [(+ pass-at-ms later-ms) (+ pass-at-ms later-ms 20000)]))))))

(deftest an-interrupted-flatten-does-not-close-what-was-bought-much-later-test
  (async done
    (let [bought {exit-test/short-coin 5}
          a-day (* 24 60 60000)]
      (-> (sim/with-runtime {}
            (fn [s]
              (-> (after-an-interrupted-flatten! s bought a-day)
                  (.then (fn [tab]
                           (is (= bought (sim/positions s sim/owner)))
                           (is (= {:kind :flatten-exhausted :label "Flatten again"
                                   :action [[:actions/strategies-flatten sim/sleeve-id]]}
                                  (inbox-model/pending-action (sim/run-of tab))))
                           (is (= ["Flatten was interrupted before it was done. Press Flatten again to close what is still open."]
                                  (keep #(when (:needs-action? %) (:message %)) (:entries (inbox-model/inbox-model @(:store tab))))))
                           (sim/dispatch! tab [:actions/strategies-flatten sim/sleeve-id])))
                  (.then (fn [tab] (sim/tick! s tab (+ sim/window-end-ms a-day 101000))))
                  (.then (fn [tab]
                           (is (= {} (sim/positions s sim/owner)) "now it is asked for")
                           (is (= :aborted (:state (sim/run-of tab)))))))))
          (.then (fn [_]
                   (sim/with-runtime {}
                     (fn [s]
                       (.then (after-an-interrupted-flatten! s bought (* 9 60000))
                              (fn [_] (is (= {} (sim/positions s sim/owner)) "a page that was only opened again goes on")))))))
          (.finally done)))))

(def ^:private first-pass-at-ms (+ sim/window-end-ms 41000))

(deftest a-press-on-a-flatten-that-lapsed-unnoticed-counts-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/entered-tab! s)
                (.then (fn [tab]
                         (reset! (:fill s) (fn [{:keys [coin]}] (if (= exit-test/short-coin coin) 0.7 1)))
                         (sim/dispatch! tab [:actions/strategies-flatten sim/sleeve-id])))
                (.then (fn [tab] (sim/tick! s tab first-pass-at-ms)))
                (.then (fn [tab]
                         (reset! (:fill s) (constantly 1))
                         (sim/at! s (+ first-pass-at-ms (* 60 60000)))
                         (sim/dispatch! tab [:actions/strategies-flatten sim/sleeve-id])))
                (.then (fn [tab] (sim/ticks! s tab [(+ first-pass-at-ms (* 61 60000)) (+ first-pass-at-ms (* 62 60000))])))
                (.then (fn [tab]
                         (is (= {} (sim/positions s sim/owner)))
                         (is (= [] (:entries (inbox-model/inbox-model @(:store tab)))) "nothing is left to press for"))))))
        (.finally done))))

(deftest the-exit-of-an-interrupted-flatten-leaves-nothing-to-press-for-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/entered-tab! s)
                (.then (fn [tab]
                         (reset! (:fill s) (fn [{:keys [coin]}] (if (= exit-test/short-coin coin) 0.7 1)))
                         (sim/dispatch! tab [:actions/strategies-flatten sim/sleeve-id])))
                (.then (fn [tab] (sim/tick! s tab first-pass-at-ms)))
                (.then (fn [tab]
                         (reset! (:fill s) (constantly 1))
                         (sim/tick! s tab (+ first-pass-at-ms (* 30 60000)))))
                (.then (fn [tab]
                         (is (:needs-action? (inbox-model/inbox-model @(:store tab))))
                         (sim/sunday-exit! s tab)))
                (.then (fn [tab]
                         (is (= {} (sim/positions s sim/owner)))
                         (is (= :reconciled (:state (sim/run-of tab))))
                         (is (= [] (:entries (inbox-model/inbox-model @(:store tab))))))))))
        (.finally done))))

(deftest when-the-exchange-no-longer-has-the-fills-flatten-is-the-way-out-test
  (async done
    (-> (sim/with-runtime {:answers [:lost :ok]}
          (fn [s]
            (let [reads (atom 0)
                  tuesday (+ sim/sunday-20-00 (* 48 60 60000))
                  the-way-out [["Flatten" settlement/fills-lost-text]]
                  entries (fn [tab]
                            (map (juxt :action-label :message)
                                 (:entries (inbox-model/inbox-model @(:store tab)))))]
              (-> (sim/entered-tab! s)
                  (.then (fn [tab]
                           (swap! (:venue s) update-in [sim/owner :fills]
                                  into (map (fn [i] {:coin "BTC" :px "1" :sz "1" :side "B" :time (+ sim/window-end-ms (* 100 i))}))
                                  (range 10500))
                           (reset! (:answer-fills s) (fn [rows] (swap! reads inc) (vec (take 2000 (sort-by :time rows)))))
                           (sim/ticks! s tab (sim/every-20s sim/sunday-20-00 12))))
                  (.then (fn [tab]
                           (is (= 10 (count (sim/positions s sim/owner))) "nothing is closed on a guess")
                           (is (= 6 @reads) "one try reads them all, a second one would tell no more")
                           (is (= the-way-out (entries tab)))
                           (sim/tick! s tab tuesday)))
                  (.then (fn [tab]
                           (is (= the-way-out (entries tab)) "days later there is still nothing to confirm")
                           (sim/dispatch! tab [:actions/strategies-flatten sim/sleeve-id])))
                  (.then (fn [tab] (sim/ticks! s tab [(+ tuesday 1000) (+ tuesday 21000)])))
                  (.then (fn [tab]
                           (is (= {} (sim/positions s sim/owner)))
                           (is (= :aborted (:state (sim/run-of tab))))))))))
        (.finally done))))
