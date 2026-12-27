(ns hyperopen.wallet.agent-safety-accounts-test
  "Open order safety while several accounts are used. A stand-in for the exchange keeps the
  time at which it would cancel the orders of each account, on a clock of its own."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.wallet.agent-safety :as agent-safety]))

(def ^:private owner "0x1111111111111111111111111111111111111111")
(def ^:private other-owner "0x2222222222222222222222222222222222222222")
(def ^:private desk-a "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
(def ^:private desk-b "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

(def ^:private seconds 1000)
(def ^:private minutes (* 60 seconds))

(def ^:private gate-answer
  {:status "err"
   :response "Cannot set scheduled cancel time until enough volume traded. Required: $1000000. Traded: $890168.23."})

(def ^:private page
  {:wallet {:connected? true
            :address owner
            :agent {:status :ready :agent-address "0xagent"}}
   :account-context {:subaccounts {:selected-address nil
                                   :rows [{:sub-account-user desk-a :master owner}
                                          {:sub-account-user desk-b :master owner}]}}
   :trading-settings {:open-order-safety-mode :strict}})

(defn- select
  [state account]
  (assoc-in state [:account-context :subaccounts :selected-address]
            (when-not (= owner account) account)))

(defn- set-mode
  [state mode]
  (assoc-in state [:trading-settings :open-order-safety-mode] mode))

(defn- later!
  [world f ms]
  (let [id (:next-id (swap! world update :next-id inc))]
    (swap! world assoc-in [:timers id] {:at (+ (:now @world) ms) :f f})
    id))

(defn- due-cancels
  [{:keys [now cancel-at]}]
  (into #{} (keep (fn [[account at]] (when (<= at now) account))) cancel-at))

(defn- note-due-cancels
  [world]
  (let [due (due-cancels world)]
    (-> world
        (update :cancelled into due)
        (update :cancel-at #(apply dissoc % due)))))

(defn- arrive
  [{:keys [answers] :as world} account cancel-at-ms]
  (let [answer (get answers account :ok)]
    (cond-> (update world :posts conj {:account account :at (:now world) :cancel-at cancel-at-ms})
      (and (= :ok answer) cancel-at-ms) (assoc-in [:cancel-at account] cancel-at-ms)
      (and (= :ok answer) (nil? cancel-at-ms)) (update :cancel-at dissoc account))))

(defn- exchange
  "Requests arrive after `:latency-ms` and are answered after as long again."
  [world]
  (fn [_store address cancel-at-ms & [{:keys [vault-address]}]]
    (js/Promise.
     (fn [resolve reject]
       (let [account (or vault-address address)
             latency (:latency-ms @world)]
         (later! world
                 (fn []
                   (swap! world arrive account cancel-at-ms)
                   (let [answer (get-in @world [:answers account] :ok)]
                     (later! world
                             #(case answer
                                :ok (resolve {:status "ok"})
                                :gated (resolve gate-answer)
                                :refused (resolve {:status "err" :response "Too many requests"})
                                :lost (reject (js/Error. "lost"))
                                :silent nil)
                             latency)))
                 latency))))))

(defn- pass!
  "Lets `ms` go by on the clock of `world`."
  [world ms]
  (let [until (+ (:now @world) ms)]
    (js/Promise.
     (fn [resolve _]
       ((fn tick []
          (let [[id {:keys [at f]}] (when (seq (:timers @world))
                                      (apply min-key (comp :at val) (:timers @world)))]
            (if (and id (<= at until))
              (do (swap! world #(-> % (update :timers dissoc id) (assoc :now (max at (:now %))) note-due-cancels))
                  (f)
                  (js/setImmediate tick))
              (do (swap! world #(note-due-cancels (assoc % :now until)))
                  (resolve nil))))))))))

(defn- play
  "Opens the page in `state` and performs `steps` one after the other: a number of
  milliseconds goes by, a function gets what is under test."
  [{:keys [state latency-ms answers]} & steps]
  (let [world (atom {:now 1000000 :next-id 0 :timers {} :cancel-at {} :cancelled #{} :posts []
                     :latency-ms (or latency-ms 300) :answers (or answers {})})
        store (atom (or state page))
        runtime (atom {})
        original trading-api/schedule-cancel!
        clear! (fn [id] (swap! world update :timers dissoc id))
        context {:world world
                 :store store
                 :runtime runtime
                 :close-page! #(agent-safety/stop-agent-safety! {:runtime runtime :clear-timeout-fn clear!})}]
    (set! trading-api/schedule-cancel! (exchange world))
    (agent-safety/install-agent-safety-watch!
     {:store store
      :runtime runtime
      :ahead-ms (* 60 seconds)
      :refresh-ms (* 30 seconds)
      :now-ms-fn #(:now @world)
      :set-timeout-fn (partial later! world)
      :clear-timeout-fn clear!})
    (-> (reduce (fn [before step]
                  (.then before (fn [_] (if (number? step) (pass! world step) (step context)))))
                (js/Promise.resolve nil)
                steps)
        (.finally (fn [] (set! trading-api/schedule-cancel! original))))))

(defn- change
  [f & args]
  (fn [{:keys [store]}]
    (apply swap! store f args)
    nil))

(defn- cancelled
  [{:keys [world]}]
  (:cancelled @world))

(defn- posts-since
  [{:keys [world]} at]
  (frequencies (map :account (filter #(<= at (:at %)) (:posts @world)))))

(defn- armed-now
  [{:keys [world]}]
  (set (keys (:cancel-at @world))))

(defn- finish
  [done & plays]
  (-> (reduce (fn [before one-play] (.then before (fn [_] (one-play)))) (js/Promise.resolve nil) plays)
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(deftest orders-of-an-account-that-was-left-are-not-cancelled-test
  (async done
    (apply finish done
           (for [switch-after [0 100 500 (* 15 seconds) (* 29 seconds) (+ 200 (* 30 seconds)) (* 31 seconds)]]
             #(play {}
                    switch-after
                    (change select desk-a)
                    (* 5 minutes)
                    (fn [context]
                      (testing (str "left after " switch-after " ms")
                        (is (= #{} (cancelled context)))
                        (is (= #{owner desk-a} (armed-now context))))))))))

(deftest orders-of-every-account-are-cancelled-once-the-page-is-gone-test
  (async done
    (finish done
            #(play {}
                   (* 5 seconds) (change select desk-a)
                   (* 5 seconds) (change select desk-b)
                   (* 5 minutes)
                   (fn [{:keys [close-page!] :as context}]
                     (is (= #{} (cancelled context)))
                     (close-page!)
                     nil)
                   minutes
                   (fn [context]
                     (is (= #{owner desk-a desk-b} (cancelled context))))))))

(deftest an-answer-that-comes-after-the-page-is-gone-starts-nothing-test
  (async done
    (apply finish done
           (for [closed-after [100 400 (* 5 seconds)]]
             #(play {}
                    (* 5 seconds) (change select desk-a)
                    closed-after
                    (fn [{:keys [world close-page!]}]
                      (close-page!)
                      (when (= (* 5 seconds) closed-after)
                        (is (= {} (:timers @world)) "No renewal is left waiting."))
                      nil)
                    (* 5 minutes)
                    (fn [{:keys [world] :as context}]
                      (testing (str "closed after " closed-after " ms")
                        (is (= {} (:timers @world)))
                        (is (= #{owner desk-a} (cancelled context))))))))))

(deftest each-account-is-renewed-once-per-half-minute-however-often-it-is-selected-test
  (async done
    (finish done
            #(apply play {}
                    (concat
                     (mapcat (fn [account] [70 (change select account)])
                             (take 21 (cycle [desk-a owner])))
                     [(* 10 seconds)
                      (fn [{:keys [world]}]
                        (is (= 2 (count (:timers @world))) "One renewal waits for each account.")
                        (swap! world assoc :mark (:now @world))
                        nil)
                      (* 10 minutes)
                      (fn [{:keys [world] :as context}]
                        (let [counts (posts-since context (:mark @world))]
                          (is (= #{owner desk-a} (set (keys counts))))
                          (doseq [[_ n] counts]
                            (is (<= 19 n 20))))
                        (is (= #{} (cancelled context))))])))))

(deftest switching-it-off-takes-the-time-back-for-every-account-test
  (async done
    (finish done
            #(play {}
                   (* 5 seconds) (change select desk-a)
                   (* 5 seconds) (change set-mode :off)
                   (* 2 seconds)
                   (fn [{:keys [world] :as context}]
                     (is (= #{} (armed-now context)))
                     (swap! world assoc :mark (:now @world))
                     nil)
                   (* 10 minutes)
                   (fn [{:keys [world] :as context}]
                     (is (= #{} (cancelled context)))
                     (is (= {} (posts-since context (:mark @world))))
                     (testing "after which only the account in use is told"
                       ((change select desk-b) context)))
                   (* 2 seconds)
                   (fn [{:keys [world] :as context}]
                     (is (= {desk-b 1} (posts-since context (:mark @world)))))))))

(defn- answer-with
  [account answer]
  (fn [{:keys [world]}]
    (swap! world update :answers #(if answer (assoc % account answer) (dissoc % account)))
    nil))

(deftest switching-it-off-is-repeated-until-the-exchange-agrees-test
  (async done
    (apply finish done
           (for [answer [:lost :refused]
                 mode [:strict :extended]
                 left [owner desk-a]]
             #(play {}
                    (change set-mode mode)
                    (* 5 seconds) (change select desk-a)
                    (* 5 seconds) (answer-with left answer)
                    (change set-mode :off)
                    (* 10 seconds)
                    (fn [context]
                      (testing (str (name answer) " " (name mode))
                        (is (= #{left} (armed-now context)))))
                    (answer-with left nil)
                    (* 10 seconds)
                    (fn [{:keys [world] :as context}]
                      (testing (str (name answer) " " (name mode))
                        (is (= #{} (armed-now context)))
                        (is (= {} (:timers @world)) "What is taken back is not asked for again."))
                      (swap! world assoc :mark (:now @world))
                      nil)
                    (* 300 minutes)
                    (fn [{:keys [world] :as context}]
                      (is (= #{} (cancelled context)))
                      (is (= {} (posts-since context (:mark @world))))))))))

(deftest a-page-that-has-set-no-time-asks-once-to-take-it-back-test
  (async done
    (apply finish done
           (for [answer [:ok :lost :refused :gated]]
             #(play {:state (set-mode page :off) :answers {owner answer}}
                    (* 30 minutes)
                    (fn [context]
                      (testing (name answer)
                        (is (= {owner 1} (posts-since context 0))))))))))

(deftest a-short-break-in-the-connection-cancels-nothing-test
  (async done
    (apply finish done
           (for [answer [:lost :refused]
                 lasts [1 5 10 20 24]]
             #(play {}
                    (* 5 seconds) (change select desk-a)
                    (* 29 seconds) (answer-with owner answer) (answer-with desk-a answer)
                    (* (inc lasts) seconds) (answer-with owner nil) (answer-with desk-a nil)
                    (* 5 minutes)
                    (fn [{:keys [world] :as context}]
                      (testing (str (name answer) " for " lasts " s")
                        (is (= #{} (cancelled context)))
                        (is (= #{owner desk-a} (armed-now context)))
                        (swap! world assoc :mark (:now @world))
                        nil))
                    (* 10 minutes)
                    (fn [{:keys [world] :as context}]
                      (doseq [[_ n] (posts-since context (:mark @world))]
                        (is (<= 19 n 20) "Back to twice a minute."))))))))

(deftest an-account-that-is-always-refused-is-not-asked-for-more-often-test
  (async done
    (finish done
            #(play {:answers {owner :refused}}
                   (* 10 minutes)
                   (fn [context]
                     (is (<= (get (posts-since context 0) owner) 30))))
            #(play {:state (set-mode page :extended) :answers {owner :refused}}
                   (* 240 minutes)
                   (fn [context]
                     (is (<= (get (posts-since context 0) owner) 30))))
            #(play {}
                   (* 5 seconds)
                   (answer-with owner :refused)
                   (change set-mode :off)
                   (* 240 minutes)
                   (fn [context]
                     (testing "nor is one whose time is not taken back"
                       (is (<= 10 (get (posts-since context 0) owner) 30))))))))

(deftest another-time-span-holds-for-every-account-test
  (async done
    (finish done
            #(play {}
                   (* 5 seconds) (change select desk-a)
                   (* 5 seconds) (change set-mode :extended)
                   minutes
                   (fn [{:keys [world close-page!] :as context}]
                     (is (= #{} (cancelled context)))
                     (doseq [account [owner desk-a]]
                       (is (< (* 230 minutes) (- (get-in @world [:cancel-at account]) (:now @world)))))
                     (close-page!)
                     nil)
                   (* 200 minutes)
                   (fn [context] (is (= #{} (cancelled context))))
                   (* 40 minutes)
                   (fn [context] (is (= #{owner desk-a} (cancelled context))))))))

(deftest an-account-without-an-answer-holds-up-no-other-test
  (async done
    (apply finish done
           (for [answer [:silent :lost :gated]]
             #(play {:answers {desk-a answer}}
                    (* 5 seconds) (change select desk-a)
                    (* 5 minutes)
                    (fn [context]
                      (testing (name answer)
                        (is (= #{} (cancelled context)))
                        (is (= #{owner} (armed-now context))))))))))

(deftest an-account-below-the-volume-is-asked-for-once-per-selection-test
  (async done
    (finish done
            #(play {:answers {desk-a :gated}}
                   (* 5 seconds) (change select desk-a)
                   (* 5 minutes)
                   (fn [context] (is (= 1 (get (posts-since context 0) desk-a))))
                   (change select desk-b)
                   (* 5 minutes)
                   (fn [context] (is (= 1 (get (posts-since context 0) desk-a))))
                   (change select desk-a)
                   (* 5 minutes)
                   (fn [context] (is (= 2 (get (posts-since context 0) desk-a))))))))

(defn- volume-gate
  [{:keys [store]}]
  (get-in @store [:wallet :agent :safety :reason]))

(deftest what-is-noted-is-about-the-account-in-use-test
  (async done
    (finish done
            #(play {:answers {desk-a :gated}}
                   (* 5 seconds) (change select desk-a)
                   (* 5 minutes)
                   (fn [context]
                     (is (= :volume-gate (volume-gate context))
                         "The renewals of the main account do not take it back."))
                   (change select owner)
                   (* 5 seconds)
                   (fn [context] (is (nil? (volume-gate context)))))
            #(play {:answers {desk-a :gated}}
                   (* 5 seconds) (change select desk-a)
                   10 (change select owner)
                   (* 5 seconds)
                   (fn [context]
                     (is (nil? (volume-gate context))
                         "The answer came after the account was left."))))))

(deftest nobody-signs-for-a-wallet-that-is-not-connected-test
  (async done
    (finish done
            #(play {}
                   (* 5 seconds) (change select desk-a)
                   (* 5 seconds)
                   (change (fn [state] (-> state (select owner) (assoc-in [:wallet :address] other-owner))))
                   (* 2 seconds)
                   (fn [{:keys [world]}] (swap! world assoc :mark (:now @world)) nil)
                   (* 2 minutes)
                   (fn [{:keys [world] :as context}]
                     (is (= #{other-owner} (set (keys (posts-since context (:mark @world))))))
                     (is (= #{owner desk-a} (cancelled context))))
                   (change assoc-in [:wallet :address] owner)
                   (* 5 minutes)
                   (fn [context]
                     (is (= #{owner desk-a} (armed-now context))
                         "Back again, both of its accounts are renewed."))))))

(deftest locking-ends-the-renewals-and-unlocking-goes-on-with-every-account-test
  (async done
    (finish done
            #(play {}
                   (* 5 seconds) (change select desk-a)
                   (* 5 seconds) (change assoc-in [:wallet :agent :status] :locked)
                   (fn [{:keys [world]}] (swap! world assoc :mark (inc (:now @world))) nil)
                   (* 20 seconds)
                   (fn [{:keys [world] :as context}]
                     (is (= {} (posts-since context (:mark @world)))))
                   (change assoc-in [:wallet :agent :status] :ready)
                   (* 5 minutes)
                   (fn [context]
                     (is (= #{} (cancelled context)))
                     (is (= #{owner desk-a} (armed-now context))))))))

(deftest the-main-account-is-renewed-after-a-reload-with-a-saved-subaccount-test
  (async done
    (let [subaccounts (:subaccounts (:account-context page))]
      (finish done
              #(play {:state (assoc page :account-context {:subaccounts {:selected-address nil :rows []}})}
                     (* 2 seconds)
                     (change assoc-in [:account-context :subaccounts]
                             (assoc subaccounts :selected-address desk-a))
                     (* 5 minutes)
                     (fn [context]
                       (is (= #{} (cancelled context)))
                       (is (= #{owner desk-a} (armed-now context)))))))))

(deftest a-saved-subaccount-that-is-not-loaded-yet-tells-nobody-test
  (async done
    (let [rows (get-in page [:account-context :subaccounts :rows])
          loading (-> page (select desk-a) (assoc-in [:account-context :subaccounts :rows] []))]
      (finish done
              #(play {:state loading}
                     (* 5 seconds)
                     (fn [context] (is (= {} (posts-since context 0))))
                     (change assoc-in [:account-context :subaccounts :rows] rows)
                     (* 5 minutes)
                     (fn [context]
                       (is (= #{desk-a} (armed-now context)))
                       (is (= [desk-a] (keys (posts-since context 0)))
                           "The main account was not used, so its orders are left alone.")))
              #(play {:state loading}
                     (* 5 seconds)
                     (change select owner)
                     (* 5 minutes)
                     (fn [context] (is (= #{owner} (armed-now context)))))))))
