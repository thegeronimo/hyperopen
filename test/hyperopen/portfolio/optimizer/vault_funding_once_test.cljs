(ns hyperopen.portfolio.optimizer.vault-funding-once-test
  "Pressing Send on the Fund-this-allocation sheet moves the money once, however often it is
  pressed and whatever happens to the sheet meanwhile."
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.platform :as platform]
            [hyperopen.platform.time-limit :as time-limit]
            [hyperopen.portfolio.optimizer.actions.vault-funding :as actions]
            [hyperopen.portfolio.optimizer.application.vault-funding.model :as model]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.vault-funding-actions-test :as fixture]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer-vault-funding :as effect]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.press :as press]))

(def ^:private owner exchange/owner-address)

(defn- with-holdings
  "`equities` is a map from vault address to USD, `cash` what can be withdrawn."
  [state equities cash]
  (let [rows (into {} (map (fn [[address equity]] [address {:vault-address address :equity equity :locked-until-ms nil}])) equities)]
    (-> state
        (assoc-in [:webdata2 :clearinghouseState :withdrawable] (str cash))
        (update :vaults merge
                {:user-equities (vec (vals rows))
                 :user-equity-by-address rows
                 :user-equities-for-address owner
                 :details-by-address (update-vals rows (fn [{:keys [equity]}]
                                                         {:leader-commission 0.1
                                                          :follower-state {:user owner :vault-equity equity :pnl 0}}))}))))

(def ^:private page
  (-> (fixture/base-state)
      (dissoc :wallet)
      (with-holdings {fixture/vb 6000} 24180)))

(defn- moved
  "USD that went into each vault."
  [carried-out]
  (reduce (fn [sums {{:keys [vaultAddress isDeposit usd]} :action}]
            (update sums vaultAddress (fnil + 0) (* (if isDeposit 1 -1) (/ usd 1000000))))
          {}
          carried-out))

(defn- read-vaults!
  "What the app does on every read of the account: the store gets what the exchange has."
  [carried-out store]
  (let [sums (moved @carried-out)]
    (swap! store with-holdings
           (into {} (filter (comp pos? val)) (merge-with + {fixture/vb 6000} sums))
           (- 24180 (reduce + 0 (vals sums))))
    (js/Promise.resolve (get-in @store [:vaults :user-equities]))))

(defn- user
  "Someone with the sheet in the tab `store`. `:read!` reads the holdings, `:notices` are what
  the app says outside the sheet."
  [{:keys [carried-out]} store]
  (let [notices (atom [])
        read! (atom #(read-vaults! carried-out %))
        handlers {:effects/api-fetch-user-vault-equities
                  (fn [_ store* _address] (read-vaults! carried-out store*))
                  :effects/run-portfolio-optimizer-vault-funding
                  (fn [ctx store*]
                    (binding [effect/*now-ms* #(platform/now-ms)
                              effect/*refresh-vault-equities!* (fn [store** _] (read-vaults! carried-out store**))
                              effect/*read-vault-equities!* (fn [store** _] (@read! store**))
                              effect/*dispatch!* (fn [& _] nil)
                              effect/*toast!* (fn [_ kind message] (swap! notices conj [kind message]))]
                      (effect/run-vault-funding-effect ctx store*)))}]
    {:store store
     :notices notices
     :read! read!
     :command! (fn [command]
                 (press/press! store handlers actions/portfolio-optimizer-vault-funding-command command))
     :type! (fn [amount]
              (press/press! store handlers actions/set-portfolio-optimizer-vault-funding-field :amount-input amount))}))

(defn- open-with!
  [{:keys [command! type!] :as u} amount]
  (command! :open)
  (type! amount)
  u)

(defn- plan-of
  [{:keys [store]}]
  (let [funding (model/funding-model @store (get-in @store contracts/last-successful-run-result-path) 0)]
    {:amount (:amount-input (:options funding))
     :steps (mapv (juxt :kind :address :usd) (:steps (:plan funding)))}))

(defn- shown
  [{:keys [store]}]
  (let [{:keys [screen error]} (model/options @store)]
    {:screen screen :error error :run ((juxt :status :error) (model/run-state @store))}))

(def ^:private planned
  {fixture/va 5000 fixture/vb -3000 fixture/vc 2000})

(def ^:private vaults-changed
  "Your vaults changed since this plan was made. Nothing was sent. Check the amounts and send again.")

(def ^:private vaults-changed-since-the-first-try
  "Your vaults changed since this plan was made. Nothing more was sent. Check the amounts and send again.")

(def ^:private holdings-unread
  "Your vault holdings could not be checked. Try again in a moment.")

(def ^:private never-answered
  "A script for a transfer that is carried out, but whose answer never comes back."
  (vec (repeat 12 :lost)))

(defn- story
  [done script f]
  (-> (exchange/with-exchange
       {:script script :state page}
       (fn [{:keys [store] :as exchange*}]
         (f exchange* (user exchange* store))))
      (.catch (async-support/unexpected-error done))
      (.then (fn [_] (done)))))

(deftest pressing-send-again-funds-once-test
  (async done
    (story
     done [:ok]
     (fn [{:keys [store carried-out]} {:keys [command!] :as u}]
       (open-with! u "4000")
       (let [sending (first (command! :confirm))]
         (is (= [] (command! :confirm)))
         (command! :close)
         (command! :open)
         (is (= [] (command! :confirm)) "the sheet was closed and opened again")
         (is (= [] (command! :retry)))
         (is (= [] (command! :replan)))
         (.then sending
                (fn [_]
                  (is (= :done (:status (model/run-state @store))))
                  (is (= [] (command! :confirm)) "the finished run is still on screen")
                  (is (= planned (moved @carried-out))))))))))

(deftest planning-again-after-a-lost-answer-does-not-deposit-the-cash-twice-test
  (async done
    (story
     done [:ok :lost :lost :lost :lost :lost :lost :ok]
     (fn [{:keys [store carried-out script]} {:keys [command!] :as u}]
       (open-with! u "4000")
       (.then (first (command! :confirm))
              (fn [_]
                (is (= [:done :unknown :done] (mapv :status (:rows (model/run-state @store)))))
                (is (= planned (moved @carried-out)) "the exchange has carried all of it out")
                (command! :replan)
                (reset! script [:ok])
                (is (= {:amount "" :steps []} (plan-of u)))
                (is (= [] (command! :confirm)))
                (is (= "Enter an amount to add." (:error (shown u))))
                (is (= planned (moved @carried-out)))))))))

(deftest planning-again-after-a-lost-withdrawal-goes-on-with-the-plan-test
  (async done
    (story
     done never-answered
     (fn [{:keys [store carried-out script]} {:keys [command!] :as u}]
       (open-with! u "4000")
       (-> (first (command! :confirm))
           (.then (fn [_]
                    (is (= [:unknown :skipped :skipped] (mapv :status (:rows (model/run-state @store)))))
                    (is (= {fixture/vb -3000} (moved @carried-out)))
                    (is (= [] (command! :retry)) "the deposits may need cash that never came")
                    (command! :replan)
                    (is (= {:amount "7,000.00" :steps [[:deposit fixture/va 5000] [:deposit fixture/vc 2000]]} (plan-of u)))
                    (reset! script [:ok])
                    (first (command! :confirm))))
           (.then (fn [_]
                    (is (= planned (moved @carried-out)) "in the end it is what was planned first")
                    (is (= :done (:status (model/run-state @store)))))))))))

(deftest another-tab-does-not-carry-the-plan-out-again-test
  (async done
    (story
     done [:ok]
     (fn [{:keys [store carried-out] :as exchange*} {:keys [command!] :as u}]
       (let [other (user exchange* (atom @store))]
         (open-with! u "4000")
         (open-with! other "4000")
         (-> (first (command! :confirm))
             (.then (fn [_]
                      (is (= planned (moved @carried-out)))
                      (first ((:command! other) :confirm))))
             (.then (fn [_]
                      (is (= planned (moved @carried-out)) "nothing more was sent")
                      (is (= {:screen :plan :error vaults-changed :run [nil nil]} (shown other)))
                      (is (= [] @(:notices other)) "the sheet says it")
                      (is (= {:amount "" :steps []} (plan-of other)) "the cash is in the vaults")
                      (is (= [] ((:command! other) :confirm)))
                      ((:type! other) "4000")
                      (is (= {:amount "4000" :steps [[:deposit fixture/va 2000] [:deposit fixture/vb 1200] [:deposit fixture/vc 800]]}
                             (plan-of other)))
                      (first ((:command! other) :confirm))))
             (.then (fn [_]
                      (is (= {fixture/va 7000 fixture/vb -1800 fixture/vc 2800} (moved @carried-out))
                          "whoever types it once more adds more")))))))))

(deftest a-plan-that-another-tab-finished-is-not-planned-again-test
  (async done
    (-> (reduce
         (fn [chain [label script]]
           (.then chain
                  (fn [_]
                    (exchange/with-exchange
                     {:script script :state page}
                     (fn [{:keys [store carried-out script] :as exchange*}]
                       (let [{:keys [command!] :as u} (user exchange* store)
                             other (user exchange* (atom @store))]
                         (open-with! u "4000")
                         (open-with! other "4000")
                         (-> (first (command! :confirm))
                             (.then (fn [_]
                                      (is (= {} (moved @carried-out)) label)
                                      (reset! script [:ok])
                                      (first ((:command! other) :confirm))))
                             (.then (fn [_]
                                      (is (= planned (moved @carried-out)) label)
                                      (command! :replan)
                                      (is (= {:amount "" :steps []} (plan-of u)) label)
                                      (is (= [] (command! :confirm)) label)
                                      (is (= planned (moved @carried-out)) label))))))))))
         (js/Promise.resolve nil)
         [["its first transfer was refused" [:refused]]
          ["its first transfer never arrived and got no answer" (vec (repeat 12 :unsent))]])
        (.catch (async-support/unexpected-error done))
        (.then (fn [_] (done))))))

(deftest two-tabs-at-the-same-moment-send-one-plan-test
  (async done
    (story
     done [:ok]
     (fn [{:keys [store carried-out] :as exchange*} {:keys [command!] :as u}]
       (let [other (user exchange* (atom @store))]
         (open-with! u "4000")
         (open-with! other "4000")
         (let [sending (first (command! :confirm))
               second-try (first ((:command! other) :confirm))]
           ((:command! other) :close)
           (-> (js/Promise.all #js [sending second-try])
               (.then (fn [_]
                        (is (= planned (moved @carried-out)))
                        (is (= [:failed "Another tab is sending vault transfers for this account. Try again when it is done."]
                               (:run (shown other))))
                        (is (= [[:error {:headline "No vault transfers sent"
                                         :detail "Another tab is sending vault transfers for this account. Try again when it is done."}]]
                               @(:notices other))
                            "its sheet was closed meanwhile")
                        ((:command! other) :open)
                        (first ((:command! other) :retry))))
               (.then (fn [_]
                        (is (= planned (moved @carried-out)))
                        (is (= {:screen :plan :error vaults-changed :run [nil nil]} (shown other))))))))))))

(deftest nothing-is-sent-while-the-holdings-cannot-be-checked-test
  (async done
    (story
     done [:ok]
     (fn [{:keys [carried-out]} {:keys [command! read! notices] :as u}]
       (open-with! u "4000")
       (let [works @read!
             unread {:screen :progress :error nil :run [:failed holdings-unread]}
             try! (fn [command answer]
                    (reset! read! answer)
                    (.then (first (command! command))
                           (fn [_]
                             (is (= {} (moved @carried-out)))
                             (is (= unread (shown u)))
                             (is (= [] @notices) "the sheet says it"))))]
         (-> (try! :confirm (fn [_] (js/Promise.reject (js/Error. "429"))))
             (.then #(try! :retry (fn [_] (js/Promise.resolve nil))))
             (.then #(try! :retry (fn [_] (js/Promise.resolve [{:vault-address fixture/vb :equity nil}]))))
             (.then #(try! :retry (fn [_] (throw (js/Error. "broken")))))
             (.then #(try! :retry (fn [_] (js/Promise. (fn [_ _] nil)))))
             (.then (fn [_]
                      (reset! read! works)
                      (first (command! :retry))))
             (.then (fn [_]
                      (is (= planned (moved @carried-out)))))))))))

(deftest a-retry-goes-by-the-holdings-of-that-moment-test
  (async done
    (story
     done [:ok :refused :ok]
     (fn [{:keys [store carried-out script]} {:keys [command!] :as u}]
       (open-with! u "4000")
       (-> (first (command! :confirm))
           (.then (fn [_]
                    (is (= [:done :failed :done] (mapv :status (:rows (model/run-state @store)))))
                    (testing "someone puts the refused deposit in from the vault's own page"
                      (swap! carried-out conj {:action {:vaultAddress fixture/va :isDeposit true :usd 5000000000}}))
                    (reset! script [:ok])
                    (first (command! :retry))))
           (.then (fn [_]
                    (is (= planned (moved @carried-out)))
                    (is (= vaults-changed-since-the-first-try (:error (shown u))))
                    (is (= {:amount "" :steps []} (plan-of u)) "nothing is missing any more"))))))))

(deftest a-retry-that-is-stopped-does-not-deny-what-was-sent-test
  (async done
    (story
     done [:ok :refused :ok]
     (fn [{:keys [carried-out script]} {:keys [command! read! notices] :as u}]
       (open-with! u "4000")
       (let [works @read!
             stopped {:screen :progress :error nil :run [:partial holdings-unread]}]
         (-> (first (command! :confirm))
             (.then (fn [_]
                      (reset! script [:ok])
                      (reset! notices [])
                      (reset! read! (fn [_] (js/Promise.reject (js/Error. "429"))))
                      (first (command! :retry))))
             (.then (fn [_]
                      (is (= stopped (shown u)))
                      (is (= [] @notices))
                      (let [retry (first (command! :retry))]
                        (command! :close)
                        retry)))
             (.then (fn [_]
                      (is (= [[:error {:headline "No more vault transfers sent" :detail holdings-unread}]] @notices))
                      (command! :open)
                      (is (= stopped (shown u)))
                      (reset! read! works)
                      (testing "a smaller deposit is made from the vault's own page"
                        (swap! carried-out conj {:action {:vaultAddress fixture/va :isDeposit true :usd 1000000000}}))
                      (first (command! :retry))))
             (.then (fn [_]
                      (is (= {fixture/va 1000 fixture/vb -3000 fixture/vc 2000} (moved @carried-out)))
                      (is (= {:screen :plan :error vaults-changed-since-the-first-try :run [nil nil]} (shown u)))
                      (is (= {:amount "4,000.00" :steps [[:deposit fixture/va 4000]]} (plan-of u))
                          "only that deposit counts")
                      (first (command! :confirm))))
             (.then (fn [_]
                      (is (= planned (moved @carried-out)))))))))))

(deftest what-a-night-asleep-interrupted-is-not-sent-by-itself-test
  (async done
    (story
     done [:ok]
     (fn [{:keys [store carried-out now]} {:keys [command!] :as u}]
       (add-watch carried-out ::sleep
                  (fn [_ _ _ done]
                    (when (= 2 (count done))
                      (swap! now + (* 8 60 60000))
                      (swap! carried-out conj {:action {:vaultAddress fixture/vc :isDeposit true :usd 2000000000}}))))
       (open-with! u "4000")
       (-> (first (command! :confirm))
           (.then (fn [_]
                    (is (= planned (moved @carried-out)) "vault c got its 2,000 on another device")
                    (is (= [[:withdraw :done nil]
                            [:deposit :done nil]
                            [:deposit :failed time-limit/interrupted-message]]
                           (map (juxt :kind :status :error) (:rows (model/run-state @store)))))
                    (first (command! :retry))))
           (.then (fn [_]
                    (is (= vaults-changed-since-the-first-try (:error (shown u))))
                    (is (= planned (moved @carried-out))))))))))
