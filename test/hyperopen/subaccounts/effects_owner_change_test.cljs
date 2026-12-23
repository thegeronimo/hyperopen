(ns hyperopen.subaccounts.effects-owner-change-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.account.context :as account-context]
            [hyperopen.subaccounts.actions :as actions]
            [hyperopen.subaccounts.effects :as effects]
            [hyperopen.test-support.async :as async-support]))

(def ^:private wallet-a "0x1111111111111111111111111111111111111111")
(def ^:private wallet-b "0x2222222222222222222222222222222222222222")

(def ^:private subaccount-of
  {wallet-a "0x3333333333333333333333333333333333333333"
   wallet-b "0x4444444444444444444444444444444444444444"})

(defn- load!
  "Loads the subaccounts of the shown wallet. Returns a function that answers the
  request and a promise of the end."
  [store]
  (let [request (atom nil)
        done (effects/load-subaccounts!
              {:store store
               :local-storage-get (into {}
                                        (map (fn [[wallet subaccount]]
                                               [(actions/selected-subaccount-storage-key wallet)
                                                subaccount]))
                                        subaccount-of)
               :request-sub-accounts! (fn [wallet _opts]
                                        (js/Promise.
                                         (fn [resolve reject]
                                           (reset! request {:wallet wallet
                                                            :resolve resolve
                                                            :reject reject}))))})]
    (fn answer! [outcome]
      (let [{:keys [wallet resolve reject]} @request]
        (if (= :fails outcome)
          (reject (js/Error. "HTTP 429"))
          (resolve [{:sub-account-user (get subaccount-of wallet) :master wallet}])))
      done)))

(defn- subaccounts
  [store]
  (select-keys (get-in @store [:account-context :subaccounts])
               [:status :loaded-for-owner :selected-address :selection-loaded? :error]))

(defn- loaded-for
  [wallet]
  {:status :loaded
   :loaded-for-owner wallet
   :selected-address (get subaccount-of wallet)
   :selection-loaded? true
   :error nil})

(defn- failed-for
  [wallet]
  {:status :error
   :loaded-for-owner wallet
   :selected-address nil
   :selection-loaded? true
   :error "HTTP 429"})

(deftest an-answer-for-a-wallet-that-was-left-changes-nothing-test
  (async done
    (-> (js/Promise.all
         (into-array
          (for [late-outcome [:arrives :fails]
                [outcome expected] [[:arrives (loaded-for wallet-b)]
                                    [:fails (failed-for wallet-b)]]]
            (let [store (atom {:router {:path "/portfolio"}
                               :wallet {:address wallet-a}
                               :account-context (account-context/default-account-context-state)})
                  answer-for-a! (load! store)]
              (swap! store assoc-in [:wallet :address] wallet-b)
              (let [answer-for-b! (load! store)]
                (-> (answer-for-b! outcome)
                    (.then (fn [_]
                             (is (= expected (subaccounts store)) (str outcome))
                             (answer-for-a! late-outcome)))
                    (.then (fn [_]
                             (is (= expected (subaccounts store))
                                 (str outcome ", then the first one: " late-outcome))))))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(defn- open-subaccounts-page!
  "Does what entering the page writes at once. Returns the rest of its effects."
  [store]
  (let [effects (actions/load-subaccounts-route @store "/subAccounts")]
    (doseq [[effect path-values] effects
            :when (= :effects/save-many effect)
            [path value] path-values]
      (swap! store assoc-in path value))
    (remove #(= :effects/save-many (first %)) effects)))

(deftest rows-already-loaded-stay-when-a-later-answer-for-them-is-dropped-test
  (async done
    (let [loaded {:status :loaded :loaded-for-owner wallet-a :rows [{:name "Desk"}]}
          store (atom {:router {:path "/subAccounts"}
                       :wallet {:address wallet-a}
                       :account-context {:subaccounts loaded}})
          answer! (load! store)]
      (swap! store assoc-in [:wallet :address] wallet-b)
      (-> (answer! :fails)
          (.then (fn [_]
                   (is (= loaded (select-keys (get-in @store [:account-context :subaccounts])
                                              (keys loaded))))
                   (done)))
          (.catch (async-support/unexpected-error done))))))

(deftest the-page-asks-again-for-a-wallet-whose-answer-came-while-another-was-shown-test
  (async done
    (-> (js/Promise.all
         (into-array
          (for [late-outcome [:arrives :fails]]
            (let [store (atom {:router {:path "/subAccounts"}
                               :wallet {:address wallet-a}
                               :account-context (account-context/default-account-context-state)})
                  asks-for-the-list [[:effects/api-load-subaccounts]]]
              (is (= asks-for-the-list (open-subaccounts-page! store)))
              (is (= [] (open-subaccounts-page! store)) "one request is enough")
              (let [answer-for-a! (load! store)]
                (swap! store assoc-in [:wallet :address] wallet-b)
                (-> (answer-for-a! late-outcome)
                    (.then (fn [_]
                             (swap! store assoc-in [:wallet :address] wallet-a)
                             (is (= asks-for-the-list (open-subaccounts-page! store))
                                 (str late-outcome))))))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))

(deftest an-answer-for-a-wallet-that-was-left-does-not-end-the-loading-for-the-next-test
  (async done
    (-> (js/Promise.all
         (into-array
          (for [late-outcome [:arrives :fails]]
            (let [store (atom {:router {:path "/subAccounts"}
                               :wallet {:address wallet-a}
                               :account-context (account-context/default-account-context-state)})
                  answer-for-a! (load! store)]
              (swap! store assoc-in [:wallet :address] wallet-b)
              (open-subaccounts-page! store)
              (.then (answer-for-a! late-outcome)
                     (fn [_]
                       (is (= [:loading wallet-b]
                              ((juxt :status :loaded-for-owner) (subaccounts store)))
                           (str late-outcome))))))))
        (.then (fn [_] (done)))
        (.catch (async-support/unexpected-error done)))))
