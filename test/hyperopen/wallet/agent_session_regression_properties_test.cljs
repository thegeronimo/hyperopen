(ns hyperopen.wallet.agent-session-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.header.actions :as header-actions]
            [hyperopen.utils.hl-signing :as signing]
            [hyperopen.views.header.vm :as header-vm]
            [hyperopen.wallet.agent-runtime :as agent-runtime]
            [hyperopen.wallet.agent-session :as agent-session]))

(def ^:private arbitrum-mainnet-chain-id 42161)

(def ^:private arbitrum-sepolia-chain-id 421614)

(def ^:private max-device-label-length 16)

(def ^:private unlock-required-message
  "Unlock trading before turning off passkey protection.")

(def ^:private missing-session-message
  "Trading session data is unavailable. Enable Trading again.")

(def ^:private hex-char-gen
  (gen/elements (vec "0123456789abcdef")))

(def ^:private wallet-address-gen
  (gen/fmap #(str "0x" (apply str %)) (gen/vector hex-char-gen 40)))

(def ^:private explicit-chain-id-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap (fn [n] {:int n :hex (str "0x" (.toString n 16))})
                         (gen/choose 1 2000000))]))

(def ^:private agent-name-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap str/join (gen/vector gen/char-alphanumeric 1 12))]))

(defn- hex->int
  [hex]
  (js/parseInt (subs hex 2) 16))

(defn- approve-agent-action
  [address nonce is-mainnet explicit-chain-id agent-name]
  (apply agent-session/build-approve-agent-action
         address
         nonce
         (concat (when-not (= :absent is-mainnet) [:is-mainnet is-mainnet])
                 (when explicit-chain-id [:signature-chain-id (:hex explicit-chain-id)])
                 (when agent-name [:agent-name agent-name]))))

(deftest approve-agent-signs-for-the-chain-of-its-environment-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [address wallet-address-gen
                               nonce (gen/choose 1 2000000000)
                               is-mainnet (gen/elements [:absent true false])
                               explicit-chain-id explicit-chain-id-gen
                               agent-name agent-name-gen]
                  (let [mainnet? (not (false? is-mainnet))
                        action (approve-agent-action address nonce is-mainnet explicit-chain-id agent-name)
                        expected-chain-id (or (:int explicit-chain-id)
                                              (if mainnet?
                                                arbitrum-mainnet-chain-id
                                                arbitrum-sepolia-chain-id))
                        typed-data (signing/build-approve-agent-typed-data action)]
                    (and (= (if mainnet? "Mainnet" "Testnet") (:hyperliquidChain action))
                         (= expected-chain-id (hex->int (:signatureChainId action)))
                         (= expected-chain-id (get-in typed-data [:domain :chainId]))
                         (= agent-name (:agentName action))
                         (= (some? agent-name) (contains? action :agentName))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest typed-data-without-signature-chain-id-falls-back-to-arbitrum-mainnet-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [address wallet-address-gen
                               nonce (gen/choose 1 2000000000)
                               is-mainnet (gen/elements [:absent true false])
                               agent-name agent-name-gen]
                  (let [action (-> (approve-agent-action address nonce is-mainnet nil agent-name)
                                   (dissoc :signatureChainId))]
                    (= arbitrum-mainnet-chain-id
                       (get-in (signing/build-approve-agent-typed-data action)
                               [:domain :chainId])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private whitespace-run-gen
  (gen/fmap str/join (gen/vector (gen/elements [" " "\t" "\n" "  "]) 0 3)))

(def ^:private separator-gen
  (gen/fmap str/join (gen/vector (gen/elements [" " "\t" "\n" "  "]) 1 3)))

(def ^:private word-gen
  (gen/fmap str/join (gen/vector gen/char-alphanumeric 1 9)))

(def ^:private legacy-words-gen
  (gen/tuple (gen/elements ["Hyperopen" "hyperopen" "HYPEROPEN" "HyperOpen"])
             (gen/elements ["Device" "device" "DEVICE" "dEvIcE"])
             (gen/fmap str/join (gen/vector gen/char-alphanumeric 1 6))))

(def ^:private label-words-gen
  (gen/one-of [(gen/vector word-gen 1 5)
               (gen/fmap vec legacy-words-gen)]))

(def ^:private spaced-label-gen
  (gen/let [words label-words-gen
            separators (gen/vector separator-gen (count words))
            leading whitespace-run-gen
            trailing whitespace-run-gen]
    {:words words
     :raw (str leading
               (str/join (map str words (concat (butlast separators) [""])))
               trailing)}))

(defn- legacy-words?
  [words]
  (and (= 3 (count words))
       (= "hyperopen" (str/lower-case (first words)))
       (= "device" (str/lower-case (second words)))
       (<= 1 (count (nth words 2)) 6)))

(defn- expected-device-label
  [words]
  (let [joined (str/join " " words)]
    (cond
      (<= (count joined) max-device-label-length) joined
      (legacy-words? words) (str "Hyperopen " (str/lower-case (nth words 2)))
      :else (str/trimr (subs joined 0 max-device-label-length)))))

(deftest device-label-normalizes-to-exchange-agent-name-limit-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [words raw]} spaced-label-gen]
                  (= (expected-device-label words)
                     (agent-session/normalize-device-label raw))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private arbitrary-label-gen
  (gen/one-of [gen/string-ascii
               (gen/fmap :raw spaced-label-gen)
               (gen/fmap str/join (gen/vector (gen/elements [" " "\t" "a" "Z" "9" "-"]) 0 40))]))

(defn- well-formed-device-label?
  [raw label]
  (if (str/blank? raw)
    (nil? label)
    (and (string? label)
         (<= 1 (count label) max-device-label-length)
         (= label (str/trim label))
         (not (re-find #"\s\s|[\t\n\r]" label))
         (= label (agent-session/normalize-device-label label)))))

(deftest device-label-is-bounded-trimmed-and-idempotent-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [raw arbitrary-label-gen]
                  (well-formed-device-label? raw (agent-session/normalize-device-label raw))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- fake-storage []
  (let [entries (atom {})]
    #js {:setItem (fn [k v] (swap! entries assoc (str k) (str v)))
         :getItem (fn [k] (get @entries (str k)))
         :removeItem (fn [k] (swap! entries dissoc (str k)))
         :clear (fn [] (reset! entries {}))}))

(defn- with-fake-local-storage
  [f]
  (let [original (.-localStorage js/globalThis)
        storage (fake-storage)]
    (set! (.-localStorage js/globalThis) storage)
    (try
      (f storage)
      (finally
        (set! (.-localStorage js/globalThis) original)))))

(def ^:private device-label-key
  "hyperopen:agent-device-label:v1")

(defn- persisted-device-labels-are-bounded?
  [raw wallet-address]
  (with-fake-local-storage
    (fn [storage]
      (let [persisted? (agent-session/persist-device-label! raw)
            persisted-value (.getItem storage device-label-key)
            _ (.setItem storage device-label-key raw)
            loaded (agent-session/load-device-label)
            migrated-value (.getItem storage device-label-key)
            _ (agent-session/persist-passkey-session-metadata!
               wallet-address
               {:agent-address "0x1111111111111111111111111111111111111111"
                :credential-id "credential"
                :prf-salt "salt"
                :device-label raw})
            metadata-label (:device-label (agent-session/load-passkey-session-metadata wallet-address))
            bounded? (fn [value]
                       (or (nil? value)
                           (<= (count value) max-device-label-length)))]
        (if (str/blank? raw)
          (and (false? persisted?)
               (nil? persisted-value)
               (nil? loaded)
               (nil? metadata-label))
          (and (true? persisted?)
               (every? bounded? [persisted-value loaded migrated-value metadata-label])
               (= persisted-value loaded migrated-value metadata-label)
               (= loaded (agent-session/normalize-device-label raw))))))))

(deftest stored-device-labels-never-exceed-agent-name-limit-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [raw arbitrary-label-gen
                               wallet-address wallet-address-gen]
                  (persisted-device-labels-are-bounded? raw wallet-address)))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private agent-status-gen
  (gen/elements [nil :not-ready :approving :ready :locked :unlocking :error]))

(def ^:private header-agent-state-gen
  (gen/hash-map :status agent-status-gen
                :storage-mode (gen/elements [nil :local :session "local" "session"])
                :local-protection-mode (gen/elements [nil :plain :passkey "passkey" "plain"])
                :passkey-supported? gen/boolean))

(defn- passkey-locked?
  [agent]
  (and (= :passkey (agent-session/normalize-local-protection-mode (:local-protection-mode agent)))
       (contains? #{:locked :unlocking} (:status agent))))

(def ^:private plain-request-gen
  (gen/elements [:plain "plain" false]))

(deftest passkey-downgrade-request-is-refused-while-session-locked-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [agent header-agent-state-gen
                               next-mode plain-request-gen]
                  (let [state {:wallet {:agent agent}}
                        effects (header-actions/request-agent-local-protection-mode-change state next-mode)]
                    (if (passkey-locked? agent)
                      (= [] effects)
                      (contains? #{[] [[:effects/set-agent-local-protection-mode :plain]]}
                                 effects)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- passkey-row
  [state]
  (->> (get-in (header-vm/header-vm state) [:settings :sections])
       (some #(when (= :session (:id %)) %))
       :rows
       (some #(when (= :local-protection-mode (:id %)) %))))

(defn- dispatch-row-change
  [state row]
  (let [[[action-id & args]] (:on-change row)]
    (when (= :actions/request-agent-local-protection-mode-change action-id)
      (apply header-actions/request-agent-local-protection-mode-change state args))))

(deftest enabled-passkey-toggle-always-produces-an-effect-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [agent header-agent-state-gen]
                  (let [state {:wallet {:agent agent}
                               :header-ui {:settings-open? true}}
                        row (passkey-row state)
                        effects (dispatch-row-change state row)]
                    (and (some? row)
                         (if (passkey-locked? agent)
                           (and (true? (:disabled? row))
                                (= [] effects))
                           true)
                         (if (:disabled? row)
                           true
                           (seq effects))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- run-passkey-downgrade-without-live-session
  [{:keys [status agent-address nonce-cursor]} wallet-address]
  (let [store (atom {:wallet {:address wallet-address
                              :agent {:status status
                                      :agent-address agent-address
                                      :nonce-cursor nonce-cursor
                                      :storage-mode :local
                                      :local-protection-mode :passkey
                                      :passkey-supported? true}}})
        destructive-calls (atom [])
        record! (fn [label] (fn [& args] (swap! destructive-calls conj (into [label] args)) true))]
    (agent-runtime/set-agent-local-protection-mode!
     {:store store
      :local-protection-mode :plain
      :normalize-local-protection-mode agent-session/normalize-local-protection-mode
      :normalize-storage-mode agent-session/normalize-storage-mode
      :load-unlocked-session (constantly nil)
      :load-agent-session-by-mode (constantly nil)
      :clear-agent-session-by-mode! (record! :clear-agent-session-by-mode!)
      :delete-locked-session! (fn [& args]
                                (swap! destructive-calls conj (into [:delete-locked-session!] args))
                                (js/Promise.resolve nil))
      :persist-agent-session-by-mode! (record! :persist-agent-session-by-mode!)
      :clear-passkey-session-metadata! (record! :clear-passkey-session-metadata!)
      :persist-local-protection-mode-preference! (record! :persist-local-protection-mode-preference!)
      :default-agent-state agent-session/default-agent-state
      :agent-protection-mode-reset-message "reset"})
    {:agent (get-in @store [:wallet :agent])
     :destructive-calls @destructive-calls}))

(deftest passkey-downgrade-without-unlocked-session-keeps-locked-session-intact-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [status agent-status-gen
                               agent-address (gen/one-of [(gen/return nil) wallet-address-gen])
                               nonce-cursor (gen/one-of [(gen/return nil) (gen/choose 1 100000)])
                               wallet-address wallet-address-gen]
                  (let [{:keys [agent destructive-calls]}
                        (run-passkey-downgrade-without-live-session
                         {:status status
                          :agent-address agent-address
                          :nonce-cursor nonce-cursor}
                         wallet-address)]
                    (and (empty? destructive-calls)
                         (= status (:status agent))
                         (= :passkey (:local-protection-mode agent))
                         (= agent-address (:agent-address agent))
                         (= nonce-cursor (:nonce-cursor agent))
                         (= (if (contains? #{:locked :unlocking} status)
                              unlock-required-message
                              missing-session-message)
                            (:error agent))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
