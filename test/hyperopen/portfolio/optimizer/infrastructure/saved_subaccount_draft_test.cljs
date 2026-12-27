(ns hyperopen.portfolio.optimizer.infrastructure.saved-subaccount-draft-test
  "The first load of a new scenario by a wallet that may have had a subaccount
  selected. Until the subaccounts are loaded, the wallet's own account is shown."
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.account.context :as account-context]
            [hyperopen.platform :as platform]
            [hyperopen.portfolio.optimizer.actions.draft-persistence :as draft-persistence]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.defaults :as optimizer-defaults]
            [hyperopen.portfolio.optimizer.infrastructure.draft-autosave :as draft-autosave]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer :as effect-adapters]
            [hyperopen.subaccounts.actions :as subaccounts-actions]
            [hyperopen.subaccounts.effects :as subaccounts-effects]
            [hyperopen.test-support.async :as async-support]))

(def ^:private wallet "0x1111111111111111111111111111111111111111")
(def ^:private subaccount "0x3333333333333333333333333333333333333333")
(def ^:private trader "0x4444444444444444444444444444444444444444")
(def ^:private new-scenario "/portfolio/optimize/new")

(defn- record-of
  [address coin]
  {:version draft-persistence/draft-record-version
   :address address
   :saved-at-ms 1
   :draft (contracts/migrate-draft
           (assoc (optimizer-defaults/default-draft)
                  :universe [{:instrument-id (str "perp:" coin) :market-type :perp :coin coin}]))})

(def ^:private saved-drafts
  {wallet (record-of wallet "ETH")
   subaccount (record-of subaccount "SOL")
   trader (record-of trader "BTC")})

(defn- save-many!
  [store effects]
  (doseq [[effect path-values] effects
          :when (= :effects/save-many effect)
          [path value] path-values]
    (swap! store assoc-in path value)))

(defn- dispatcher
  "Runs the actions of a restore as the app does. Notes whose draft is read, and
  hands on requests for the subaccounts."
  [reads local-storage-get request-subaccounts!]
  (fn dispatch! [store _event actions]
    (doseq [[action arg] actions]
      (case action
        :actions/restore-or-preseed-portfolio-optimizer-draft
        (when (seq (draft-persistence/restore-or-preseed-portfolio-optimizer-draft @store arg))
          (with-redefs [platform/local-storage-get local-storage-get]
            (binding [effect-adapters/*dispatch!* dispatch!
                      effect-adapters/*load-history-cache!* (fn [_] (js/Promise.resolve nil))
                      effect-adapters/*load-draft!* (fn [address]
                                                      (swap! reads conj address)
                                                      (js/Promise.resolve (get saved-drafts address)))]
              (effect-adapters/restore-portfolio-optimizer-draft-effect nil store))))

        :actions/hydrate-portfolio-optimizer-draft
        (save-many! store (draft-persistence/hydrate-portfolio-optimizer-draft @store arg))

        :effects/api-load-subaccounts
        (request-subaccounts! store)

        nil))))

(defn- later
  []
  (js/Promise. (fn [resolve _reject] (js/setTimeout resolve 0))))

(defn- play
  "Opens the page, then has the `steps` happen one after another. Returns a
  promise of the coins in view after the page was opened and after each step, and
  of whose drafts were read, what was saved for whom and how many requests for the
  subaccounts are open."
  [{:keys [wallet-known? remembered steps saves? spectating?]
    :or {saves? true}}]
  (let [entered (cond-> {:router {:path new-scenario}
                         :account-context (account-context/default-account-context-state)
                         :portfolio {:optimizer {:draft nil}}}
                  wallet-known? (assoc :wallet {:address wallet})
                  spectating? (assoc-in [:account-context :spectate-mode]
                                        {:active? true :address trader}))
        store (atom entered)
        reads (atom #{})
        saved (atom {})
        shown (atom [])
        requests (atom [])
        local-storage-get #(get {(subaccounts-actions/selected-subaccount-storage-key wallet)
                                 remembered}
                                %)
        request-subaccounts! (fn [store]
                               (subaccounts-effects/load-subaccounts!
                                {:store store
                                 :local-storage-get local-storage-get
                                 :request-sub-accounts!
                                 (fn [& _]
                                   (js/Promise. (fn [resolve reject]
                                                  (swap! requests conj [resolve reject]))))}))
        dispatch! (dispatcher reads local-storage-get request-subaccounts!)
        answer! (fn [settle]
                  (let [open @requests]
                    (reset! requests [])
                    (run! settle open)))
        rows [{:sub-account-user subaccount :master wallet}]
        goes-to! #(swap! store assoc-in [:router :path] %)
        step! {:owned #(answer! (fn [[resolve _]] (resolve rows)))
               :gone #(answer! (fn [[resolve _]] (resolve [])))
               :fails #(answer! (fn [[_ reject]] (reject (js/Error. "HTTP 429"))))
               :asked-again #(request-subaccounts! store)
               :chosen #(swap! store assoc-in
                               [:account-context :subaccounts :selected-address] subaccount)
               :edited #(swap! store assoc-in
                               (conj contracts/draft-constraints-path :gross-max) 3.0)
               :stops-spectating #(swap! store assoc-in
                                         [:account-context :spectate-mode :active?] false)
               :leaves #(goes-to! "/trade")
               :visits-trader #(goes-to! (str "/portfolio/trader/" trader))
               :opens-subaccounts #(let [_ (goes-to! "/subAccounts")
                                         effects (subaccounts-actions/load-subaccounts-route
                                                  @store "/subAccounts")]
                                     (save-many! store effects)
                                     (dispatch! store nil effects))
               :returns #(do (goes-to! new-scenario)
                             (dispatch!
                              store nil
                              [[:actions/restore-or-preseed-portfolio-optimizer-draft
                                new-scenario]]))}
        coins #(mapv :coin (:universe %))
        look! #(swap! shown conj (coins (get-in @store contracts/draft-path)))]
    (draft-autosave/note-persisted! nil)
    (draft-autosave/install-identity-restore-watcher!
     {:store store :dispatch! dispatch! :route-baseline-state entered})
    (draft-autosave/install-draft-autosave-watcher!
     {:store store
      :baseline-state entered
      :save-draft! (fn [address record]
                     (when saves?
                       (swap! saved assoc address (coins (:draft record))))
                     (js/Promise.resolve saves?))
      :set-timeout-fn (fn [f _delay-ms] (js/setTimeout f 0))
      :clear-timeout-fn js/clearTimeout})
    (dispatch! store nil [[:actions/restore-or-preseed-portfolio-optimizer-draft new-scenario]])
    (swap! store assoc :wallet {:address wallet})
    (-> (reduce (fn [previous step]
                  (-> previous
                      (.then (fn [_] ((get step! step)) (later)))
                      (.then later)
                      (.then look!)))
                (.then (later) look!)
                steps)
        (.then (fn [_]
                 (draft-autosave/note-persisted! nil)
                 {:shown @shown :reads @reads :saved @saved :open (count @requests)})))))

(def ^:private stories
  [["the subaccount that was selected"
    {:remembered subaccount :steps [:owned :edited]}
    {:shown [[] ["SOL"] ["SOL"]] :reads #{subaccount} :saved {subaccount ["SOL"]} :open 0}]
   ["a subaccount that is no longer there"
    {:remembered subaccount :steps [:gone :edited]}
    {:shown [[] ["ETH"] ["ETH"]] :reads #{wallet} :saved {wallet ["ETH"]} :open 0}]
   ["subaccounts that could not be loaded"
    {:remembered subaccount :steps [:fails :edited]}
    {:shown [[] ["ETH"] ["ETH"]] :reads #{wallet} :saved {wallet ["ETH"]} :open 0}]
   ["subaccounts that could be loaded only later"
    {:remembered subaccount :steps [:fails :asked-again :owned :edited]}
    {:shown [[] ["ETH"] ["ETH"] ["SOL"] ["SOL"]]
     :reads #{wallet subaccount}
     :saved {subaccount ["SOL"]}
     :open 0}]
   ["the same after an edit"
    {:remembered subaccount :steps [:fails :edited :asked-again :owned :edited]}
    {:shown [[] ["ETH"] ["ETH"] ["ETH"] ["SOL"] ["SOL"]]
     :reads #{wallet subaccount}
     :saved {wallet ["ETH"] subaccount ["SOL"]}
     :open 0}]
   ["the same while another page is open"
    {:remembered subaccount :steps [:fails :leaves :asked-again :owned :returns :edited]}
    {:shown [[] ["ETH"] ["ETH"] ["ETH"] [] ["SOL"] ["SOL"]]
     :reads #{wallet subaccount}
     :saved {subaccount ["SOL"]}
     :open 0}]
   ["the same while another trader's page is open"
    {:remembered subaccount :steps [:fails :visits-trader :asked-again :owned :returns :edited]}
    {:shown [[] ["ETH"] ["ETH"] ["ETH"] [] ["SOL"] ["SOL"]]
     :reads #{wallet subaccount}
     :saved {subaccount ["SOL"]}
     :open 0}]
   ["the same because the page of the subaccounts asked for them"
    {:remembered subaccount :steps [:fails :opens-subaccounts :owned :returns :edited]}
    {:shown [[] ["ETH"] ["ETH"] [] ["SOL"] ["SOL"]]
     :reads #{wallet subaccount}
     :saved {subaccount ["SOL"]}
     :open 0}]
   ["the same after an edit that could not be saved"
    {:remembered subaccount :steps [:fails :edited :asked-again :owned] :saves? false}
    {:shown [[] ["ETH"] ["ETH"] ["ETH"] ["ETH"]] :reads #{wallet} :saved {} :open 0}]
   ["no subaccount selected"
    {:remembered nil :steps [:asked-again :owned :edited]}
    {:shown (vec (repeat 4 ["ETH"])) :reads #{wallet} :saved {wallet ["ETH"]} :open 0}]
   ["a subaccount the user selects, which takes the draft along"
    {:remembered nil :steps [:asked-again :owned :chosen]}
    {:shown (vec (repeat 4 ["ETH"])) :reads #{wallet} :saved {} :open 0}]
   ["a trader who was spectated, whose draft is taken along"
    {:remembered subaccount
     :spectating? true
     :steps [:stops-spectating :asked-again :owned :edited]}
    {:shown (vec (repeat 5 ["BTC"])) :reads #{trader} :saved {subaccount ["BTC"]} :open 0}]])

(deftest the-account-that-ends-up-shown-gets-its-own-draft-test
  (async done
    (-> (reduce (fn [previous [label story expected]]
                  (.then previous
                         (fn [_]
                           (.then (play story)
                                  #(is (= expected %)
                                       (str label ", wallet known on entry: "
                                            (:wallet-known? story)))))))
                (js/Promise.resolve nil)
                (for [wallet-known? [true false]
                      [label story expected] stories]
                  [label (assoc story :wallet-known? wallet-known?) expected]))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))
