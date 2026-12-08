(ns hyperopen.websocket.user-runtime.handlers-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.websocket.user-runtime.fills :as fill-runtime]
            [hyperopen.websocket.user-runtime.handlers :as handlers]
            [hyperopen.websocket.user-runtime.refresh :as refresh-runtime]
            [hyperopen.websocket.webdata2 :as webdata2]))

(def ^:private pooled-addresses
  ["0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
   "0xbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
   "0x1234567890abcdef1234567890abcdef12345678"])

(def ^:private hex-char-gen
  (gen/elements (seq "0123456789abcdef")))

(def ^:private canonical-address-gen
  (gen/one-of [(gen/elements pooled-addresses)
               (gen/fmap #(apply str "0x" %) (gen/vector hex-char-gen 40))]))

(defn- respell
  [canonical upper-flags upper-prefix? padding]
  (let [body (subs canonical 2)
        cased (apply str (map (fn [ch upper?]
                                (if upper? (str/upper-case ch) ch))
                              body
                              upper-flags))]
    (str padding (if upper-prefix? "0X" "0x") cased padding)))

(defn- spelled-address-gen
  [canonical]
  (gen/let [upper-flags (gen/vector gen/boolean 40)
            upper-prefix? gen/boolean
            padding (gen/elements ["" " " "  "])]
    {:canonical canonical
     :text (respell canonical upper-flags upper-prefix? padding)}))

(def ^:private junk-address-gen
  (gen/fmap (fn [text] {:canonical nil :text text})
            (gen/elements ["" "0x" "0x1234" "not-an-address"
                           "0xzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"
                           "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"])))

(def ^:private account-gen
  (gen/let [wallet-canonical canonical-address-gen
            spectate-canonical canonical-address-gen
            wallet (gen/one-of [(spelled-address-gen wallet-canonical)
                                (gen/return nil)])
            spectate (gen/one-of [(spelled-address-gen spectate-canonical)
                                  junk-address-gen
                                  (gen/return nil)])
            spectating? gen/boolean]
    {:wallet wallet
     :spectate spectate
     :spectating? spectating?}))

(defn- viewed-canonical-address
  [{:keys [wallet spectate spectating?]}]
  (if (and spectating? (:canonical spectate))
    (:canonical spectate)
    (:canonical wallet)))

(defn- account-state
  [{:keys [wallet spectate spectating?]}]
  (cond-> {:orders {}}
    wallet (assoc :wallet {:address (:text wallet)})
    spectate (assoc :account-context {:spectate-mode {:active? spectating?
                                                      :address (:text spectate)}})))

(def ^:private address-locations
  [[:user] [:address] [:walletAddress]
   [:data :user] [:data :address] [:data :walletAddress] [:data :wallet]])

(defn- message-address-gen
  [account]
  (let [known (keep :canonical [(:wallet account) (:spectate account)])]
    (gen/one-of [(gen/return nil)
                 junk-address-gen
                 (gen/bind (gen/one-of (cond-> [canonical-address-gen]
                                         (seq known) (conj (gen/elements known))))
                           spelled-address-gen)])))

(defn- fill-row
  [tid]
  {:tid tid :coin "BTC" :time (+ 1700000000000 tid) :px "100" :sz "0.1" :side "B"})

(def ^:private channel-cases
  [{:case :open-orders
    :handler handlers/open-orders-handler
    :channel "openOrders"
    :data {:openOrders [{:coin "BTC" :oid 7}]}}
   {:case :fills-snapshot
    :handler handlers/user-fills-handler
    :channel "userFills"
    :data {:isSnapshot true :fills [(fill-row 1)]}}
   {:case :fills-update
    :handler handlers/user-fills-handler
    :channel "userFills"
    :data {:fills [(fill-row 2)]}}
   {:case :fundings
    :handler handlers/user-fundings-handler
    :channel "userFundings"
    :data {:isSnapshot true
           :fundings [{:time 1700000000000 :coin "HYPE" :usdc "-1.25"
                       :szi "-250.5" :fundingRate "0.00045"}]}}
   {:case :ledger-snapshot
    :handler handlers/user-ledger-handler
    :channel "userNonFundingLedgerUpdates"
    :data {:isSnapshot true
           :nonFundingLedgerUpdates [{:time 1000 :hash "0x01" :delta {:type "deposit" :usdc "5.0"}}]}}
   {:case :ledger-update
    :handler handlers/user-ledger-handler
    :channel "userNonFundingLedgerUpdates"
    :data {:nonFundingLedgerUpdates [{:time 2000 :hash "0x02" :delta {:type "deposit" :usdc "6.0"}}]}}
   {:case :twap-states
    :handler handlers/twap-states-handler
    :channel "twapStates"
    :data {:states [[17 {:coin "BTC" :sz "1.0"}]]}}
   {:case :twap-history
    :handler handlers/user-twap-history-handler
    :channel "userTwapHistory"
    :data {:isSnapshot true :history [{:time 1 :state {:coin "BTC"} :status {:status "finished"}}]}}
   {:case :twap-slice-fills
    :handler handlers/user-twap-slice-fills-handler
    :channel "userTwapSliceFills"
    :data {:isSnapshot true :twapSliceFills [{:fill (fill-row 3)}]}}
   {:case :clearinghouse
    :handler handlers/clearinghouse-state-handler
    :channel "clearinghouseState"
    :data {:dex "xyz" :clearinghouseState {:withdrawable "1.0"}}}])

(defn- build-message
  [channel data location address]
  (cond-> {:channel channel :data data}
    address (assoc-in location (:text address))))

(def ^:private user-stream-scenario-gen
  (gen/let [account account-gen
            channel-case (gen/elements channel-cases)
            location (gen/elements address-locations)
            address (message-address-gen account)]
    {:account account
     :channel-case channel-case
     :location location
     :address address}))

(defn- deliver-user-stream-message!
  [{:keys [account channel-case location address]}]
  (let [store (atom (account-state account))
        side-effects (atom [])
        handle! ((:handler channel-case) store)
        msg (build-message (:channel channel-case) (:data channel-case) location address)
        before @store]
    (with-redefs [fill-runtime/show-user-fill-toast!
                  (fn [_ rows] (swap! side-effects conj [:toast rows]))
                  refresh-runtime/schedule-account-surface-refresh-after-fill!
                  (fn [_] (swap! side-effects conj :fill-refresh))
                  refresh-runtime/schedule-account-surface-refresh-after-ledger!
                  (fn [_] (swap! side-effects conj :ledger-refresh))]
      (handle! msg))
    {:before before
     :after @store
     :side-effects @side-effects}))

(defn- user-stream-message-addressed-to-viewed-account?
  [{:keys [account address]}]
  (let [viewed (viewed-canonical-address account)
        target (:canonical address)]
    (and (some? viewed)
         (or (nil? target) (= target viewed)))))

(deftest user-stream-messages-for-another-account-never-touch-the-store-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario user-stream-scenario-gen]
                  (let [{:keys [before after side-effects]} (deliver-user-stream-message! scenario)]
                    (if (user-stream-message-addressed-to-viewed-account? scenario)
                      true
                      (and (= before after)
                           (empty? side-effects))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest user-stream-messages-for-the-viewed-account-are-applied-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [scenario user-stream-scenario-gen]
                  (let [{:keys [before after]} (deliver-user-stream-message! scenario)]
                    (if (user-stream-message-addressed-to-viewed-account? scenario)
                      (not= before after)
                      true))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest every-user-stream-handler-drops-a-snapshot-for-a-different-spelled-address-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [channel-case (gen/elements channel-cases)
                               location (gen/elements address-locations)
                               viewed (gen/bind (gen/elements pooled-addresses) spelled-address-gen)
                               other (gen/bind (gen/elements pooled-addresses) spelled-address-gen)]
                  (let [account {:wallet viewed :spectate nil :spectating? false}
                        scenario {:account account
                                  :channel-case channel-case
                                  :location location
                                  :address other}
                        {:keys [before after]} (deliver-user-stream-message! scenario)]
                    (if (= (:canonical viewed) (:canonical other))
                      (not= before after)
                      (= before after)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest spectating-drops-messages-for-the-connected-wallet-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [channel-case (gen/elements channel-cases)
                               location (gen/elements address-locations)
                               [wallet-canonical spectate-canonical] (gen/elements
                                                                      (for [a pooled-addresses
                                                                            b pooled-addresses
                                                                            :when (not= a b)]
                                                                        [a b]))
                               wallet-spelling (gen/vector gen/boolean 40)
                               spectate-spelling (gen/vector gen/boolean 40)
                               message-spelling (gen/vector gen/boolean 40)]
                  (let [wallet {:canonical wallet-canonical
                                :text (respell wallet-canonical wallet-spelling false "")}
                        spectate {:canonical spectate-canonical
                                  :text (respell spectate-canonical spectate-spelling false "")}
                        account {:wallet wallet :spectate spectate :spectating? true}
                        stale {:canonical wallet-canonical
                               :text (respell wallet-canonical message-spelling true "")}
                        {:keys [before after side-effects]}
                        (deliver-user-stream-message! {:account account
                                                       :channel-case channel-case
                                                       :location location
                                                       :address stale})]
                    (and (= before after)
                         (empty? side-effects)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private webdata2-scenario-gen
  (gen/let [account account-gen
            location (gen/elements address-locations)
            address (message-address-gen account)
            withdrawable (gen/fmap str gen/nat)]
    {:account account
     :location location
     :address address
     :data {:clearinghouseState {:withdrawable withdrawable}}}))

(defn- webdata2-message-addressed-to-viewed-account?
  [{:keys [account address]}]
  (let [target (:canonical address)]
    (or (nil? target)
        (= target (viewed-canonical-address account)))))

(deftest webdata2-payloads-apply-only-to-the-viewed-account-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [account location address data] :as scenario} webdata2-scenario-gen]
                  (let [store (atom (account-state account))
                        before @store
                        handle! (webdata2/create-webdata2-handler store)]
                    (handle! (build-message "webData2" data location address))
                    (if (webdata2-message-addressed-to-viewed-account? scenario)
                      (= (get-in (build-message "webData2" data location address) [:data])
                         (:webdata2 @store))
                      (= before @store)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
