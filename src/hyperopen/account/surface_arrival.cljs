(ns hyperopen.account.surface-arrival
  "Which parts of the shown account have been answered. A change of account
  empties these places and notes whose data come next as `:account-data-for`.
  While the WebSocket is down, that waits until it is back, and answers for
  whichever account is shown by then are stored next to those of the account
  before: from the first change on, all of them count for nobody. An account that
  owns nothing is an answer as well; a failed request is none."
  (:require [hyperopen.account.context :as account-context]))

(defn venue-surface
  "The perps state of the shown account on the named venue `dex`."
  [dex]
  [:venue dex])

(defn- answer-path
  [surface]
  (case surface
    :abstraction [:account :abstraction-raw]
    :spot [:spot :clearinghouse-state]
    :clearinghouse [:webdata2 :clearinghouseState]
    (when (vector? surface)
      [:perp-dex-clearinghouse (second surface)])))

(defn answered?
  "Whether the place of `surface` is filled, for whichever account it is. False as
  well for a surface without a known place."
  [state surface]
  (if-let [path (answer-path surface)]
    (some? (get-in state path))
    false))

(defn forget-owner
  "Has the answers in `state` count for no account until the next one is noted."
  [state]
  (assoc state :account-data-for :unknown))

(defn account-answered?
  "True once the type, the spot balances and the base perps state of the shown
  account are there. With the prices of its spot tokens they decide what it is
  worth. True when no account is shown."
  [state]
  (let [shown (account-context/effective-account-address state)]
    (or (nil? shown)
        (and (contains? #{nil shown} (:account-data-for state))
             (every? #(answered? state %) [:abstraction :spot :clearinghouse])))))
