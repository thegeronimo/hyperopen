(ns hyperopen.runtime.api-effects
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.api.catalog-request :as catalog-request]
            [hyperopen.api.promise-effects :as promise-effects]))

(defn- apply-when-changed!
  "Reset `store` to `(apply f @store args)` unless that is the state it
   already holds. A catalog result shared by two callers of one in-flight load
   is applied by the first; the second finds nothing new and leaves the store
   and its watchers alone."
  [store f & args]
  (let [state @store
        state* (apply f state args)]
    (when-not (identical? state state*)
      (reset! store state*))))

(defn fetch-asset-selector-markets!
  [{:keys [store
           opts
           request-asset-selector-markets-fn
           begin-asset-selector-load
           apply-spot-meta-success
           apply-asset-selector-success
           apply-asset-selector-error
           after-asset-selector-success!]}]
  (let [opts* (or opts {:phase :full})
        phase (if (= :bootstrap (:phase opts*)) :bootstrap :full)]
    (swap! store begin-asset-selector-load phase)
    (let [request (request-asset-selector-markets-fn store opts*)
          full-token (when (= :full phase)
                       (catalog-request/track-full! store request))
          current? #(or (nil? full-token)
                        (catalog-request/current-full? store full-token))]
      (-> request
          (.then (fn [{:keys [phase spot-meta market-state]}]
                   (when (current?)
                     (when (and apply-spot-meta-success (seq spot-meta))
                       (apply-when-changed! store apply-spot-meta-success spot-meta))
                     (apply-when-changed! store apply-asset-selector-success phase market-state)
                     (when (fn? after-asset-selector-success!)
                       (after-asset-selector-success! store phase market-state)))
                   (:markets market-state)))
          (.catch (fn [err]
                    (when (current?)
                      (swap! store apply-asset-selector-error err))
                    (promise-effects/reject-error err)))))))

(defn- while-shown
  "`apply-fn`, changing nothing once `address` is no longer the account shown."
  [address apply-fn]
  (let [address* (account-context/normalize-address address)]
    (fn [state & args]
      (if (= address* (account-context/effective-account-address state))
        (apply apply-fn state args)
        state))))

(defn load-user-data!
  [{:keys [store
           address
           request-frontend-open-orders!
           request-user-fills!
           apply-open-orders-success
           apply-open-orders-error
           apply-user-fills-success
           apply-user-fills-error
           fetch-and-merge-funding-history!]}]
  (let [address* (or address
                     (account-context/effective-account-address @store))]
    (when address*
      (-> (request-frontend-open-orders! address* {:priority :high})
        (.then (promise-effects/apply-success-and-return
                store
                (while-shown address* apply-open-orders-success)
                nil))
        (.catch (promise-effects/apply-error-and-reject
                 store
                 (while-shown address* apply-open-orders-error))))
      (-> (request-user-fills! address* {:priority :high})
        (.then (promise-effects/apply-success-and-return
                store
                apply-user-fills-success
                address*))
        (.catch (promise-effects/apply-error-and-reject
                 store
                 apply-user-fills-error)))
      (fetch-and-merge-funding-history! store address* {:priority :high}))))
