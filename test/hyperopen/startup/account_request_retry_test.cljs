(ns hyperopen.startup.account-request-retry-test
  (:require [cljs.test :refer-macros [async deftest is testing]]
            [hyperopen.account.context :as account-context]
            [hyperopen.startup.runtime :as startup-runtime]))

(def ^:private trader
  "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

(def ^:private other-trader
  "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

(defn- trader-path
  [address]
  (str "/portfolio/trader/" address))

(def ^:private visible-requests
  {:fetch-portfolio! :portfolio
   :fetch-spot-clearinghouse-state! :spot
   :fetch-default-clearinghouse-state! :clearinghouse
   :fetch-user-vault-equities! :vault-equities
   :fetch-user-abstraction! :abstraction
   :fetch-borrow-lend-state! :lending
   :fetch-user-fees! :fees
   :fetch-staking-delegator-summary! :staking})

(def ^:private first-requests
  (into #{:venue-list :open-orders :fills} (vals visible-requests)))

(def ^:private connecting
  "What the store says of the WebSocket when its connection starts the account."
  {:websocket {:health {:transport {:state :connecting}}}})

(defn- open-page!
  "The page of `trader`, on a tab that has nothing put off, with the account
   requests recorded and `state` in the store. `offline?` holds whether they
   fail; the scheduled repeats wait in `:repeats` as `[surface failures
   ask-again!]`."
  [state]
  (let [store (atom (merge {:router {:path (trader-path trader)}
                            :portfolio-ui {:account-info-tab :open-orders}}
                           state))
        offline? (atom true)
        requests (atom [])
        repeats (atom [])
        answer! (fn [request value]
                  (swap! requests conj request)
                  (if @offline?
                    (js/Promise.reject (js/Error. "offline"))
                    (js/Promise.resolve value)))
        deps (merge {:store store
                     :address trader
                     :startup-runtime (atom (startup-runtime/default-startup-runtime-state))
                     :log-fn (fn [& _] nil)
                     :set-timeout-fn (fn [f _] (f))
                     :schedule-surface-retry! (fn [& repeat]
                                                (swap! repeats conj (vec repeat)))
                     :cancel-surface-retries! #(reset! repeats [])
                     :ensure-perp-dexs! (fn [& _] (answer! :venue-list ["xyz" "flx"]))
                     :fetch-user-fills! (fn [& _] (answer! :fills nil))
                     :fetch-frontend-open-orders! (fn [_ _ {:keys [dex]}]
                                                    (answer! (if dex [:open-orders dex] :open-orders)
                                                             nil))
                     :fetch-clearinghouse-state! (fn [_ _ dex _]
                                                   (answer! [:venue dex] nil))}
                    (update-vals visible-requests
                                 (fn [surface]
                                   (fn [& _] (answer! surface nil)))))]
    {:store store
     :deps deps
     :offline? offline?
     :requests requests
     :repeats repeats}))

(defn- take-all!
  [recorded]
  (let [items @recorded]
    (reset! recorded [])
    items))

(defn- ask-again!
  [{:keys [repeats]}]
  (doseq [[_ _ ask!] (take-all! repeats)]
    (ask!)))

(defn- waiting
  [{:keys [repeats]}]
  (into {} (map (fn [[surface failures]] [surface failures])) @repeats))

(defn- in-turn
  "Runs each step after the answers to the requests of the one before."
  [done & steps]
  (if-let [[step & more] (seq steps)]
    (do
      (step)
      (js/setTimeout #(apply in-turn done more) 0))
    (done)))

(defn- check-that-a-page-start-gets-its-answers!
  [state done]
  (let [{:keys [deps offline? requests] :as page} (open-page! state)]
    (in-turn
     done
     #(startup-runtime/bootstrap-account-data! deps)
     (fn []
       (is (= first-requests (set (take-all! requests))))
       (is (= 1 (count (distinct (vals (waiting page))))))
       (is (= 11 (count (waiting page))))
       (ask-again! page))
     (fn []
       (is (= first-requests (set (take-all! requests))))
       (is (= #{2} (set (vals (waiting page)))) "each repeat knows how often the request failed")
       (reset! offline? false)
       (ask-again! page))
     (fn []
       (is (= {} (waiting page)) "an answer ends the repeats")
       (is (= (into first-requests
                    [[:venue "xyz"] [:venue "flx"] [:open-orders "xyz"] [:open-orders "flx"]])
              (set (take-all! requests)))
           "the venues follow once their list is there")))))

(deftest every-failed-request-of-a-page-start-is-asked-again-until-it-is-answered-test
  (async done
    (check-that-a-page-start-gets-its-answers! {} done)))

(deftest a-page-start-by-the-connection-itself-asks-again-as-well-test
  (async done
    (check-that-a-page-start-gets-its-answers! connecting done)))

(deftest failed-venue-requests-are-asked-again-test
  (async done
    (let [{:keys [deps offline? requests] :as page} (open-page! {})]
      (in-turn
       done
       #(startup-runtime/stage-b-account-bootstrap! (assoc deps :dexs ["xyz"]))
       (fn []
         (is (= {[:venue "xyz"] 1 [:open-orders "xyz"] 1} (waiting page)))
         (take-all! requests)
         (reset! offline? false)
         (ask-again! page))
       (fn []
         (is (= {} (waiting page)))
         (is (= #{[:venue "xyz"] [:open-orders "xyz"]} (set (take-all! requests)))))))))

(deftest what-a-stream-brought-meanwhile-is-not-asked-for-again-test
  (async done
    (let [{:keys [store deps requests] :as page} (open-page! {})]
      (in-turn
       done
       #(startup-runtime/bootstrap-account-data! deps)
       (fn []
         (take-all! requests)
         (swap! store assoc-in [:webdata2 :clearinghouseState] {})
         (ask-again! page)
         (is (= (disj first-requests :clearinghouse) (set (take-all! requests)))))))))

(defn- streaming
  [state & topics]
  (assoc-in state [:websocket :health]
            {:transport {:state :connected :freshness :live}
             :streams (into {}
                            (map (fn [topic]
                                   [[topic nil trader nil nil]
                                    {:topic topic
                                     :status :n-a
                                     :subscribed? true
                                     :descriptor {:type topic :user trader}}]))
                            topics)}))

(deftest orders-and-fills-are-not-asked-for-again-once-their-streams-bring-them-test
  (async done
    (let [{:keys [store deps requests] :as page} (open-page! {})]
      (in-turn
       done
       #(startup-runtime/bootstrap-account-data! deps)
       (fn []
         (take-all! requests)
         (swap! store streaming "openOrders" "userFills")
         (ask-again! page)
         (is (= (disj first-requests :fills) (set (take-all! requests)))
             "a stream without orders yet"))
       (fn []
         (swap! store assoc-in [:orders :open-orders-hydrated?] true)
         (ask-again! page)
         (is (= (disj first-requests :fills :open-orders) (set (take-all! requests)))))))))

(deftest the-staking-page-keeps-the-summary-it-asked-for-itself-test
  (async done
    (let [{:keys [store deps requests] :as page}
          (open-page! {:router {:path "/portfolio"}
                       :wallet {:address trader}})]
      (in-turn
       done
       #(startup-runtime/bootstrap-account-data! deps)
       (fn []
         (take-all! requests)
         (swap! store assoc-in [:router :path] "/staking")
         (is (= trader (account-context/effective-account-address @store)))
         (ask-again! page)
         (is (= (disj first-requests :staking) (set (take-all! requests)))))))))

(deftest another-account-ends-the-repeats-of-the-previous-one-test
  (async done
    (let [{:keys [store deps repeats requests] :as page} (open-page! {})
          started (atom nil)]
      (in-turn
       done
       #(startup-runtime/bootstrap-account-data! deps)
       (fn []
         (reset! started @repeats)
         (testing "a repeat that runs late asks for nothing"
           (swap! store assoc-in [:router :path] (trader-path other-trader))
           (take-all! requests)
           (doseq [[_ _ ask!] @started] (ask!))
           (is (= [] (take-all! requests))))
         (startup-runtime/bootstrap-account-data! (assoc deps :address other-trader))
         (is (= {} (waiting page))))
       (fn []
         (is (= 11 (count (waiting page))) "the next account has its own")
         (swap! store assoc-in [:router :path] "/portfolio")
         (is (nil? (account-context/effective-account-address @store)))
         (startup-runtime/clear-disconnected-account-state! (assoc deps :address other-trader))
         (is (= {} (waiting page))))))))
