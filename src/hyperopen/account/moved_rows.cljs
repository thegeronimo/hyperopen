(ns hyperopen.account.moved-rows
  "Clicks on a list of which a row has just left. A click that was meant for that row
  lands on the one that has taken its place."
  (:require [hyperopen.account.requests :as account-requests]))

(defn moved?
  "Whether a list that showed the rows `before` and shows `after` now has moved under the
  pointer. An empty one had no row that a click could have been meant for."
  [before after]
  (and (boolean (seq before))
       (not= before after)))

(defn moved
  "The `note` about a list, or nil, after its rows moved at `now-ms`."
  [note now-ms]
  (-> note
      (assoc :moved-at-ms now-ms)
      (dissoc :clicked)))

(defn stray-click
  "The note after a click at `now-ms` that landed on `row` but was not meant for it, or
  nil when the click counts. Whoever clicks on and on does so in the same place, so each
  of these clicks moves the time along. A click on yet another row is meant for that one."
  [{:keys [moved-at-ms clicked] :as note} row now-ms]
  (when (and (some-> moved-at-ms (account-requests/moments-ago? now-ms))
             (contains? #{nil row} clicked))
    (assoc note :moved-at-ms now-ms :clicked row)))
