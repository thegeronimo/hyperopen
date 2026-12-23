(ns hyperopen.subaccounts.saved-selection
  "The subaccount a wallet had selected last, as the browser remembers it. It is
  selected again once the wallet's subaccounts are loaded; until then the
  wallet's own account is shown."
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.subaccounts.actions :as subaccounts-actions]))

(def ^:private awaited-by-path
  [:account-context :subaccounts :awaited-by])

(defn saved-address
  [owner-address local-storage-get]
  (account-context/normalize-address
   (local-storage-get (subaccounts-actions/selected-subaccount-storage-key owner-address))))

(defn- settled?
  "True once the subaccounts of `owner-address` are loaded, or could not be."
  [state owner-address]
  (let [{:keys [selection-loaded? loaded-for-owner]}
        (get-in state [:account-context :subaccounts])]
    (and (true? selection-loaded?)
         (= owner-address loaded-for-owner))))

(defn pending?
  "True for the wallet's own account `address` while a saved subaccount waits to
  replace it."
  [state address local-storage-get]
  (and (some? address)
       (nil? (account-context/trader-portfolio-address state))
       (not (account-context/spectate-mode-active? state))
       (not (settled? state address))
       (some? (saved-address address local-storage-get))))

(defn note-pending
  "Notes in `state` whether `address` is `pending?`, for `awaited?`."
  [state address pending?]
  (let [awaited-by (when pending? address)]
    (cond-> state
      (not= awaited-by (get-in state awaited-by-path))
      (assoc-in awaited-by-path awaited-by))))

(defn awaited?
  "`pending?` for the shown account, as far as it was noted. Needs no access to
  the browser's memory."
  [state]
  (let [address (account-context/effective-account-address state)]
    (and (some? address)
         (= address (get-in state awaited-by-path))
         (not (settled? state address)))))

(defn replaced-late?
  "True when the change from `old-state` to `new-state` put a wallet's saved
  subaccount in the place of its own account, though the wallet had counted as
  settled: an earlier request for its subaccounts had failed. False for a
  subaccount the user chose, whose rows were there before."
  [old-state new-state]
  (let [rows #(get-in % [:account-context :subaccounts :rows])
        wallet (account-context/owner-address new-state)]
    (and (not (identical? (rows old-state) (rows new-state)))
         (settled? old-state wallet)
         (= wallet (account-context/active-trading-account-address old-state))
         (not= wallet (account-context/active-trading-account-address new-state)))))
