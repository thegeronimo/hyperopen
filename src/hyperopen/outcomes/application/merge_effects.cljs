(ns hyperopen.outcomes.application.merge-effects
  "Effect interpreter for `:effects/api-submit-outcome-merge`: signs and posts
   the `userOutcome` merge action through the agent session, then updates the
   ticket and reloads the account's balances."
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.account.requests :as account-requests]
            [hyperopen.outcomes.application.merge-submission :as submission]))

(defn- text-or
  [fallback value]
  (or (not-empty (str/trim (str value)))
      fallback))

(defn api-submit-outcome-merge!
  [{:keys [store request dispatch! submit-outcome-merge!
           exchange-response-error runtime-error-message show-toast!]
    :or {show-toast! (fn [_store _kind _message] nil)}}]
  (let [state @store
        owner (account-context/owner-address state)
        vault-address (account-context/exchange-vault-address state)
        refresh-address (or (account-context/effective-account-address state) owner)
        {:keys [action pairs]} request
        noted (submission/for-open-ticket state request)
        not-ready (or (not-empty (account-context/mutations-blocked-message state))
                      (when (nil? owner) "Connect your wallet first.")
                      (when-not (map? action) "Nothing to submit."))
        read-account-again! #(dispatch! store nil [[:actions/load-user-data refresh-address]])
        fail! (fn [message]
                (swap! store submission/not-carried-out noted message)
                (show-toast! store :error message))]
    (swap! store submission/note-request noted)
    (if not-ready
      (do
        (swap! store submission/not-carried-out noted not-ready)
        (js/Promise.resolve nil))
      (.then (submit-outcome-merge! store owner action
                                    (cond-> {} vault-address (assoc :vault-address vault-address)))
             (fn [resp]
               (if (= "ok" (:status resp))
                 (do
                   (swap! store submission/succeeded noted)
                   (show-toast! store :success (str "Merged " pairs (if (= 1 pairs) " pair." " pairs.")))
                   (read-account-again!))
                 (fail! (str "Merge failed: "
                             (text-or "Unknown exchange error" (exchange-response-error resp)))))
               resp)
             (fn [err]
               (let [message (account-requests/failure-text
                              "Merge failed: "
                              (text-or "Unknown runtime error" (runtime-error-message err))
                              err)]
                 (if (account-requests/outcome-unknown? err)
                   (do
                     (swap! store submission/outcome-unknown noted message)
                     (show-toast! store :error
                                  (account-requests/unconfirmed-notice "Merge" message))
                     (read-account-again!))
                   (fail! message))
                 nil))))))
