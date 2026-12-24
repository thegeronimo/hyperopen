(ns hyperopen.runtime.effect-adapters.strategies-test
  "The Strategies adapter with the real actions, over a journal in memory and a
  simulated venue: what leaves for the exchange, on which account, and how
  often."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.strategies.simulator :as sim]))

(deftest an-entry-that-is-ready-only-after-its-window-does-not-leave-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/approved-tab! s)
                (.then (fn [tab]
                         (is (= :entry-approved (:state (sim/run-of tab))))
                         (reset! (:on-read s) #(sim/at! s (+ sim/window-end-ms 1000)))
                         (sim/tick! s tab (- sim/window-end-ms 1000))))
                (.then (fn [tab]
                         (is (empty? (sim/orders-sent s)) "the prices arrived after the window had closed")
                         (is (= {} (sim/positions s sim/owner)))
                         (is (not (sim/busy? tab)))
                         (is (= "The time for these orders had passed. Nothing was sent."
                                (:runner-note (sim/run-of tab)))))))))
        (.finally done))))

(deftest an-entry-inside-its-window-leaves-once-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/approved-tab! s)
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [tab]
                         (is (= 10 (count (sim/orders-sent s))))
                         (is (= :entering (:state (sim/run-of tab))))
                         (sim/tick! s tab (+ sim/saturday-12-00 21000))))
                (.then (fn [_]
                         (is (= 10 (count (sim/orders-sent s)))))))))
        (.finally done))))

(deftest removing-a-sleeve-does-not-orphan-its-positions-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/approved-tab! s)
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [tab] (sim/tick! s tab (+ sim/window-end-ms 1000))))
                (.then (fn [tab] (sim/tick! s tab (+ sim/window-end-ms 21000))))
                (.then (fn [tab]
                         (is (= 10 (count (sim/positions s sim/owner))))
                         (sim/dispatch! tab [:actions/strategies-set-sleeve-armed sim/sleeve-id false]
                                        [:actions/strategies-remove-sleeve sim/sleeve-id])))
                (.then (fn [tab]
                         (is (some? (sim/current-run tab)))
                         (sim/dispatch! tab [:actions/strategies-set-sleeve-armed sim/sleeve-id true])))
                (.then (fn [tab] (sim/sunday-exit! s tab)))
                (.then (fn [tab]
                         (is (= {} (sim/positions s sim/owner)) "the exit closed what the run had opened")
                         (is (= :reconciled (:state (sim/run-of tab)))))))))
        (.finally done))))

(def own-positions
  "What the user holds on the second account, in markets the strategy trades."
  {(first sim/coins) 3 (second sim/coins) -2})

(deftest a-new-account-in-the-settings-does-not-move-the-open-run-test
  (async done
    (-> (sim/with-runtime {:positions {sim/other-account own-positions}}
          (fn [s]
            (-> (sim/entered-tab! s)
                (.then (fn [tab]
                         (is (= :holding (:state (sim/run-of tab))))
                         (sim/dispatch! tab [:actions/strategies-set-sleeve-account sim/sleeve-id sim/other-account])))
                (.then (fn [tab]
                         (reset! (:account-reads s) [])
                         (sim/sunday-exit! s tab)))
                (.then (fn [tab]
                         (is (= {} (sim/positions s sim/owner)) "the run is closed where it was opened")
                         (is (= own-positions (sim/positions s sim/other-account)) "the other account is left alone")
                         (is (= #{sim/owner} (set (map :address @(:posts s)))))
                         (is (= #{sim/owner} (set @(:account-reads s))))
                         (is (= :reconciled (:state (sim/run-of tab))))
                         (is (= 20 (count (get-in (sim/run-of tab) [:result :venue-fills])))
                             "the result is read from the same account"))))))
        (.finally done))))

(deftest a-flatten-goes-to-the-account-of-the-run-test
  (async done
    (-> (sim/with-runtime {:positions {sim/other-account own-positions}}
          (fn [s]
            (-> (sim/entered-tab! s)
                (.then (fn [tab]
                         (sim/dispatch! tab [:actions/strategies-set-sleeve-account sim/sleeve-id sim/other-account]
                                        [:actions/strategies-flatten sim/sleeve-id])))
                (.then (fn [tab] (sim/tick! s tab (+ sim/window-end-ms 41000))))
                (.then (fn [tab]
                         (is (= {} (sim/positions s sim/owner)))
                         (is (= own-positions (sim/positions s sim/other-account)))
                         (is (= :aborted (:state (sim/run-of tab)))))))))
        (.finally done))))

(defn- forget-account!
  "Let the tab's copy of the run name no account and its strategy another one."
  [tab]
  (swap! (:store tab) update-in [:strategies :runs sim/run-id] dissoc :account)
  (sim/update-sleeve! tab assoc :account {:address sim/other-account :kind :subaccount :vault-address sim/other-account})
  tab)

(deftest a-tab-that-forgot-the-account-closes-on-that-of-the-run-test
  (async done
    (-> (sim/with-runtime {:positions {sim/other-account own-positions}}
          (fn [s]
            (-> (sim/entered-tab! s)
                (.then forget-account!)
                (.then (fn [tab] (sim/tick! s tab sim/sunday-20-00)))
                (.then (fn [tab]
                         (is (= :exit-submitted (:state (sim/stored-run s))))
                         (is (= sim/owner (get-in (sim/stored-run s) [:account :address])) "the journal keeps the account")
                         (forget-account! tab)))
                (.then (fn [tab] (sim/tick! s tab (+ sim/sunday-20-00 21000))))
                (.then (fn [_]
                         (is (= {} (sim/positions s sim/owner)))
                         (is (= own-positions (sim/positions s sim/other-account))))))))
        (.finally done))))

(deftest the-basket-goes-to-the-account-chosen-when-it-is-approved-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/seed! s sim/sleeve (sim/signal-taken-run))
                (.then (fn [_] (sim/open-tab! s)))
                (.then (fn [tab] (sim/tick! s tab sim/saturday-12-00)))
                (.then (fn [tab]
                         (sim/dispatch! tab [:actions/strategies-set-sleeve-account sim/sleeve-id sim/other-account]
                                        [:actions/strategies-approve-entry sim/sleeve-id])))
                (.then (fn [tab]
                         (sim/dispatch! tab [:actions/strategies-set-sleeve-account sim/sleeve-id sim/owner])))
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [_]
                         (is (= {} (sim/positions s sim/owner)))
                         (is (= 10 (count (sim/positions s sim/other-account)))))))))
        (.finally done))))

(deftest a-run-stored-without-an-account-closes-on-the-one-of-the-strategy-test
  (async done
    (-> (sim/with-runtime {:positions {sim/other-account own-positions}}
          (fn [s]
            (-> (sim/entered-tab! s)
                (.then (fn [tab]
                         (let [older (dissoc (sim/stored-run s) :account)]
                           (sim/close-tab! s tab)
                           (sim/seed! s sim/sleeve older))))
                (.then (fn [_] (sim/open-tab! s)))
                (.then (fn [tab] (sim/sunday-exit! s tab)))
                (.then (fn [tab]
                         (is (= {} (sim/positions s sim/owner)))
                         (is (= own-positions (sim/positions s sim/other-account)))
                         (is (= :reconciled (:state (sim/run-of tab)))))))))
        (.finally done))))

(deftest orders-without-an-answer-are-unknown-after-a-reload-test
  (async done
    (-> (sim/with-runtime {:answers [:closed :ok]}
          (fn [s]
            (-> (sim/approved-tab! s)
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [_]
                         (is (= 10 (count (sim/positions s sim/owner))) "the exchange carried the orders out")
                         (sim/open-tab! s)))
                (.then (fn [tab]
                         (is (= {:unknown 10} (sim/statuses tab)))
                         (sim/tick! s tab (+ sim/saturday-12-00 21000))))
                (.then (fn [tab] (sim/tick! s tab (+ sim/window-end-ms 1000))))
                (.then (fn [tab]
                         (is (= {[:buy false] 5 [:sell false] 5} (sim/sent s)) "nothing is sent a second time")
                         (is (= :holding (:state (sim/run-of tab))))
                         (is (= {:unknown 10} (sim/statuses tab)))
                         (sim/sunday-exit! s tab)))
                (.then (fn [tab]
                         (is (= {} (sim/positions s sim/owner)))
                         (is (= :reconciled (:state (sim/run-of tab))))
                         (is (= 20 (count (get-in (sim/run-of tab) [:result :venue-fills])))
                             "the fills of the entry belong to the result"))))))
        (.finally done))))

(deftest the-rest-of-the-window-goes-out-after-a-reload-test
  (async done
    (-> (sim/with-runtime {:answers [:closed :ok]}
          (fn [s]
            (-> (sim/tab-with-late-orders! s :sell)
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [_] (sim/open-tab! s)))
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 sim/five-minutes-ms 1000))))
                (.then (fn [tab]
                         (is (= {[:buy false] 5 [:sell false] 5} (sim/sent s)) "each order leaves once")
                         (is (= {:unknown 5 :filled 5} (sim/statuses tab))))))))
        (.finally done))))

(deftest no-trim-is-worked-out-from-fills-that-are-not-complete-test
  (async done
    (-> (sim/with-runtime {:answers [:ok :closed :ok]}
          (fn [s]
            (-> (sim/tab-with-late-orders! s :sell)
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 sim/five-minutes-ms 1000))))
                (.then (fn [_] (sim/open-tab! s)))
                (.then (fn [tab] (sim/tick! s tab (+ sim/window-end-ms 1000))))
                (.then (fn [tab] (sim/tick! s tab (+ sim/window-end-ms 21000))))
                (.then (fn [tab]
                         (is (= {[:buy false] 5 [:sell false] 5} (sim/sent s)) "the longs are not sold off")
                         (is (= 10 (count (sim/positions s sim/owner))))
                         (is (= :holding (:state (sim/run-of tab))))
                         (is (= [] (get-in (sim/run-of tab) [:intents :trim]))))))))
        (.finally done))))

(deftest a-tab-learns-about-orders-another-tab-sent-test
  (async done
    (-> (sim/with-runtime {:answers [:closed :ok]}
          (fn [s]
            (let [second-tab (atom nil)]
              (-> (sim/tab-with-late-orders! s :sell)
                  (.then (fn [tab]
                           (-> (sim/open-tab! s) (.then (fn [other] (reset! second-tab other) tab)))))
                  (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                  (.then (fn [_] (sim/tick! s @second-tab (+ sim/saturday-12-00 21000))))
                  (.then (fn [tab]
                           (is (= {[:buy false] 5} (sim/sent s)))
                           (is (= {:unknown 5} (sim/statuses tab)))
                           (is (= "The answer to some orders is not known. They are not sent again."
                                  (:runner-note (sim/run-of tab))))
                           (is (not (sim/busy? tab)))
                           (sim/tick! s tab (+ sim/saturday-12-00 sim/five-minutes-ms 1000))))
                  (.then (fn [tab]
                           (is (= {[:buy false] 5 [:sell false] 5} (sim/sent s)))
                           (is (= {:unknown 5 :filled 5} (sim/statuses tab)))))))))
        (.finally done))))

(deftest a-decision-made-without-knowing-about-an-attempt-is-not-stored-test
  (async done
    (-> (sim/with-runtime {:answers [:ok :closed :ok]}
          (fn [s]
            (let [second-tab (atom nil)]
              (-> (sim/tab-with-late-orders! s :sell)
                  (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                  (.then (fn [tab]
                           (-> (sim/open-tab! s) (.then (fn [other] (reset! second-tab other) tab)))))
                  (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 sim/five-minutes-ms 1000))))
                  (.then (fn [_] (sim/tick! s @second-tab (+ sim/window-end-ms 1000))))
                  (.then (fn [tab]
                           (is (nil? (get-in (sim/stored-run s) [:intents :trim])) "trims worked out from half of the fills")
                           (is (= {:unknown 5 :filled 5} (sim/statuses tab)))
                           (sim/tick! s tab (+ sim/window-end-ms 21000))))
                  (.then (fn [tab] (sim/tick! s tab (+ sim/window-end-ms 41000))))
                  (.then (fn [tab]
                           (is (= :holding (:state (sim/run-of tab))))
                           (is (= {[:buy false] 5 [:sell false] 5} (sim/sent s)))))))))
        (.finally done))))

(deftest orders-stopped-right-before-they-left-count-as-not-sent-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/tab-with-late-orders! s :sell)
                (.then (fn [tab]
                         (reset! (:on-attempt s) #(reset! (:gate-on? s) false))
                         (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [tab]
                         (is (empty? (sim/orders-sent s)))
                         (is (= {:entry 1} (sim/attempts s)) "the attempt was already written down")
                         (is (= {:not-sent 5} (sim/statuses tab)))
                         (is (= {:not-sent 5} (frequencies (map :status (vals (:orders (sim/stored-run s)))))))
                         (is (= "entry: refused (off)" (:runner-note (sim/run-of tab))))
                         (reset! (:on-attempt s) (fn [] nil))
                         (reset! (:gate-on? s) true)
                         (sim/tick! s tab (+ sim/saturday-12-00 21000))))
                (.then (fn [tab]
                         (is (empty? (sim/orders-sent s)))
                         (sim/tick! s tab (+ sim/saturday-12-00 sim/five-minutes-ms 1000))))
                (.then (fn [tab]
                         (is (= {[:sell false] 5} (sim/sent s)) "the orders due later still go out")
                         (is (= {:not-sent 5 :filled 5} (sim/statuses tab))))))))
        (.finally done))))

(deftest an-order-that-was-written-down-but-never-left-does-not-block-the-run-test
  (async done
    (-> (sim/with-runtime {:answers [:unsent :ok]}
          (fn [s]
            (-> (sim/approved-tab! s)
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [_] (sim/open-tab! s)))
                (.then (fn [tab]
                         (is (= {:unknown 10} (sim/statuses tab)))
                         (sim/tick! s tab (+ sim/window-end-ms 1000))))
                (.then (fn [tab] (sim/sunday-exit! s tab)))
                (.then (fn [tab]
                         (is (empty? (sim/orders-sent s)))
                         (is (= :reconciled (:state (sim/run-of tab)))))))))
        (.finally done))))
