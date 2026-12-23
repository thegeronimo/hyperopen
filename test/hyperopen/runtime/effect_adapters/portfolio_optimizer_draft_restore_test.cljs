(ns hyperopen.runtime.effect-adapters.portfolio-optimizer-draft-restore-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.portfolio.optimizer.contracts :as contracts]
            [hyperopen.portfolio.optimizer.defaults :as optimizer-defaults]
            [hyperopen.runtime.effect-adapters.portfolio-optimizer-scenarios :as scenario-effects]
            [hyperopen.subaccounts.saved-selection :as saved-selection]
            [hyperopen.test-support.async :as async-support]))

(def ^:private own-address
  "0x1111111111111111111111111111111111111111")

(def ^:private other-address
  "0x2222222222222222222222222222222222222222")

(def ^:private trader-page
  (str "/portfolio/trader/" other-address))

(def ^:private on-new-scenario
  {:router {:path "/portfolio/optimize/new"}
   :wallet {:address own-address}})

(def ^:private saved-draft
  {:draft (optimizer-defaults/default-draft)})

(def ^:private restores-the-draft
  [[:actions/hydrate-portfolio-optimizer-draft saved-draft]])

(def ^:private fills-in-holdings
  [[:actions/set-portfolio-optimizer-universe-from-current]])

(defn- goes-to
  [path]
  #(assoc-in % [:router :path] path))

(defn- actions-of-restore
  "The actions that follow a restore started in `state`, when `meanwhile` happens
   while the saved draft is read. `read-result` is what the read finds."
  [{:keys [state meanwhile read-result]
    :or {state on-new-scenario
         meanwhile identity}}]
  (let [store (atom state)
        dispatched* (atom [])]
    (.then (scenario-effects/restore-portfolio-optimizer-draft-effect
            {:load-draft! (fn [_address]
                            (swap! store meanwhile)
                            (if (= :fails read-result)
                              (js/Promise.reject (js/Error. "unreadable"))
                              (js/Promise.resolve read-result)))
             :dispatch! (fn [_store _ctx actions]
                          (swap! dispatched* into actions))}
            store
            nil)
           (fn [_] @dispatched*))))

(defn- check-cases
  [cases done]
  (-> (js/Promise.all
       (into-array
        (map (fn [[label expected restore]]
               (.then (actions-of-restore restore)
                      (fn [actions] (is (= expected actions) label))))
             cases)))
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(deftest an-open-optimizer-page-gets-its-draft-or-the-holdings-test
  (async done
    (check-cases
     [["a saved draft" restores-the-draft {:read-result saved-draft}]
      ["nothing saved" fills-in-holdings {:read-result nil}]
      ["an unreadable draft" fills-in-holdings {:read-result :fails}]
      ["another optimizer page meanwhile" restores-the-draft
       {:read-result saved-draft :meanwhile (goes-to "/portfolio/optimize/draft")}]]
     done)))

(deftest a-page-that-was-left-gets-nothing-test
  (async done
    (check-cases
     (for [[label restore]
           {"left for a trader's page" {:meanwhile (goes-to trader-page)}
            "left for the own portfolio" {:meanwhile (goes-to "/portfolio")}
            "left before the read began" {:state ((goes-to trader-page) on-new-scenario)}
            "another account shown" {:meanwhile #(assoc-in % [:wallet :address] other-address)}
            "edited" {:meanwhile #(assoc-in % contracts/draft-path
                                            (assoc (optimizer-defaults/default-draft)
                                                   :universe [{:instrument-id "perp:BTC"}]))}}
           read-result [saved-draft nil :fails]]
       [(str label ", read: " (if (map? read-result) "saved draft" (pr-str read-result)))
        []
        (assoc restore :read-result read-result)])
     done)))

(deftest nothing-is-read-while-a-saved-subaccount-may-replace-the-account-test
  (async done
    (let [reads (atom [])
          reader (fn [record]
                   (fn [address]
                     (swap! reads conj [record address])
                     (js/Promise.resolve nil)))
          store (atom on-new-scenario)
          restore! (fn [waits-for]
                     (scenario-effects/restore-portfolio-optimizer-draft-effect
                      {:load-draft! (reader :draft)
                       :load-history-cache! (reader :history)
                       :dispatch! (fn [_store _ctx actions]
                                    (swap! reads into actions))
                       :saved-subaccount-pending? (fn [state address]
                                                    (= waits-for [state address]))}
                      store
                      nil))]
      (-> (restore! [on-new-scenario own-address])
          (.then (fn [_]
                   (is (= [[:effects/api-load-subaccounts]] @reads)
                       "what it waits for is asked for")
                   (is (saved-selection/awaited? @store))
                   (reset! reads [])
                   (restore! nil)))
          (.then (fn [_]
                   (is (= (into #{[:history own-address] [:draft own-address]} fills-in-holdings)
                          (set @reads)))
                   (is (not (saved-selection/awaited? @store)))
                   (done)))
          (.catch (async-support/unexpected-error done))))))
