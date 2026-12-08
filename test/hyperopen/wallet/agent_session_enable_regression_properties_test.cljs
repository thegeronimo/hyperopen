(ns hyperopen.wallet.agent-session-enable-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.trading :as trading-api]
            [hyperopen.runtime.action-adapters.wallet :as wallet-adapters]
            [hyperopen.runtime.effect-adapters.wallet :as wallet-effect-adapters]
            [hyperopen.trading-crypto-modules :as trading-crypto-modules]
            [hyperopen.views.header.vm :as header-vm]
            [hyperopen.wallet.agent-lockbox :as agent-lockbox]
            [hyperopen.wallet.agent-runtime :as agent-runtime]
            [hyperopen.wallet.agent-session :as agent-session]))

(def ^:private mainnet-signature-chain-id "0xa4b1")

(def ^:private testnet-signature-chain-id "0x66eee")

(def ^:private max-agent-name-length 16)

(def ^:private device-label-key
  "hyperopen:agent-device-label:v1")

(def ^:private generated-agent-address
  "0x2222222222222222222222222222222222222222")

(def ^:private hex-char-gen
  (gen/elements (vec "0123456789abcdef")))

(def ^:private wallet-address-gen
  (gen/fmap #(str "0x" (apply str %)) (gen/vector hex-char-gen 40)))

(def ^:private environment-gen
  (gen/elements [:absent true false]))

(def ^:private explicit-chain-id-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap #(str "0x" (.toString % 16)) (gen/choose 1 2000000))]))

(def ^:private agent-name-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap str/join (gen/vector gen/char-alphanumeric 1 12))]))

(def ^:private stored-label-gen
  (gen/one-of [(gen/return nil)
               (gen/elements ["" "   " "\t\n"])
               (gen/fmap (fn [[prefix device suffix]] (str prefix " " device "  " suffix))
                         (gen/tuple (gen/elements ["Hyperopen" "hyperopen" "HYPEROPEN"])
                                    (gen/elements ["Device" "device" "DEVICE"])
                                    (gen/fmap str/join (gen/vector gen/char-alphanumeric 1 6))))
               gen/string-ascii
               (gen/fmap str/join (gen/vector (gen/elements [" " "\t" "a" "Z" "9" "-"]) 0 40))]))

(defn- fake-storage []
  (let [entries (atom {})]
    #js {:setItem (fn [k v] (swap! entries assoc (str k) (str v)))
         :getItem (fn [k] (get @entries (str k)))
         :removeItem (fn [k] (swap! entries dissoc (str k)))
         :clear (fn [] (reset! entries {}))}))

(defn- with-fake-local-storage
  [stored-label f]
  (let [original (.-localStorage js/globalThis)
        storage (fake-storage)]
    (when (some? stored-label)
      (.setItem storage device-label-key stored-label))
    (set! (.-localStorage js/globalThis) storage)
    (try
      (f storage)
      (finally
        (set! (.-localStorage js/globalThis) original)))))

(defn- enable-options
  [{:keys [is-mainnet signature-chain-id agent-name storage-mode]}]
  (cond-> {}
    (not= :absent is-mainnet) (assoc :is-mainnet is-mainnet)
    signature-chain-id (assoc :signature-chain-id signature-chain-id)
    agent-name (assoc :agent-name agent-name)
    storage-mode (assoc :storage-mode storage-mode)))

(defn- capturing-approve-agent!
  [captured]
  (fn [_store owner-address action]
    (swap! captured conj {:owner-address owner-address :action action})
    (js/Promise. (fn [_ _]))))

(defn- fake-agent-credentials []
  {:private-key "0x3333333333333333333333333333333333333333333333333333333333333333"
   :agent-address generated-agent-address})

(defn- approvals-sent-by-enable-trading-adapter
  [owner-address options]
  (let [captured (atom [])
        store (atom {:wallet {:address owner-address
                              :agent (agent-session/default-agent-state)}})]
    (with-redefs [trading-crypto-modules/resolved-trading-crypto
                  (fn [] {:create-agent-credentials! fake-agent-credentials})
                  trading-api/approve-agent! (capturing-approve-agent! captured)]
      (wallet-adapters/enable-agent-trading nil store options))
    @captured))

(defn- approvals-sent-by-enable-trading-runtime
  [owner-address options]
  (let [captured (atom [])
        store (atom {:wallet {:address owner-address
                              :agent (agent-session/default-agent-state)}})]
    (agent-runtime/enable-agent-trading!
     {:store store
      :options options
      :create-agent-credentials! fake-agent-credentials
      :now-ms-fn (constantly 1700000000000)
      :ensure-device-label! agent-session/ensure-device-label!
      :default-signature-chain-id-for-environment agent-session/default-signature-chain-id-for-environment
      :build-approve-agent-action agent-session/build-approve-agent-action
      :format-agent-name-with-valid-until agent-session/format-agent-name-with-valid-until
      :approve-agent! (capturing-approve-agent! captured)})
    @captured))

(defn- expected-signature-chain-id
  [is-mainnet explicit-chain-id]
  (or explicit-chain-id
      (if (false? is-mainnet)
        testnet-signature-chain-id
        mainnet-signature-chain-id)))

(defn- approval-signed-for-environment?
  [approvals owner-address is-mainnet explicit-chain-id]
  (let [[{sent-owner :owner-address action :action} & more] approvals]
    (and (empty? more)
         (= owner-address sent-owner)
         (= "approveAgent" (:type action))
         (= generated-agent-address (:agentAddress action))
         (= (if (false? is-mainnet) "Testnet" "Mainnet") (:hyperliquidChain action))
         (= (expected-signature-chain-id is-mainnet explicit-chain-id)
            (:signatureChainId action)))))

(deftest enable-trading-approval-signs-for-the-chain-of-its-environment-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [owner-address wallet-address-gen
                               is-mainnet environment-gen
                               explicit-chain-id explicit-chain-id-gen
                               agent-name agent-name-gen
                               storage-mode (gen/elements [nil :local :session])]
                  (let [options (enable-options {:is-mainnet is-mainnet
                                                 :signature-chain-id explicit-chain-id
                                                 :agent-name agent-name
                                                 :storage-mode storage-mode})]
                    (with-fake-local-storage
                      nil
                      (fn [_]
                        (and (approval-signed-for-environment?
                              (approvals-sent-by-enable-trading-adapter owner-address options)
                              owner-address is-mainnet explicit-chain-id)
                             (approval-signed-for-environment?
                              (approvals-sent-by-enable-trading-runtime owner-address options)
                              owner-address is-mainnet explicit-chain-id)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- device-label-well-formed?
  [label]
  (and (string? label)
       (<= 1 (count label) max-agent-name-length)
       (= label (agent-session/normalize-device-label label))))

(deftest ensured-device-label-fits-agent-name-limit-and-is-stored-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [stored-label stored-label-gen]
                  (with-fake-local-storage
                    stored-label
                    (fn [storage]
                      (let [previous (agent-session/normalize-device-label stored-label)
                            label (agent-session/ensure-device-label!)
                            persisted (.getItem storage device-label-key)
                            again (agent-session/ensure-device-label!)]
                        (and (device-label-well-formed? label)
                             (= label persisted again)
                             (if previous
                               (= previous label)
                               (str/starts-with? label "Hyperopen "))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest enable-trading-without-agent-name-sends-device-label-within-limit-property-test
  (let [result (tc/quick-check
                120
                (prop/for-all [owner-address wallet-address-gen
                               stored-label stored-label-gen
                               is-mainnet environment-gen]
                  (with-fake-local-storage
                    stored-label
                    (fn [storage]
                      (let [approvals (approvals-sent-by-enable-trading-adapter
                                       owner-address
                                       (enable-options {:is-mainnet is-mainnet}))
                            agent-name (get-in (first approvals) [:action :agentName])]
                        (and (= 1 (count approvals))
                             (device-label-well-formed? agent-name)
                             (= agent-name (.getItem storage device-label-key))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- settled
  [value]
  #js {:then (fn [f] (settled (f value)))
       :catch (fn [_] (settled value))})

(defn- recording-protection-deps
  [calls wallet-address session]
  (let [record! (fn [label result]
                  (fn [& args]
                    (swap! calls conj (into [label] args))
                    result))]
    {:load-unlocked-session (fn [address]
                              (when (= address wallet-address)
                                session))
     :load-agent-session-by-mode (constantly nil)
     :create-locked-session! (fn [request]
                               (swap! calls conj [:create-locked-session! request])
                               (settled {:metadata {:credential-id "credential"}
                                         :session (select-keys session [:agent-address :private-key
                                                                        :last-approved-at :nonce-cursor])}))
     :delete-locked-session! (fn [address]
                               (swap! calls conj [:delete-locked-session! address])
                               (settled nil))
     :cache-unlocked-session! (record! :cache-unlocked-session! nil)
     :clear-unlocked-session! (record! :clear-unlocked-session! nil)
     :clear-agent-session-by-mode! (record! :clear-agent-session-by-mode! true)
     :persist-agent-session-by-mode! (record! :persist-agent-session-by-mode! true)
     :persist-passkey-session-metadata! (record! :persist-passkey-session-metadata! true)
     :clear-passkey-session-metadata! (record! :clear-passkey-session-metadata! nil)
     :persist-local-protection-mode-preference! (record! :persist-local-protection-mode-preference! true)}))

(defn- switch-through-injected-runtime
  [store next-mode deps]
  (agent-runtime/set-agent-local-protection-mode!
   (merge (dissoc deps :clear-unlocked-session!)
          {:store store
           :local-protection-mode next-mode
           :normalize-local-protection-mode agent-session/normalize-local-protection-mode
           :normalize-storage-mode agent-session/normalize-storage-mode
           :default-agent-state agent-session/default-agent-state
           :agent-protection-mode-reset-message "reset"})))

(defn- switch-through-effect-adapter
  [store next-mode deps]
  (with-redefs [agent-lockbox/load-unlocked-session (:load-unlocked-session deps)
                agent-lockbox/create-locked-session! (:create-locked-session! deps)
                agent-lockbox/delete-locked-session! (:delete-locked-session! deps)
                agent-lockbox/cache-unlocked-session! (:cache-unlocked-session! deps)
                agent-lockbox/clear-unlocked-session! (:clear-unlocked-session! deps)
                agent-session/load-agent-session-by-mode (:load-agent-session-by-mode deps)
                agent-session/clear-agent-session-by-mode! (:clear-agent-session-by-mode! deps)
                agent-session/persist-agent-session-by-mode! (:persist-agent-session-by-mode! deps)
                agent-session/persist-passkey-session-metadata! (:persist-passkey-session-metadata! deps)
                agent-session/clear-passkey-session-metadata! (:clear-passkey-session-metadata! deps)
                agent-session/persist-local-protection-mode-preference!
                (:persist-local-protection-mode-preference! deps)]
    (wallet-effect-adapters/set-agent-local-protection-mode nil store next-mode)))

(defn- run-protection-mode-switch
  [switch! {:keys [wallet-address storage-mode current-mode next-mode session status]
            :or {status :ready}}]
  (let [store (atom {:wallet {:address wallet-address
                              :agent {:status status
                                      :agent-address (:agent-address session)
                                      :last-approved-at (:last-approved-at session)
                                      :nonce-cursor (:nonce-cursor session)
                                      :storage-mode storage-mode
                                      :local-protection-mode current-mode
                                      :passkey-supported? true
                                      :error nil}}})
        calls (atom [])]
    (switch! store next-mode (recording-protection-deps calls wallet-address session))
    {:agent (get-in @store [:wallet :agent])
     :calls @calls}))

(defn- calls-named
  [calls label]
  (filterv #(= label (first %)) calls))

(defn- migrated-session
  [session storage-mode mode]
  (assoc session :storage-mode storage-mode :local-protection-mode mode))

(defn- session-kept-ready?
  [agent session storage-mode next-mode]
  (and (= :ready (:status agent))
       (nil? (:error agent))
       (= next-mode (:local-protection-mode agent))
       (= storage-mode (:storage-mode agent))
       (= (:agent-address session) (:agent-address agent))
       (= (:nonce-cursor session) (:nonce-cursor agent))))

(defn- session-locked-behind-passkey?
  [calls wallet-address session storage-mode]
  (and (= [[:create-locked-session! {:wallet-address wallet-address
                                     :session (migrated-session session storage-mode :plain)}]]
          (calls-named calls :create-locked-session!))
       (= [[:persist-passkey-session-metadata! wallet-address {:credential-id "credential"}]]
          (calls-named calls :persist-passkey-session-metadata!))
       (= [[:cache-unlocked-session! wallet-address (migrated-session session storage-mode :passkey)]]
          (calls-named calls :cache-unlocked-session!))
       (empty? (calls-named calls :delete-locked-session!))))

(defn- session-restored-as-plain?
  [calls wallet-address session storage-mode]
  (and (= [[:persist-agent-session-by-mode! wallet-address storage-mode
            (migrated-session session storage-mode :passkey)]]
          (calls-named calls :persist-agent-session-by-mode!))
       (= [[:delete-locked-session! wallet-address]]
          (calls-named calls :delete-locked-session!))
       (= [[:cache-unlocked-session! wallet-address (migrated-session session storage-mode :plain)]]
          (calls-named calls :cache-unlocked-session!))
       (empty? (calls-named calls :create-locked-session!))))

(deftest ready-session-survives-passkey-toggle-in-either-direction-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [wallet-address wallet-address-gen
                               agent-address wallet-address-gen
                               storage-mode (gen/elements [:local :session])
                               [current-mode next-mode] (gen/elements [[:plain :passkey] [:passkey :plain]])
                               last-approved-at (gen/choose 1 2000000000)
                               nonce-cursor (gen/choose 1 2000000000)]
                  (let [session {:agent-address agent-address
                                 :private-key (str "0x" (subs agent-address 2) "abcdef")
                                 :last-approved-at last-approved-at
                                 :nonce-cursor nonce-cursor}
                        switch {:wallet-address wallet-address
                                :storage-mode storage-mode
                                :current-mode current-mode
                                :next-mode next-mode
                                :session session}]
                    (every? (fn [switch!]
                              (let [{:keys [agent calls]} (run-protection-mode-switch switch! switch)]
                                (and (session-kept-ready? agent session storage-mode next-mode)
                                     (= [[:persist-local-protection-mode-preference! next-mode]]
                                        (calls-named calls :persist-local-protection-mode-preference!))
                                     (if (= :passkey next-mode)
                                       (session-locked-behind-passkey? calls wallet-address session storage-mode)
                                       (session-restored-as-plain? calls wallet-address session storage-mode)))))
                            [switch-through-injected-runtime switch-through-effect-adapter]))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private unlock-required-message
  "Unlock trading before turning off passkey protection.")

(def ^:private session-wiping-calls
  #{:clear-agent-session-by-mode! :delete-locked-session! :clear-unlocked-session!
    :clear-passkey-session-metadata! :create-locked-session! :persist-agent-session-by-mode!})

(defn- persisted-sessions-untouched?
  [calls]
  (not-any? #(contains? session-wiping-calls (first %)) calls))

(defn- only-protection-mode-changed?
  [agent session status storage-mode]
  (and (= status (:status agent))
       (= :passkey (:local-protection-mode agent))
       (= storage-mode (:storage-mode agent))
       (= (:agent-address session) (:agent-address agent))
       (= (:last-approved-at session) (:last-approved-at agent))
       (= (:nonce-cursor session) (:nonce-cursor agent))
       (nil? (:error agent))))

(defn- passkey-kept-with-unlock-prompt?
  [agent storage-mode]
  (and (= :passkey (:local-protection-mode agent))
       (= storage-mode (:storage-mode agent))
       (= unlock-required-message (:error agent))
       (not= :ready (:status agent))))

(deftest unready-session-passkey-toggle-never-wipes-or-downgrades-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [wallet-address wallet-address-gen
                               agent-address wallet-address-gen
                               status (gen/elements [:not-ready :error :approving :locked :unlocking])
                               storage-mode (gen/elements [:local :session])
                               [current-mode next-mode] (gen/elements [[:plain :passkey] [:passkey :plain]])
                               last-approved-at (gen/choose 1 2000000000)
                               nonce-cursor (gen/choose 1 2000000000)]
                  (let [session {:agent-address agent-address
                                 :private-key (str "0x" (subs agent-address 2) "abcdef")
                                 :last-approved-at last-approved-at
                                 :nonce-cursor nonce-cursor}
                        switch {:wallet-address wallet-address
                                :storage-mode storage-mode
                                :current-mode current-mode
                                :next-mode next-mode
                                :session session
                                :status status}]
                    (every? (fn [switch!]
                              (let [{:keys [agent calls]} (run-protection-mode-switch switch! switch)]
                                (and (persisted-sessions-untouched? calls)
                                     (if (= :passkey next-mode)
                                       (only-protection-mode-changed? agent session status storage-mode)
                                       (passkey-kept-with-unlock-prompt? agent storage-mode)))))
                            [switch-through-injected-runtime switch-through-effect-adapter]))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- passkey-row
  [state]
  (->> (get-in (header-vm/header-vm state) [:settings :sections])
       (some #(when (= :session (:id %)) %))
       :rows
       (some #(when (= :local-protection-mode (:id %)) %))))

(def ^:private locked-tooltip-by-status
  {:locked "Unlock trading before turning off passkey protection."
   :unlocking "Finish unlocking before turning off passkey protection."})

(deftest locked-passkey-toggle-explains-why-it-is-disabled-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [status (gen/elements [:locked :unlocking])
                               storage-mode (gen/elements [nil :local "local"])
                               protection-mode (gen/elements [:passkey "passkey"])]
                  (let [row (passkey-row {:wallet {:agent {:status status
                                                            :storage-mode storage-mode
                                                            :local-protection-mode protection-mode
                                                            :passkey-supported? true}}
                                          :header-ui {:settings-open? true}})]
                    (and (true? (:disabled? row))
                         (true? (:checked? row))
                         (= (locked-tooltip-by-status status) (:tooltip row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
