(ns hyperopen.runtime.effect-adapters.strategies-tabs-test
  "One strategy open in two tabs: what the user decides in one tab holds in
  the other, and an old tab does not bring old settings back."
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.platform.indexed-db :as idb]
            [hyperopen.platform.locks :as locks]
            [hyperopen.strategies.infrastructure.persistence :as persistence]
            [hyperopen.strategies.simulator :as sim]))

(defn- act!
  "Run an action on the strategy in `tab`."
  [tab action & args]
  (sim/dispatch! tab (into [action sim/sleeve-id] args)))

(defn- sleeve-of [tab] (get-in @(:store tab) [:strategies :sleeves sim/sleeve-id]))
(defn- error-of [tab] (get-in @(:store tab) [:strategies :ui :load-error]))

(defn- stored!
  "Promise of what a tab shows that is opened now."
  [s]
  (.then (sim/open-tab! s) sleeve-of))

(defn- in-another-tab!
  "Run an action on the strategy in a tab of its own; resolves to `tab`."
  [s tab action & args]
  (-> (sim/open-tab! s)
      (.then (fn [other] (apply act! other action args)))
      (.then (fn [_] tab))))

(deftest a-pause-in-another-tab-stops-the-entry-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/approved-tab! s)
                (.then (fn [tab] (in-another-tab! s tab :actions/strategies-set-sleeve-armed false)))
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [tab]
                         (is (= [] (sim/orders-sent s)))
                         (is (= "This strategy was paused. Nothing was sent." (:runner-note (sim/run-of tab))))
                         (is (not (sim/busy? tab)))
                         (sim/tick! s tab (+ sim/window-end-ms 1000))))
                (.then (fn [_]
                         (is (= :skipped (:state (sim/stored-run s))) "without an order the weekend ends"))))))
        (.finally done))))

(deftest a-pause-in-another-tab-stops-the-rest-of-the-entry-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/tab-with-late-orders! s :sell)
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [tab] (in-another-tab! s tab :actions/strategies-set-sleeve-armed false)))
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 sim/five-minutes-ms 1000))))
                (.then (fn [tab]
                         (is (= {[:buy false] 5} (sim/sent s)) "the later orders stay here")
                         (-> (in-another-tab! s tab :actions/strategies-set-sleeve-armed true)
                             (.then (fn [_] (sim/tick! s tab (+ sim/saturday-12-00 sim/five-minutes-ms 21000)))))))
                (.then (fn [_]
                         (is (= {[:buy false] 5 [:sell false] 5} (sim/sent s)) "armed again inside the window they leave"))))))
        (.finally done))))

(deftest a-strategy-switched-to-paper-sends-no-more-entry-orders-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/tab-with-late-orders! s :sell)
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [tab] (act! tab :actions/strategies-set-sleeve-mode :paper)))
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 sim/five-minutes-ms 1000))))
                (.then (fn [tab]
                         (is (= {[:buy false] 5} (sim/sent s)))
                         (is (= "This strategy was switched to paper. Nothing was sent." (:runner-note (sim/run-of tab))))
                         (sim/ticks! s tab [(+ sim/window-end-ms 1000) (+ sim/window-end-ms 21000)])))
                (.then (fn [tab] (sim/sunday-exit! s tab)))
                (.then (fn [_] (is (= {} (sim/positions s sim/owner)) "what it opened is still closed"))))))
        (.finally done))))

(deftest a-pause-counts-before-it-is-stored-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (let [write! idb/put-many-committed!
                  stored (atom nil)
                  write-later! (fn [store-name entries]
                                 (if (= store-name idb/strategies-sleeves-store)
                                   (js/Promise. (fn [resolve _]
                                                  (reset! stored #(.then (write! store-name entries) resolve))))
                                   (write! store-name entries)))]
              (-> (sim/approved-tab! s)
                  (.then (fn [tab]
                           (set! idb/put-many-committed! (fn ([store-name entries] (write-later! store-name entries))
                                                           ([store-name entries _] (write-later! store-name entries))))
                           (reset! (:on-read s)
                                   (fn []
                                     (reset! (:on-read s) (fn [] nil))
                                     (act! tab :actions/strategies-set-sleeve-armed false)
                                     (js/setTimeout (fn [] (@stored)) 20)))
                           (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                  (.then (fn [tab]
                           (is (= [] (sim/orders-sent s)))
                           (is (= {:not-sent 10} (sim/statuses tab)))
                           (is (= "This strategy was paused. Nothing was sent." (:runner-note (sim/run-of tab))))))))))
        (.finally done))))

(deftest a-pause-while-the-orders-are-prepared-stops-them-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/approved-tab! s)
                (.then (fn [tab]
                         (reset! (:on-attempt s)
                                 (fn [] (persistence/persist-sleeves! {sim/sleeve-id (assoc sim/sleeve :armed? false)} @(:now s))))
                         (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [tab]
                         (is (= [] (sim/orders-sent s)))
                         (is (= {:not-sent 10} (sim/statuses tab)))
                         (is (= "This strategy was paused. Nothing was sent." (:runner-note (sim/run-of tab)))))))))
        (.finally done))))

(deftest a-pause-in-another-tab-does-not-stop-the-trim-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/tab-with-late-orders! s :sell)
                (.then (fn [tab] (sim/tick! s tab (+ sim/saturday-12-00 1000))))
                (.then (fn [tab] (in-another-tab! s tab :actions/strategies-set-sleeve-armed false)))
                (.then (fn [tab] (sim/tick! s tab (+ sim/window-end-ms 1000))))
                (.then (fn [tab] (sim/tick! s tab (+ sim/window-end-ms 21000))))
                (.then (fn [_]
                         (is (= {[:buy false] 5 [:sell true] 5} (sim/sent s)) "the side without its counterpart is reduced")
                         (is (= {} (sim/positions s sim/owner))))))))
        (.finally done))))

(deftest a-pause-in-another-tab-does-not-stop-the-exit-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/entered-tab! s)
                (.then (fn [tab] (in-another-tab! s tab :actions/strategies-set-sleeve-armed false)))
                (.then (fn [tab] (sim/sunday-exit! s tab)))
                (.then (fn [_] (is (= {} (sim/positions s sim/owner))))))))
        (.finally done))))

(deftest a-strategy-whose-settings-are-gone-opens-nothing-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/approved-tab! s)
                (.then (fn [tab]
                         (-> (persistence/persist-sleeves! {} @(:now s))
                             (.then (fn [_] (sim/tick! s tab (+ sim/saturday-12-00 1000)))))))
                (.then (fn [tab]
                         (is (= [] (sim/orders-sent s)))
                         (is (= "The settings of this strategy could not be read. Nothing was sent." (:runner-note (sim/run-of tab)))))))))
        (.finally done))))

(deftest an-approval-in-a-tab-with-the-old-account-is-refused-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/seed! s sim/sleeve (sim/signal-taken-run))
                (.then (fn [_] (sim/open-tab! s)))
                (.then (fn [tab] (sim/tick! s tab sim/saturday-12-00)))
                (.then (fn [tab] (in-another-tab! s tab :actions/strategies-set-sleeve-account sim/other-account)))
                (.then (fn [tab] (act! tab :actions/strategies-approve-entry)))
                (.then (fn [tab]
                         (is (= :entry-pending (:state (sim/stored-run s))))
                         (is (= "The account of this strategy was changed in another tab. Reload the page, then approve again."
                                (:runner-note (sim/run-of tab))))
                         (is (not (sim/busy? tab)))
                         (sim/open-tab! s)))
                (.then (fn [reloaded] (act! reloaded :actions/strategies-approve-entry)))
                (.then (fn [reloaded] (sim/tick! s reloaded (+ sim/saturday-12-00 1000))))
                (.then (fn [_]
                         (is (= #{sim/other-account} (set (map :address (sim/orders-sent s))))))))))
        (.finally done))))

(deftest an-approval-that-cannot-be-checked-says-so-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/seed! s sim/sleeve (sim/signal-taken-run))
                (.then (fn [_] (sim/open-tab! s)))
                (.then (fn [tab] (sim/tick! s tab sim/saturday-12-00)))
                (.then (fn [tab]
                         (set! locks/with-exclusive-lock! (fn [_ _] (js/Promise.reject (js/Error. "The browser gave no lock."))))
                         (act! tab :actions/strategies-approve-entry)))
                (.then (fn [tab]
                         (is (= :entry-pending (:state (sim/stored-run s))))
                         (is (= "The browser gave no lock." (:runner-note (sim/run-of tab))))
                         (is (not (sim/busy? tab))))))))
        (.finally done))))

(deftest an-old-tab-does-not-bring-old-settings-back-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/seed! s sim/sleeve)
                (.then (fn [_] (sim/open-tab! s)))
                (.then (fn [old]
                         (-> (in-another-tab! s old :actions/strategies-set-sleeve-armed false)
                             (.then (fn [_] (in-another-tab! s old :actions/strategies-set-sleeve-account sim/other-account)))
                             (.then (fn [_] (sim/open-tab! s)))
                             (.then (fn [other] (sim/dispatch! other [:actions/strategies-add-sleeve :weekend-reversal])))
                             (.then (fn [_] (act! old :actions/strategies-dismiss-attention "r1/late-exit/5")))
                             (.then (fn [_] (act! old :actions/strategies-set-sleeve-allocated "7000")))
                             (.then (fn [_] (sim/open-tab! s))))))
                (.then (fn [reloaded]
                         (let [sleeve (sleeve-of reloaded)]
                           (is (false? (:armed? sleeve)) "the pause stays")
                           (is (= {:address sim/other-account :kind :subaccount :vault-address sim/other-account} (:account sleeve)))
                           (is (= 7000 (:allocated-usd sleeve)) "what the old tab changed is stored")
                           (is (= #{"r1/late-exit/5"} (:attention-read-ids sleeve)))
                           (is (= 2 (count (get-in @(:store reloaded) [:strategies :sleeves]))) "a new strategy stays")))))))
        (.finally done))))

(deftest a-removed-strategy-does-not-come-back-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/seed! s (assoc sim/sleeve :armed? false))
                (.then (fn [_] (sim/open-tab! s)))
                (.then (fn [old]
                         (-> (in-another-tab! s old :actions/strategies-remove-sleeve)
                             (.then (fn [_] (act! old :actions/strategies-set-sleeve-allocated "7000"))))))
                (.then (fn [old]
                         (is (= "Could not save sleeves: This strategy is no longer stored. Reload the page." (error-of old)))
                         (stored! s)))
                (.then (fn [sleeve] (is (nil? sleeve)))))))
        (.finally done))))

(deftest an-old-tab-does-not-remove-a-strategy-with-an-open-run-test
  (async done
    (-> (sim/with-runtime {}
          (fn [s]
            (-> (sim/seed! s (assoc sim/sleeve :armed? false))
                (.then (fn [_] (sim/open-tab! s)))
                (.then (fn [old]
                         (-> (sim/entered-tab! s)
                             (.then (fn [_] (act! old :actions/strategies-remove-sleeve))))))
                (.then (fn [old]
                         (is (= "Could not save sleeves: This strategy has an open run and was not removed. Remove it once the run has ended." (error-of old)))
                         (is (= sim/sleeve (sleeve-of old)) "the old tab shows it again, as it is stored")
                         (is (= :holding (:state (sim/run-of old))) "with the run it did not know")
                         (sim/sunday-exit! s old)))
                (.then (fn [_] (is (= {} (sim/positions s sim/owner)) "and closes its positions like any other tab"))))))
        (.finally done))))
