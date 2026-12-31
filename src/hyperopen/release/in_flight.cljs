(ns hyperopen.release.in-flight
  "Whether this tab is sending something that a refresh could cut off. Most of
  it is noted in `:account-requests`; the rest marks its own state. A funding
  request leaves no mark once its dialog is closed, except for a HyperEVM move.")

(def ^:private sending-ladder-ops
  "The other ladder operations only read."
  #{:place :cancel :repair :replace-cancel :replace-confirm})

(defn- account-request-under-way?
  [state]
  (some (comp some? :since-ms) (vals (:account-requests state))))

(defn- form-submitting?
  [state]
  (or (get-in state [:order-form-runtime :submitting?])
      (get-in state [:funding-ui :modal :submitting?])
      (get-in state [:api-wallets-ui :modal :submitting?])
      (get-in state [:account-context :subaccounts :transfer-submitting?])
      (some true? (vals (get-in state [:staking-ui :submitting])))))

(defn- cancelling?
  [state]
  (seq (get-in state [:orders :pending-cancel-oids])))

(defn- wallet-asked?
  [state]
  (contains? #{:approving :unlocking} (get-in state [:wallet :agent :status])))

(defn- hyperevm-move-running?
  [state]
  (some (comp #{:running} :status) (vals (get-in state [:hyperevm :in-flight]))))

(defn- ladder-sending?
  [state]
  (some (fn [[[op] busy?]]
          (and (true? busy?) (contains? sending-ladder-ops op)))
        (get-in state [:vol-range :execution :busy])))

(defn sending?
  [state]
  (boolean (or (account-request-under-way? state)
               (form-submitting? state)
               (cancelling? state)
               (wallet-asked? state)
               (hyperevm-move-running? state)
               (ladder-sending? state))))
