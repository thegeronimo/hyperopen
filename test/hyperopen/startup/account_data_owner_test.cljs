(ns hyperopen.startup.account-data-owner-test
  "Whose data the store holds, told by the real address watcher. While the WebSocket
  is down, a change of account leaves those of the account before in place, and what
  comes for the account shown by then is stored next to them."
  (:require [cljs.test :refer-macros [deftest is testing use-fixtures]]
            [hyperopen.account.context :as account-context]
            [hyperopen.account.surface-arrival :as surface-arrival]
            [hyperopen.platform :as platform]
            [hyperopen.portfolio.optimizer.application.holdings-readiness :as holdings-readiness]
            [hyperopen.portfolio.optimizer.arrived-holdings :as arrived-holdings]
            [hyperopen.portfolio.optimizer.infrastructure.draft-autosave :as draft-autosave]
            [hyperopen.startup.runtime :as startup-runtime]
            [hyperopen.wallet.address-watcher :as watcher]
            [hyperopen.websocket.user-runtime.subscriptions :as user-subscriptions]))

(def ^:private wallet "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
(def ^:private other-account "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

(defn- reset-watcher-state! []
  (reset! @#'hyperopen.wallet.address-watcher/address-watcher-state
          {:handlers []
           :current-address nil
           :watching? false
           :pending-subscription nil
           :ws-connected? false
           :ws-connected-before? false}))

(use-fixtures
  :each
  {:before reset-watcher-state!
   :after reset-watcher-state!})

(defn- open-app!
  "Startup without requests: what comes for an account is written by the tests.
  `install-first!` gets the store before the address watcher does."
  ([path] (open-app! path (fn [_])))
  ([path install-first!]
   (reset-watcher-state!)
   (let [store (atom {:wallet {:address wallet}
                      :account-context {:subaccounts {:rows [{:sub-account-user other-account
                                                              :master wallet
                                                              :name "Desk A"}]}}
                      :router {:path path}
                      :portfolio {:optimizer {:draft nil}}})
         deps {:store store
               :startup-runtime (atom (startup-runtime/default-startup-runtime-state))
               :local-storage-get (constantly nil)
               :log-fn (fn [& _] nil)
               :start-watching! watcher/start-watching!
               :stop-watching! watcher/stop-watching!
               :add-handler! watcher/add-handler!
               :remove-handler! watcher/remove-handler!
               :sync-current-address! watcher/sync-current-address!
               :create-user-handler (fn [& _]
                                      (user-subscriptions/create-user-handler
                                       (fn [_] nil) (fn [_] nil)))}]
     (install-first! store)
     (startup-runtime/install-address-handlers!
      (assoc deps
             :bootstrap-account-data!
             #(startup-runtime/bootstrap-account-data! (assoc deps :address %))
             :start-visible-account-surfaces!
             #(startup-runtime/start-visible-account-surfaces! (assoc deps :address %))))
     store)))

(defn- answered!
  "All of the shown account has been answered."
  [store]
  (let [arrived (arrived-holdings/with-arrived-holdings {})]
    (doseq [part arrived-holdings/awaited-parts]
      (arrived-holdings/arrives! store arrived part))))

(defn- arrived?
  [store]
  (let [answers [(surface-arrival/account-answered? @store)
                 (holdings-readiness/arrived? @store)
                 (not (holdings-readiness/positions-missing? @store []))]]
    (is (apply = answers))
    (first answers)))

(def ^:private ways-to-another-account
  {"another wallet" #(assoc-in % [:wallet :address] other-account)
   "a subaccount" #(assoc-in % [:account-context :subaccounts :selected-address] other-account)
   "Spectate Mode" #(assoc-in % [:account-context :spectate-mode]
                              {:active? true :address other-account})
   "a trader's page" #(assoc-in % [:router :path] (str "/portfolio/trader/" other-account))})

(defn- without-timers
  [f]
  (with-redefs [platform/set-timeout! (fn [& _] :timer)]
    (f)))

(deftest data-of-the-account-before-do-not-count-for-the-one-shown-now-test
  (without-timers
    (fn []
      (doseq [path ["/portfolio" "/trade" "/portfolio/optimize/new"]
              [way leave] ways-to-another-account]
        (testing (str path ", " way)
          (let [store (open-app! path)
                leave! #(swap! store leave)
                return! (let [home (select-keys @store [:wallet :account-context :router])]
                          #(swap! store merge home))]
            (watcher/on-websocket-connected!)
            (is (false? (arrived? store)))
            (answered! store)
            (is (true? (arrived? store)))
            (testing "- connected"
              (leave!)
              (is (= other-account (account-context/effective-account-address @store)))
              (is (false? (arrived? store)))
              (answered! store)
              (is (true? (arrived? store)))
              (return!)
              (is (false? (arrived? store)))
              (answered! store)
              (is (true? (arrived? store))))
            (testing "- during an outage"
              (watcher/on-websocket-disconnected!)
              (is (true? (arrived? store)) "the account shown is still the same")
              (leave!)
              (is (false? (arrived? store)))
              (answered! store)
              (is (false? (arrived? store)) "in the places of the account before")
              (return!)
              (is (false? (arrived? store)) "what is there may belong to the other one")
              (answered! store)
              (is (false? (arrived? store))))
            (testing "- connected again"
              (watcher/on-websocket-connected!)
              (is (false? (arrived? store)) "it is asked for anew")
              (is (nil? (get-in @store [:webdata2 :clearinghouseState])))
              (answered! store)
              (is (true? (arrived? store))))))))))

(deftest a-change-that-keeps-the-account-keeps-its-data-test
  (without-timers
    (fn []
      (let [store (open-app! "/portfolio")
            open-page! #(swap! store assoc-in [:router :path] %)]
        (watcher/on-websocket-connected!)
        (answered! store)
        (watcher/on-websocket-disconnected!)
        (open-page! (str "/portfolio/trader/" wallet))
        (is (true? (arrived? store)) "the wallet's own account as a trader's page")
        (open-page! "/portfolio")
        (is (true? (arrived? store)))
        (watcher/on-websocket-connected!)
        (is (true? (arrived? store)))))))

(deftest without-an-account-nothing-is-waited-for-test
  (without-timers
    (fn []
      (doseq [outage? [false true]]
        (testing (if outage? "during an outage" "connected")
          (let [store (open-app! "/portfolio")]
            (watcher/on-websocket-connected!)
            (answered! store)
            (when outage?
              (watcher/on-websocket-disconnected!))
            (swap! store assoc-in [:wallet :address] nil)
            (is (true? (surface-arrival/account-answered? @store)))
            (swap! store assoc-in [:wallet :address] wallet)
            (is (false? (arrived? store)))
            (when outage?
              (watcher/on-websocket-connected!)
              (is (false? (arrived? store))))
            (answered! store)
            (is (true? (arrived? store)))))))))

(deftest data-nobody-noted-an-account-for-count-for-the-one-shown-test
  (let [store (atom {:wallet {:address wallet}})]
    (answered! store)
    (is (true? (arrived? store)))
    (swap! store surface-arrival/forget-owner)
    (is (false? (arrived? store)))))

(deftest the-optimizer-is-not-filled-from-another-accounts-data-during-an-outage-test
  (without-timers
    (fn []
      (doseq [optimizer-first? [true false]
              [way leave] (dissoc ways-to-another-account "a trader's page")]
        (testing (str way (when optimizer-first? ", optimizer watching before the address is"))
          (let [asked (atom [])
                watch! (fn [store]
                         (let [deps {:store store
                                     :dispatch! (fn [& _]
                                                  (swap! asked conj (holdings-readiness/arrived? @store)))}]
                           (draft-autosave/install-holdings-preseed-watcher! deps)
                           (draft-autosave/install-identity-restore-watcher! deps)))
                taken! #(let [taken @asked] (reset! asked []) taken)
                store (if optimizer-first?
                        (open-app! "/portfolio/optimize/new" watch!)
                        (doto (open-app! "/portfolio/optimize/new") watch!))
                home (select-keys @store [:wallet :account-context :router])]
            (watcher/on-websocket-connected!)
            (answered! store)
            (is (= [true] (taken!)) "filled once")
            (watcher/on-websocket-disconnected!)
            (swap! store leave)
            (answered! store)
            (swap! store merge home)
            (answered! store)
            (is (= [false false] (taken!)) "asked at each change of account, never with holdings")
            (watcher/on-websocket-connected!)
            (is (= [] (taken!)))
            (answered! store)
            (is (= [true] (taken!)) "filled once from the account shown")))))))
