(ns hyperopen.views.account-info.projections.balances-contract-id-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.compat :as api-compat]
            [hyperopen.api.market-loader :as market-loader]
            [hyperopen.api.projections :as api-projections]
            [hyperopen.runtime.api-effects :as api-effects]
            [hyperopen.startup.collaborators :as collaborators]
            [hyperopen.views.account-info.projections.balances :as balances]))

(def ^:private hex-chars
  (vec "0123456789abcdefABCDEF"))

(def ^:private alnum-chars
  (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"))

(def ^:private non-hex-letters
  (vec "ghijklmnopqrstuvwyzGHIJKLMNOPQRSTUVWYZ"))

(def ^:private punctuation-separators
  [":" "/" "-" "_" "=" "|"])

(def ^:private separators
  (conj punctuation-separators " "))

(defn- chars->text
  [chars]
  (apply str chars))

(def ^:private hex-address-gen
  (gen/let [prefix (gen/elements ["0x" "0X"])
            digits (gen/vector (gen/elements hex-chars) 8 40)]
    (str prefix (chars->text digits))))

(def ^:private padding-gen
  (gen/fmap chars->text (gen/vector (gen/elements [\space \tab \newline]) 0 3)))

(def ^:private short-word-gen
  (gen/fmap chars->text (gen/vector (gen/elements alnum-chars) 1 9)))

(def ^:private ticker-gen
  (gen/fmap chars->text (gen/vector (gen/elements (vec "ABCDEFGHIJKLMNOPQRSTUVWXYZ")) 1 8)))

(def ^:private embedded-hex-case-gen
  (gen/let [address hex-address-gen
            head (gen/fmap chars->text (gen/vector (gen/elements non-hex-letters) 0 8))
            head-sep (gen/elements punctuation-separators)
            tail-sep (gen/elements (conj separators ""))
            tail (gen/fmap chars->text (gen/vector (gen/elements non-hex-letters) 0 8))]
    {:address address
     :text (str head head-sep address tail-sep tail)}))

(def ^:private contract-candidate-gen
  (gen/one-of [hex-address-gen
               short-word-gen
               ticker-gen
               (gen/fmap :text embedded-hex-case-gen)
               (gen/fmap str (gen/choose 0 100000))
               (gen/choose 0 100000)
               gen/string-alphanumeric
               (gen/return nil)
               (gen/return "")
               (gen/return "   ")]))

(defn- address-shaped?
  [value]
  (and (string? value)
       (boolean (or (re-matches #"0[xX][0-9a-fA-F]{8,}" value)
                    (re-matches #"[0-9A-Za-z]{10,}" value)))))

(deftest contract-id-normalization-never-yields-short-words-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [candidate contract-candidate-gen]
                  (let [normalized (balances/normalize-balance-contract-id candidate)]
                    (and (or (nil? normalized) (address-shaped? normalized))
                         (= normalized (balances/normalize-balance-contract-id normalized))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest contract-id-normalization-rejects-ticker-symbols-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [word (gen/one-of [short-word-gen ticker-gen (gen/fmap str (gen/choose 0 999999999))])
                               left padding-gen
                               right padding-gen]
                  (nil? (balances/normalize-balance-contract-id (str left word right)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest contract-id-normalization-trims-valid-hex-addresses-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [address hex-address-gen
                               left padding-gen
                               right padding-gen]
                  (= address (balances/normalize-balance-contract-id (str left address right)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest contract-id-normalization-extracts-embedded-hex-address-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [address text]} embedded-hex-case-gen]
                  (= address (balances/normalize-balance-contract-id text))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private contract-placement-gen
  (gen/elements [:balance-token-address :balance-contract-address
                 :meta-contract-address :meta-token-id :meta-evm-contract :meta-token-info-evm-contract
                 :meta-metadata-erc20 :meta-generic-contract-key :balance-generic-erc20-token-key
                 :meta-generic-token-wrapper-address]))

(defn- place-contract
  [placement contract]
  (case placement
    :balance-token-address [{:tokenAddress contract} {}]
    :balance-contract-address [{:contractAddress contract} {}]
    :meta-contract-address [{} {:contractAddress contract}]
    :meta-token-id [{} {:tokenId contract}]
    :meta-evm-contract [{} {:evmContract {:address contract}}]
    :meta-token-info-evm-contract [{} {:tokenInfo {:evmContract {:address contract}}}]
    :meta-metadata-erc20 [{} {:metadata {:erc20Address contract}}]
    :meta-generic-contract-key [{} {:contract contract}]
    :balance-generic-erc20-token-key [{:erc20Token contract} {}]
    :meta-generic-token-wrapper-address [{} {:linkedToken {:address contract}}]))

(def ^:private token-ref-gen
  (gen/elements [:index :index-text :at-index :name :name-padded :coin-only :coin-lower-only]))

(defn- balance-token-ref
  [ref index coin-name]
  (case ref
    :index {:coin coin-name :token index}
    :index-text {:coin coin-name :token (str index)}
    :at-index {:coin coin-name :token (str "@" index)}
    :name {:coin coin-name :token coin-name}
    :name-padded {:coin coin-name :token (str " " coin-name " ")}
    :coin-only {:coin coin-name}
    :coin-lower-only {:coin (str/lower-case coin-name)}))

(def ^:private contract-row-case-gen
  (gen/let [coin-name (gen/fmap #(if (str/starts-with? % "USDC") (str "Z" %) %) ticker-gen)
            index (gen/choose 1 400)
            ref token-ref-gen
            indexed-meta? gen/boolean
            placement contract-placement-gen
            address hex-address-gen
            caip? gen/boolean
            total-cents (gen/choose 1 100000000)]
    (let [contract (if caip? (str "eip155:999/erc20:" address) address)
          [balance-extra meta-extra] (place-contract placement contract)
          by-index? (#{:index :index-text :at-index} ref)
          token-meta (cond-> (merge {:name coin-name :szDecimals 2} meta-extra)
                       (or indexed-meta? by-index?) (assoc :index index))
          balance (merge (balance-token-ref ref index coin-name)
                         {:total (str (/ total-cents 100)) :hold "0"}
                         balance-extra)]
      {:balance balance
       :expected address
       :spot-data {:meta {:tokens [{:index 0 :name "USDC"} token-meta] :universe []}
                   :clearinghouse-state {:balances [{:coin "USDC" :token 0 :total "5.0" :hold "0"
                                                     :tokenAddress contract}
                                                    balance]}}})))

(deftest spot-row-contract-id-resolves-from-balance-or-referenced-token-meta-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [balance expected spot-data]} contract-row-case-gen]
                  (let [rows (balances/build-balance-rows {} spot-data)
                        row (some #(when (= (:coin balance) (:selection-coin %)) %) rows)
                        usdc-row (some #(when (= "USDC" (:selection-coin %)) %) rows)]
                    (and (= expected (:contract-id row))
                         (nil? (:contract-id usdc-row))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private noisy-balance-gen
  (gen/let [coin-name ticker-gen
            token (gen/one-of [(gen/choose 0 100000)
                               (gen/fmap str (gen/choose 0 100000))
                               (gen/fmap #(str "@" %) (gen/choose 0 100000))
                               ticker-gen])
            extra (gen/elements [{} {:tokenId "HYPE"} {:contractId "123"} {:meta {:address "abc"}}])
            meta-token (gen/elements [nil {:tokenId "PURR"} {:evmContract {:address "0xabc"}}])]
    {:balance (merge {:coin coin-name :token token :total "3.0" :hold "0"} extra)
     :meta-token (when meta-token (merge {:name coin-name} meta-token))}))

(deftest spot-row-contract-id-is-never-a-symbol-or-short-id-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [cases (gen/vector noisy-balance-gen 1 4)]
                  (let [spot-data {:meta {:tokens (vec (keep :meta-token cases)) :universe []}
                                   :clearinghouse-state {:balances (mapv :balance cases)}}
                        rows (balances/build-balance-rows {} spot-data)]
                    (every? #(let [contract-id (:contract-id %)]
                               (or (nil? contract-id) (address-shaped? contract-id)))
                            rows))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- sync-thenable
  [value]
  (letfn [(resolved [v]
            #js {:then (fn [f] (resolved (f v)))
                 :catch (fn [_] (resolved v))})]
    (resolved value)))

(def ^:private spot-meta-gen
  (gen/let [names (gen/vector ticker-gen 1 5)]
    {:tokens (vec (map-indexed (fn [i n] {:index i :name n}) (cons "USDC" names)))
     :universe []}))

(deftest asset-selector-market-load-persists-loaded-spot-meta-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [spot-meta spot-meta-gen
                               phase (gen/elements [:bootstrap :full])]
                  (let [store (atom {:spot {:meta nil}})]
                    (api-effects/fetch-asset-selector-markets!
                     {:store store
                      :opts {:phase phase}
                      :request-asset-selector-markets-fn (fn [_ _]
                                                           (sync-thenable {:phase phase
                                                                           :spot-meta spot-meta
                                                                           :market-state {:markets []}}))
                      :begin-asset-selector-load (fn [state _] state)
                      :apply-spot-meta-success api-projections/apply-spot-meta-success
                      :apply-asset-selector-success (fn [state _ _] state)
                      :apply-asset-selector-error (fn [state _] state)})
                    (= spot-meta (get-in @store [:spot :meta])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest compat-market-load-stores-spot-meta-for-balances-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [spot-meta spot-meta-gen
                               phase (gen/elements [:bootstrap :full])]
                  (let [store (atom {:spot {:meta nil}})]
                    (api-compat/fetch-asset-selector-markets!
                     {:log-fn (fn [& _] nil)
                      :request-asset-selector-markets! (fn [_ _]
                                                         (sync-thenable {:phase phase
                                                                         :spot-meta spot-meta
                                                                         :market-state {:markets []}}))}
                     store
                     {:phase phase})
                    (= spot-meta (get-in @store [:spot :meta])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private market-load-case-gen
  (gen/let [spot-meta spot-meta-gen
            phase (gen/elements [:bootstrap :full])
            named-dexes (gen/vector (gen/elements ["xyz" "flx" "vntl"]) 0 2)]
    {:spot-meta spot-meta
     :phase phase
     :named-dexes (vec (distinct named-dexes))}))

(defn- load-markets-through-loader!
  [{:keys [spot-meta phase named-dexes]} store]
  (api-effects/fetch-asset-selector-markets!
   {:store store
    :opts {:phase phase}
    :request-asset-selector-markets-fn
    (fn [_ opts]
      (market-loader/request-asset-selector-markets!
       {:opts opts
        :active-asset "BTC"
        :ensure-perp-dexs-data! (fn [_] (js/Promise.resolve named-dexes))
        :ensure-spot-meta-data! (fn [_] (js/Promise.resolve spot-meta))
        :ensure-outcome-meta-data! (fn [_] (js/Promise.resolve {:outcomes [] :questions []}))
        :ensure-public-webdata2! (fn [_] (js/Promise.resolve {:spotAssetCtxs []}))
        :request-meta-and-asset-ctxs! (fn [_ _] (js/Promise.resolve [{} []]))
        :build-market-state (fn [& _] {:markets []})
        :log-fn (fn [& _] nil)}))
    :begin-asset-selector-load (fn [state _] state)
    :apply-spot-meta-success api-projections/apply-spot-meta-success
    :apply-asset-selector-success (fn [state _ _] state)
    :apply-asset-selector-error (fn [state _] state)}))

(defn- market-load-outcome
  [{:keys [spot-meta phase] :as case*}]
  (let [prior-meta {:tokens [{:index 0 :name "USDC"}] :universe [] :prior? true}
        store (atom {:spot {:meta prior-meta}})
        expected (if (= :full phase) spot-meta prior-meta)]
    (-> (load-markets-through-loader! case* store)
        (.then (fn [_]
                 (when-not (= expected (get-in @store [:spot :meta]))
                   (assoc case* :stored (get-in @store [:spot :meta])))))
        (.catch (fn [err]
                  (assoc case* :error (str err)))))))

(deftest market-loader-full-load-hands-loaded-spot-meta-to-the-store-property-test
  (async done
    (let [cases (gen/sample market-load-case-gen 80)]
      (-> (js/Promise.all (into-array (map market-load-outcome cases)))
          (.then (fn [outcomes]
                   (let [failures (remove nil? (array-seq outcomes))]
                     (is (zero? (count failures)) (pr-str (first failures))))
                   (done)))))))

(deftest startup-market-fetch-wires-spot-meta-persistence-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [spot-meta spot-meta-gen
                               phase (gen/elements [:bootstrap :full])]
                  (let [store (atom {:spot {:meta nil}})
                        captured (atom nil)
                        api-ops {:request-asset-selector-markets!
                                 (fn [_ _]
                                   (sync-thenable {:phase phase
                                                   :spot-meta spot-meta
                                                   :market-state {:markets []}}))}]
                    (with-redefs [api-effects/fetch-asset-selector-markets! (fn [deps] (reset! captured deps))]
                      (#'collaborators/fetch-asset-selector-markets! api-ops store {:phase phase}))
                    (api-effects/fetch-asset-selector-markets!
                     (dissoc @captured :after-asset-selector-success!))
                    (= spot-meta (get-in @store [:spot :meta])))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
