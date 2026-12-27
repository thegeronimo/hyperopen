(ns hyperopen.api.trading.wallet-requests
  "Remembers the wallet-signed requests that are under way, so that each is carried out
  once.

  Every signature needs its own approval in the wallet, and an approval that is still
  open cannot be taken back. The first signature for a request is sent, and any other
  one for the same request is dropped. A signed request that got no clear answer is
  kept, and is sent again in place of a newly signed one."
  (:require [hyperopen.api.trading.http :as http]))

(defonce ^:private requests* (atom {}))

(defn reset-requests!
  []
  (reset! requests* {}))

(defn request-key
  [address action]
  [(http/normalize-address address) action])

(defn begin!
  "Returns {:sending? true} while the same request is on its way, {:signed kept} for one
  that got no clear answer before, else {:token t} for one that has to be signed."
  [key]
  (let [{:keys [stage signed]} (get @requests* key)]
    (case stage
      :sending {:sending? true}
      :unanswered {:signed signed}
      (let [token (js-obj)]
        (swap! requests* update key
               (fn [request]
                 {:stage :signing
                  :tokens (conj (or (:tokens request) #{}) token)}))
        {:token token}))))

(defn signature-wanted?
  [key token]
  (contains? (:tokens (get @requests* key)) token))

(defn abandon-signature!
  [key token]
  (when (signature-wanted? key token)
    (let [tokens (disj (:tokens (get @requests* key)) token)]
      (if (seq tokens)
        (swap! requests* assoc key {:stage :signing :tokens tokens})
        (swap! requests* dissoc key))))
  nil)

(defn mark-sending!
  [key]
  (swap! requests* assoc key {:stage :sending})
  nil)

(defn keep-unanswered!
  [key signed]
  (swap! requests* assoc key {:stage :unanswered :signed signed})
  nil)

(defn finish!
  [key]
  (swap! requests* dissoc key)
  nil)
