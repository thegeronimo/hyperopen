(ns hyperopen.subaccounts.create-once-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.account.requests :as requests]
            [hyperopen.subaccounts.actions :as actions]
            [hyperopen.subaccounts.effects :as effects]
            [hyperopen.test-support.async :as async-support]
            [hyperopen.test-support.exchange :as exchange]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.test-support.press :as press]
            [hyperopen.views.subaccounts-view :as view]))

(def ^:private owner exchange/owner-address)
(def ^:private desk "0x2222222222222222222222222222222222222222")
(def ^:private other-desk "0x3333333333333333333333333333333333333333")

(def ^:private unknown-outcome-message
  "No clear answer from the exchange. This may have gone through. Check your account before sending it again.")

(def ^:private page
  {:wallet {:address owner}
   :account-context {:subaccounts {:status :loaded
                                   :loaded-for-owner owner
                                   :rows []
                                   :create-popover-open? true
                                   :create-name "Desk"}}})

(def ^:private created-row
  {:name "Desk" :master owner :sub-account-user desk})

(defn- subaccounts
  [store k]
  (get-in @store [:account-context :subaccounts k]))

(defn- confirm-label
  [store]
  (some-> (view/subaccounts-view @store)
          (hiccup/find-by-data-role "subaccounts-create-submit")
          hiccup/collect-strings
          first))

(defn- handlers
  [{:keys [toasts list-answer] :as deps}]
  {:effects/api-create-subaccount
   (fn [_ store request]
     (effects/create-subaccount!
      (merge {:store store
              :request request
              :show-toast! (fn [_ kind message] (some-> toasts (swap! conj [kind message])))
              :load-subaccounts! (fn [_]
                                   (effects/load-subaccounts!
                                    {:store store
                                     :request-sub-accounts! (fn [_ _]
                                                              (or list-answer
                                                                  (js/Promise.resolve [created-row])))
                                     :local-storage-get (constantly nil)}))}
             (select-keys deps [:create-sub-account!]))))})

(defn- press-confirm!
  [store handlers*]
  (first (press/press! store handlers* actions/submit-create-subaccount)))

(defn- finish
  [done promise]
  (-> promise
      (.then (fn [_] (done)))
      (.catch (async-support/unexpected-error done))))

(deftest a-second-press-creates-nothing-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:ok] :state page}
      (fn [{:keys [store carried-out]}]
        (let [handlers* (handlers {})
              run (press-confirm! store handlers*)]
          (is (= [] (actions/submit-create-subaccount @store)))
          (press-confirm! store handlers*)
          (.then run
                 (fn [_]
                   (is (= 1 (count @carried-out)))
                   (is (false? (subaccounts store :creating?)))))))))))

(deftest a-form-that-waits-for-an-answer-creates-nothing-test
  (is (= [] (actions/submit-create-subaccount
             (assoc-in page [:account-context :subaccounts :creating?] true)))))

(deftest a-form-opened-again-waits-until-the-list-is-fresh-test
  (async done
    (let [list-answer (press/answer-later)]
      (finish
       done
       (exchange/with-exchange
        {:script [:ok] :state page}
        (fn [{:keys [store carried-out]}]
          (let [handlers* (handlers {:list-answer (:promise list-answer)})
                run (press-confirm! store handlers*)]
            (-> (press/soon #(false? (subaccounts store :creating?)))
                (.then (fn [_]
                         (press/press! store {} actions/open-create-popover)
                         (press/press! store {} actions/set-subaccount-form-field :create-name "Desk")
                         (is (= "Creating..." (confirm-label store)))
                         (is (= [] (actions/submit-create-subaccount @store))
                             "The new subaccount is not in the list yet.")
                         ((:resolve! list-answer) [created-row])
                         run))
                (.then (fn [_]
                         (is (= "Confirm" (confirm-label store)))
                         (is (= [created-row] (subaccounts store :rows)))
                         (is (= 1 (count @carried-out)))))))))))))

(deftest a-list-that-comes-late-holds-the-form-up-only-for-seconds-test
  (async done
    (finish
     done
     (exchange/in-order
      (fn [[script message]]
        (let [list-answer (press/answer-later)]
          (exchange/with-exchange
           {:script script :state page}
           (fn [{:keys [store]}]
             (.then (press-confirm! store (handlers {:list-answer (:promise list-answer)}))
                    (fn [_]
                      (press/press! store {} actions/open-create-popover)
                      (is (= "Confirm" (confirm-label store)))
                      (is (= [] (subaccounts store :rows)))
                      (press/press! store {} actions/close-create-popover)
                      (swap! store assoc-in [:account-context :subaccounts :error] nil)
                      ((:resolve! list-answer) [created-row])
                      (.then (press/soon #(= [created-row] (subaccounts store :rows)))
                             (fn [there?]
                               (is (true? there?))
                               (is (= message (subaccounts store :error)))))))))))
      [[[:ok] nil]
       [[:lost] unknown-outcome-message]]))))

(deftest a-lost-answer-reads-the-list-again-and-is-not-called-failed-test
  (async done
    (let [toasts (atom [])]
      (finish
       done
       (exchange/with-exchange
        {:script [:lost] :state page}
        (fn [{:keys [store carried-out]}]
          (.then (press-confirm! store (handlers {:toasts toasts}))
                 (fn [_]
                   (is (= 1 (count @carried-out)))
                   (is (= [created-row] (subaccounts store :rows)))
                   (is (= unknown-outcome-message (subaccounts store :error)))
                   (is (= [[:error (requests/unconfirmed-notice "New subaccount"
                                                                unknown-outcome-message)]]
                          @toasts))
                   (is (false? (subaccounts store :creating?)))
                   (is (false? (subaccounts store :create-popover-open?))
                       "The list shows whether it went through.")))))))))

(deftest a-refusal-keeps-the-form-open-test
  (async done
    (finish
     done
     (exchange/with-exchange
      {:script [:refused] :state page}
      (fn [{:keys [store]}]
        (.then (press-confirm! store (handlers {}))
               (fn [_]
                 (is (= "Insufficient margin." (subaccounts store :error)))
                 (is (true? (subaccounts store :create-popover-open?)))
                 (is (= "Desk" (subaccounts store :create-name)))
                 (is (= "Confirm" (confirm-label store))))))))))

(deftest a-late-answer-leaves-the-form-of-another-wallet-alone-test
  (async done
    (let [creation (press/answer-later)
          store (atom page)
          run (press-confirm! store (handlers {:create-sub-account! (fn [& _] (:promise creation))}))]
      (swap! store assoc
             :wallet {:address "0x4444444444444444444444444444444444444444"}
             :account-context {:subaccounts {:create-popover-open? true :create-name "Mine"}})
      ((:resolve! creation) {:status "ok"})
      (finish
       done
       (.then run
              (fn [_]
                (is (true? (subaccounts store :create-popover-open?)))
                (is (= "Mine" (subaccounts store :create-name)))))))))

(deftest a-lost-answer-is-not-told-to-another-wallet-test
  (async done
    (let [list-answer (press/answer-later)
          store (atom page)
          run (press-confirm! store (handlers {:list-answer (:promise list-answer)
                                               :create-sub-account!
                                               (fn [& _]
                                                 (js/Promise.reject
                                                  (ex-info unknown-outcome-message
                                                           {:delivery :unknown})))}))]
      (finish
       done
       (-> (press/soon #(= unknown-outcome-message (subaccounts store :error)))
           (.then (fn [told?]
                    (is (true? told?))
                    (swap! store assoc
                           :wallet {:address "0x4444444444444444444444444444444444444444"}
                           :account-context {:subaccounts {:rows []}})
                    ((:resolve! list-answer) [created-row])
                    run))
           (.then (fn [_]
                    (is (nil? (subaccounts store :error))))))))))

(deftest a-late-answer-to-a-new-name-leaves-another-rename-alone-test
  (async done
    (let [answer (press/answer-later)
          store (atom (assoc-in page [:account-context :subaccounts :rows]
                                [created-row
                                 (assoc created-row :name "Other" :sub-account-user other-desk)]))
          handler (fn [_ store* request]
                    (effects/rename-subaccount!
                     {:store store*
                      :request request
                      :modify-sub-account! (fn [& _] (:promise answer))
                      :load-subaccounts! (fn [_] (js/Promise.resolve nil))}))
          _ (press/press! store {} actions/start-rename-subaccount desk)
          [run] (press/press! store {:effects/api-rename-subaccount handler}
                              actions/submit-rename-subaccount desk)]
      (press/press! store {} actions/start-rename-subaccount other-desk)
      ((:resolve! answer) {:status "ok"})
      (finish
       done
       (.then run
              (fn [_]
                (is (= other-desk (subaccounts store :renaming-address)))
                (is (= "Other" (subaccounts store :rename-name)))))))))

(deftest only-the-same-new-name-waits-for-the-answer-test
  (async done
    (let [answer (press/answer-later)
          names (atom [])
          store (atom (assoc-in page [:account-context :subaccounts :rows] [created-row]))
          handlers* {:effects/api-rename-subaccount
                     (fn [_ store* request]
                       (effects/rename-subaccount!
                        {:store store*
                         :request request
                         :modify-sub-account! (fn [_ _ _ new-name]
                                                (swap! names conj new-name)
                                                (:promise answer))
                         :load-subaccounts! (fn [_] (js/Promise.resolve nil))}))}
          press-with-name! (fn [new-name]
                             (press/press! store {} actions/set-subaccount-form-field :rename-name new-name)
                             (first (press/press! store handlers* actions/submit-rename-subaccount desk)))
          run (press-with-name! "Ops")]
      (is (nil? (press-with-name! "Ops")))
      (press-with-name! "Desk 2")
      (is (= ["Ops" "Desk 2"] @names))
      ((:resolve! answer) {:status "ok"})
      (finish done run))))

(deftest a-lost-answer-to-a-new-name-reads-the-list-again-test
  (async done
    (let [toasts (atom [])
          renamed (assoc created-row :name "Ops")]
      (finish
       done
       (exchange/with-exchange
        {:script [:lost]
         :state (-> page
                    (assoc-in [:account-context :subaccounts :rows] [created-row])
                    (assoc-in [:account-context :subaccounts :rename-name] "Ops"))}
        (fn [{:keys [store]}]
          (let [handler (fn [_ store* request]
                          (effects/rename-subaccount!
                           {:store store*
                            :request request
                            :show-toast! (fn [_ kind message] (swap! toasts conj [kind message]))
                            :load-subaccounts! (fn [_]
                                                 (effects/load-subaccounts!
                                                  {:store store*
                                                   :request-sub-accounts! (fn [_ _]
                                                                            (js/Promise.resolve [renamed]))
                                                   :local-storage-get (constantly nil)}))}))
                [run] (press/press! store {:effects/api-rename-subaccount handler}
                                    actions/submit-rename-subaccount desk)]
            (.then run
                   (fn [_]
                     (is (= [renamed] (subaccounts store :rows)))
                     (is (= unknown-outcome-message (subaccounts store :error)))
                     (is (= [[:error (requests/unconfirmed-notice "New name"
                                                                  unknown-outcome-message)]]
                            @toasts))
                     (is (nil? (subaccounts store :renaming-address))))))))))))
