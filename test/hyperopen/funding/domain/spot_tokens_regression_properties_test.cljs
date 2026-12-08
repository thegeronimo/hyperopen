(ns hyperopen.funding.domain.spot-tokens-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.funding.domain.spot-tokens :as spot-tokens]
            [hyperopen.subaccounts.effects :as subaccount-effects]
            [hyperopen.subaccounts.management :as management]
            [hyperopen.subaccounts.transfer-amount :as transfer-amount]
            [hyperopen.views.subaccounts-view :as subaccounts-view]
            [hyperopen.views.subaccounts-view.management :as views-management]
            [hyperopen.views.subaccounts-view.transfer-dropdowns :as transfer-dropdowns]))

(def ^:private mainnet-usdc
  "USDC:0x6d1e7cde53ba9467b783cb7c530ce054")

(def ^:private owner
  "0x1111111111111111111111111111111111111111")

(def ^:private subaccount
  "0x2222222222222222222222222222222222222222")

(def ^:private token-name-pool
  ["HYPE" "PURR" "USDC" "JEFF" "PIP" "UBTC" "FEUSD" "KHYPE" "CATBAL"])

(def ^:private hex-id-gen
  (gen/fmap #(apply str "0x" %)
            (gen/vector (gen/elements (seq "0123456789abcdef")) 32)))

(def ^:private meta-tokens-gen
  (gen/let [names (gen/fmap #(take 6 %) (gen/shuffle token-name-pool))
            n (gen/choose 1 6)
            indices (gen/vector-distinct (gen/choose 0 400) {:num-elements 6})
            ids (gen/vector hex-id-gen 6)
            decimals (gen/vector (gen/choose 0 8) 6)]
    (mapv (fn [name index token-id wei-decimals]
            {:name name :index index :tokenId token-id :weiDecimals wei-decimals})
          (take n names) indices ids decimals)))

(defn- join
  [{:keys [name tokenId]}]
  (str name ":" tokenId))

(defn- meta-state
  [tokens]
  {:spot {:meta {:tokens tokens}}})

(defn- usdc-join
  [tokens]
  (some #(when (= "USDC" (:name %)) (join %)) tokens))

(defn- spelled-name-gen
  [name]
  (gen/elements [name (str/lower-case name) (str " " name " ")]))

(defn- balance-forms-gen
  [{:keys [name index] :as entry}]
  (gen/one-of [(gen/return {:token index})
               (gen/return {:token (str index)})
               (gen/return {:token (str "@" index)})
               (gen/return {:token (join entry)})
               (gen/fmap (fn [spelled] {:coin spelled}) (spelled-name-gen name))
               (gen/fmap (fn [spelled] {:coin spelled :token index}) (spelled-name-gen name))]))

(deftest resolve-with-joins-spot-meta-for-every-balance-identifier-shape-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[tokens entry balance] (gen/let [tokens meta-tokens-gen
                                                                entry (gen/elements tokens)
                                                                balance (balance-forms-gen entry)]
                                                        [tokens entry balance])]
                  (= (join entry)
                     (spot-tokens/resolve-with (spot-tokens/resolver (meta-state tokens)) balance))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private unnamed-balance-gen
  (gen/let [index (gen/choose 1000 2000)
            shape (gen/elements [:index :index-text :at-index :symbol :coin])
            symbol (gen/elements ["ZZZQ" "nope" "OTHER1"])]
    (case shape
      :index {:token index}
      :index-text {:token (str index)}
      :at-index {:token (str "@" index)}
      :symbol {:token symbol}
      :coin {:coin symbol :token index})))

(deftest resolve-with-never-returns-a-bare-symbol-or-index-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [tokens (gen/one-of [meta-tokens-gen (gen/return nil)])
                               balance (gen/one-of [unnamed-balance-gen
                                                    (gen/hash-map :coin gen/string-alphanumeric
                                                                  :token (gen/one-of [gen/nat gen/string-alphanumeric]))])]
                  (let [resolved (spot-tokens/resolve-with (spot-tokens/resolver (meta-state tokens)) balance)
                        allowed (conj (set (map join tokens)) mainnet-usdc)]
                    (or (nil? resolved)
                        (contains? allowed resolved)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest resolve-with-returns-nil-for-tokens-spot-meta-cannot-name-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [tokens (gen/one-of [meta-tokens-gen (gen/return nil)])
                               balance unnamed-balance-gen]
                  (nil? (spot-tokens/resolve-with (spot-tokens/resolver (meta-state tokens)) balance))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest usdc-wire-token-id-prefers-meta-and-falls-back-to-mainnet-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [tokens (gen/one-of [meta-tokens-gen (gen/return nil)])]
                  (= (or (usdc-join tokens) mainnet-usdc)
                     (spot-tokens/usdc-wire-token-id (meta-state tokens)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private request-token-gen
  (gen/let [tokens meta-tokens-gen
            meta-loaded? gen/boolean
            entry (gen/elements tokens)
            form (gen/elements [:wire :symbol :index-text :at-index :unknown :blank :usdc])]
    (let [loaded-tokens (when meta-loaded? tokens)
          usdc-expected (or (usdc-join loaded-tokens) mainnet-usdc)]
      {:tokens loaded-tokens
       :token (case form
                :wire (join entry)
                :symbol (str/lower-case (:name entry))
                :index-text (str (:index entry))
                :at-index (str "@" (:index entry))
                :unknown "ZZZQ"
                :blank nil
                :usdc "USDC")
       :expected (case form
                   :wire (join entry)
                   :symbol (cond
                             meta-loaded? (join entry)
                             (= "USDC" (:name entry)) mainnet-usdc
                             :else nil)
                   (:index-text :at-index) (when meta-loaded? (join entry))
                   :unknown nil
                   (:blank :usdc) usdc-expected)})))

(defn- stub-rejection
  []
  (js/Promise.resolve {:status "err" :error "stubbed"}))

(defn- run-transfer
  [{:keys [tokens token]} unified? account-kind is-deposit?]
  (let [calls (atom [])
        store (atom (merge (meta-state tokens)
                           {:wallet {:address owner}
                            :account {:mode (if unified? :unified :classic)}}))]
    (subaccount-effects/transfer-subaccount!
     {:store store
      :request {:sub-account-user subaccount
                :is-deposit is-deposit?
                :account-kind account-kind
                :token token
                :amount "1.5"
                :usd 1500000}
      :transfer-sub-account! (fn [& args]
                               (swap! calls conj [:classic (vec (rest args))])
                               (stub-rejection))
      :transfer-sub-account-spot! (fn [& args]
                                    (swap! calls conj [:spot (vec (rest args))])
                                    (stub-rejection))
      :submit-send-asset! (fn [_store signer action]
                            (swap! calls conj [:send-asset [signer action]])
                            (stub-rejection))})
    @calls))

(deftest subaccount-transfers-route-by-account-mode-and-sign-only-wire-token-ids-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [request-token request-token-gen
                               unified? gen/boolean
                               account-kind (gen/elements [:spot :trading])
                               is-deposit? gen/boolean]
                  (let [calls (run-transfer request-token unified? account-kind is-deposit?)
                        expected (:expected request-token)
                        spot-path? (or unified? (= :spot account-kind))
                        [kind args] (first calls)]
                    (cond
                      (and spot-path? (nil? expected))
                      (empty? calls)

                      unified?
                      (let [[signer action] args]
                        (and (= 1 (count calls))
                             (= :send-asset kind)
                             (= owner signer)
                             (= expected (:token action))
                             (= "spot" (:sourceDex action) (:destinationDex action))))

                      spot-path?
                      (and (= 1 (count calls))
                           (= :spot kind)
                           (= expected (nth args 3)))

                      :else
                      (and (= 1 (count calls))
                           (= :classic kind))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- saved-transfer-account
  [effects]
  (some (fn [[path value]]
          (when (= [:account-context :subaccounts :transfer-account] path)
            value))
        (second (first effects))))

(deftest unified-master-transfer-account-is-always-spot-kind-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [unified? gen/boolean
                               chosen (gen/elements [:trading :spot "trading" "spot" "Spot" :TRADING])]
                  (let [state {:wallet {:address owner}
                               :account {:mode (if unified? :unified :classic)}}
                        saved (saved-transfer-account
                               (management/set-subaccount-form-field state :transfer-account chosen))]
                    (if unified?
                      (= :spot saved)
                      (= (if (= "spot" (str/lower-case (name chosen))) :spot :trading) saved)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- spot-balance
  [{:keys [name index weiDecimals]}]
  {:coin name :token index :total "5" :hold "0" :weiDecimals weiDecimals})

(deftest unified-master-send-submits-the-chosen-spot-token-as-spot-kind-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[tokens entry] (gen/let [tokens meta-tokens-gen
                                                        entry (gen/elements tokens)]
                                                [tokens entry])
                               stored-account (gen/elements [:trading :spot nil])]
                  (let [state (merge (meta-state tokens)
                                     {:wallet {:address owner}
                                      :account {:mode :unified}
                                      :account-context
                                      {:subaccounts {:rows [{:sub-account-user subaccount :master owner}]
                                                     :owner-snapshot {:owner owner
                                                                      :spot-state {:balances (mapv spot-balance tokens)}}
                                                     :transfer-direction :deposit
                                                     :transfer-account stored-account
                                                     :transfer-token (join entry)
                                                     :transfer-amount "1"}}})
                        payload (some (fn [[effect-id payload]]
                                        (when (= :effects/api-transfer-subaccount effect-id)
                                          payload))
                                      (management/submit-transfer-subaccount state subaccount))]
                    (and (= :spot (:account-kind payload))
                         (= (join entry) (:token payload))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest deposit-precision-comes-from-the-owner-balance-named-by-a-wire-token-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[tokens entry] (gen/let [tokens meta-tokens-gen
                                                        entry (gen/elements tokens)]
                                                [tokens entry])
                               active-decimals-offset (gen/choose 1 5)]
                  (let [owner-balances (mapv spot-balance tokens)
                        active-balances (mapv #(update (spot-balance %) :weiDecimals + active-decimals-offset)
                                              tokens)
                        state {:spot {:clearinghouse-state {:balances active-balances}}
                               :account-context {:subaccounts {:owner-snapshot {:owner owner
                                                                                :spot-state {:balances owner-balances}}}}}
                        result (transfer-amount/normalize-transfer-amount
                                state
                                {:account-kind :spot
                                 :direction :deposit
                                 :subaccount-address subaccount
                                 :token (join entry)
                                 :amount-text "1"})]
                    (and (:ok? result)
                         (= (:weiDecimals entry) (get-in result [:payload :amount-decimals]))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private bare-index-pattern
  #"^@?\d+$")

(deftest unified-send-dialog-offers-every-spot-balance-under-its-wire-token-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [tokens meta-tokens-gen
                               stray-indices (gen/vector (gen/choose 1000 2000) 0 2)
                               stored-account (gen/elements [:trading :spot nil])]
                  (let [stray-balances (map-indexed (fn [i index]
                                                      {:coin (str "STRAY" i) :token index :total "3" :hold "0"})
                                                    stray-indices)
                        balances (into (mapv spot-balance tokens) stray-balances)
                        assets (#'subaccounts-view/transfer-assets
                                {:state (meta-state tokens)
                                 :subaccounts {:transfer-direction :deposit
                                               :transfer-account stored-account}
                                 :owner-spot-state {:balances balances}
                                 :deposit-max-value 0
                                 :deposit-max "0"
                                 :unified-account? true})
                        by-symbol (into {} (map (juxt :symbol identity)) assets)]
                    (and (= (count balances) (count assets))
                         (every? (fn [entry]
                                   (let [asset (get by-symbol (:name entry))]
                                     (and (= (join entry) (:token asset))
                                          (false? (:unresolved? asset)))))
                                 tokens)
                         (every? (fn [stray]
                                   (true? (:unresolved? (get by-symbol (:coin stray)))))
                                 stray-balances)
                         (not-any? #(re-matches bare-index-pattern (str (:token %))) assets)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest selected-transfer-token-matches-a-stored-bare-symbol-by-asset-symbol-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[tokens entry] (gen/let [tokens meta-tokens-gen
                                                        entry (gen/elements tokens)]
                                                [tokens entry])
                               stored-as-symbol? gen/boolean]
                  (let [assets (mapv (fn [token]
                                       {:symbol (:name token) :token (join token) :available 1})
                                     tokens)
                        stored (if stored-as-symbol? (:name entry) (join entry))
                        selected (transfer-dropdowns/selected-transfer-token
                                  {:transfer-token stored}
                                  assets)]
                    (= (join entry) (:token selected)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest send-dialog-without-sendable-spot-rows-offers-usdc-by-wire-token-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [tokens (gen/one-of [meta-tokens-gen (gen/return nil)])
                               outcome-coins (gen/vector (gen/fmap #(str "o" %) (gen/choose 1 999)) 0 3)]
                  (let [assets (#'subaccounts-view/transfer-assets
                                {:state (meta-state tokens)
                                 :subaccounts {:transfer-direction :deposit}
                                 :owner-spot-state {:balances (mapv (fn [coin] {:coin coin :total "2" :hold "0"})
                                                                    outcome-coins)}
                                 :unified-account? true})]
                    (= [{:symbol "USDC" :token (or (usdc-join tokens) mainnet-usdc)}]
                       (mapv #(select-keys % [:symbol :token]) assets)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- hiccup-nodes
  [tree]
  (filter #(and (vector? %) (keyword? (first %)))
          (tree-seq #(or (vector? %) (seq? %)) seq tree)))

(defn- nodes-with-role-prefix
  [tree prefix]
  (filter #(str/starts-with? (str (:data-role (second %))) prefix)
          (filter #(map? (second %)) (hiccup-nodes tree))))

(deftest unified-transfer-account-menu-only-offers-the-spot-kind-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [stored-account (gen/elements [:trading :spot nil])]
                  (let [tree (transfer-dropdowns/transfer-account-dropdown
                              {:address subaccount
                               :subaccounts {:transfer-account stored-account
                                             :transfer-account-menu-open? true}
                               :unified-account? true})
                        options (nodes-with-role-prefix tree "subaccounts-transfer-account-option-")]
                    (and (seq options)
                         (every? (fn [option]
                                   (= [[:actions/set-subaccount-form-field :transfer-account :spot]]
                                      (get-in (second option) [:on :click])))
                                 options)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private mixed-assets-gen
  (gen/let [tokens meta-tokens-gen
            unresolved-flags (gen/vector gen/boolean 6)]
    (mapv (fn [token unresolved?]
            {:symbol (:name token)
             :token (if unresolved? (:name token) (join token))
             :unresolved? unresolved?
             :available 2
             :available-display "2"})
          tokens unresolved-flags)))

(deftest unresolved-spot-assets-cannot-be-picked-or-sent-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [assets mixed-assets-gen
                               selected-index gen/nat]
                  (let [selected (nth assets (mod selected-index (count assets)))
                        subaccounts {:transfer-token (:token selected)
                                     :transfer-token-menu-open? true}
                        options (nodes-with-role-prefix
                                 (transfer-dropdowns/token-dropdown {:address subaccount
                                                                     :subaccounts subaccounts
                                                                     :transfer-assets assets})
                                 "subaccounts-transfer-token-option-")
                        submit (first (nodes-with-role-prefix
                                       (views-management/transfer-popover-layer
                                        {:address subaccount
                                         :subaccounts subaccounts
                                         :transfer-assets assets
                                         :deposit-max "2"
                                         :withdraw-max "2"
                                         :unified-account? true})
                                       "subaccounts-transfer-submit-"))]
                    (and (= (count assets) (count options))
                         (every? (fn [[asset option]]
                                   (let [attrs (second option)]
                                     (if (:unresolved? asset)
                                       (and (true? (:disabled attrs))
                                            (nil? (get-in attrs [:on :click])))
                                       (and (not (:disabled attrs))
                                            (= [[:actions/set-subaccount-form-field :transfer-token (:token asset)]]
                                               (get-in attrs [:on :click]))))))
                                 (map vector assets options))
                         (= (boolean (:unresolved? selected))
                            (true? (:disabled (second submit))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
