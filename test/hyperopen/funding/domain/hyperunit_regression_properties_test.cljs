(ns hyperopen.funding.domain.hyperunit-regression-properties-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.api.endpoints.funding-hyperunit :as funding-hyperunit]
            [hyperopen.funding.application.modal-vm.amounts :as amounts-vm]
            [hyperopen.funding.domain.hyperunit :as hyperunit]
            [hyperopen.funding.domain.policy :as policy]
            [hyperopen.funding.effects.common :as common]
            [hyperopen.funding.effects.transport-runtime :as transport-runtime]
            [hyperopen.funding.effects.hyperunit-runtime :as hyperunit-runtime]
            [hyperopen.funding.infrastructure.hyperunit-address-client :as address-client]))

(def ^:private chain-formats
  {"bitcoin" {:symbol "BTC" :decimals 8}
   "ethereum" {:symbol "ETH" :decimals 18}
   "solana" {:symbol "SOL" :decimals 9}})

(def ^:private chain-spellings
  {"bitcoin" ["bitcoin" "Bitcoin" " BITCOIN " "bitcoin\t"]
   "ethereum" ["ethereum" "Ethereum" " ethereum " "ETHEREUM"]
   "solana" ["solana" " solana " "Solana" "SOLANA"]})

(def ^:private chain-aliases
  {"bitcoin" ["bitcoin" "btc" "BTC" " Bitcoin " "Btc"]
   "ethereum" ["ethereum" "eth" "ETH" " Ethereum " "Eth"]
   "solana" ["solana" "sol" "SOL" " Solana " "Sol"]})

(def ^:private short-alias
  {"bitcoin" "btc" "ethereum" "eth" "solana" "sol"})

(def ^:private canonical-chain-gen
  (gen/elements ["bitcoin" "ethereum" "solana"]))

(def ^:private raw-fee-integer-gen
  (gen/one-of [(gen/choose 0 1000)
               (gen/choose 0 1000000000)
               (gen/fmap #(* % 1000000) (gen/choose 0 9000000000))
               (gen/elements [1000 1500000000000000 5000 2500000 0])]))

(defn- raw-fee-value-gen
  [n]
  (gen/elements [n (str n) (str " " n " ")]))

(defn- display-parts
  [text]
  (let [[number-text symbol & extra] (str/split (str text) #" ")]
    {:number (js/parseFloat number-text)
     :number-text number-text
     :symbol symbol
     :extra extra}))

(defn- within-display-precision?
  [shown expected]
  (<= (js/Math.abs (- shown expected))
      (+ 5e-9 (* 1e-12 (js/Math.abs expected)))))

(deftest estimate-fee-display-converts-raw-smallest-units-to-chain-units-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [chain canonical-chain-gen
                               spelling-index (gen/choose 0 3)
                               [n value] (gen/bind raw-fee-integer-gen
                                                   (fn [n]
                                                     (gen/tuple (gen/return n)
                                                                (raw-fee-value-gen n))))]
                  (let [spelling (nth (get chain-spellings chain) spelling-index)
                        {:keys [decimals]} (get chain-formats chain)
                        expected (/ n (js/Math.pow 10 decimals))
                        {:keys [number]} (display-parts
                                          (hyperunit/estimate-fee-display value spelling))]
                    (and (js/isFinite number)
                         (within-display-precision? number expected)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest estimate-fee-display-labels-every-known-chain-fee-with-its-symbol-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [chain canonical-chain-gen
                               spelling-index (gen/choose 0 3)
                               n raw-fee-integer-gen
                               as-text? gen/boolean]
                  (let [spelling (nth (get chain-spellings chain) spelling-index)
                        value (if as-text? (str n) n)
                        {:keys [symbol extra]} (display-parts
                                                (hyperunit/estimate-fee-display value spelling))]
                    (and (= (:symbol (get chain-formats chain)) symbol)
                         (empty? extra)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest estimate-fee-display-never-throws-for-arbitrary-inputs-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [value (gen/one-of [gen/any-printable-equatable
                                                  (gen/return nil)
                                                  gen/string-alphanumeric])
                               chain (gen/one-of [gen/any-printable-equatable
                                                  canonical-chain-gen
                                                  (gen/return nil)])]
                  (let [display (hyperunit/estimate-fee-display value chain)]
                    (or (nil? display) (string? display)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private amount-context-deps
  {:transfer-max-amount (fn [_ _] 0)
   :withdraw-max-amount (fn [_ _] 0)
   :withdraw-minimum-amount (fn [_] 0)
   :format-usdc-display str
   :format-usdc-input str
   :non-blank-text (fn [value] (some-> value str str/trim not-empty))
   :estimate-fee-display policy/estimate-fee-display})

(deftest funding-modal-network-fees-show-chain-units-for-the-selected-chain-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [deposit-chain canonical-chain-gen
                               withdraw-chain canonical-chain-gen
                               deposit-fee raw-fee-integer-gen
                               withdraw-fee raw-fee-integer-gen]
                  (let [vm (amounts-vm/with-amount-context
                            {:mode :deposit
                             :selected-deposit-flow-kind :hyperunit-address
                             :selected-withdraw-flow-kind :hyperunit-address
                             :deposit-chain deposit-chain
                             :withdraw-chain withdraw-chain
                             :deposit-chain-fee {:deposit-fee deposit-fee}
                             :withdraw-chain-fee {:withdrawal-fee (str withdraw-fee)}}
                            amount-context-deps)
                        deposit-shown (display-parts (:deposit-network-fee vm))
                        withdraw-shown (display-parts (:withdraw-network-fee vm))]
                    (and (= (:symbol (get chain-formats deposit-chain)) (:symbol deposit-shown))
                         (= (:symbol (get chain-formats withdraw-chain)) (:symbol withdraw-shown))
                         (within-display-precision?
                          (:number deposit-shown)
                          (/ deposit-fee (js/Math.pow 10 (:decimals (get chain-formats deposit-chain)))))
                         (within-display-precision?
                          (:number withdraw-shown)
                          (/ withdraw-fee (js/Math.pow 10 (:decimals (get chain-formats withdraw-chain)))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private base58-chars
  "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz")

(def ^:private solana-lead-chars
  "456789ACDEFGHJKLMNPQRSUVWXYZacdefghijkmnopqrsuvwxyz")

(def ^:private bech32-chars
  "qpzry9x8gf2tvdw0s3jn54khce6mua7l")

(defn- chars-gen
  [alphabet n]
  (gen/fmap #(apply str %) (gen/vector (gen/elements (seq alphabet)) n)))

(def ^:private address-by-format-gen
  {"bitcoin" (gen/fmap #(str "bc1p" %) (chars-gen bech32-chars 58))
   "ethereum" (gen/fmap #(str "0x" %) (chars-gen "0123456789abcdefABCDEF" 40))
   "solana" (gen/bind (gen/choose 31 43)
                      (fn [tail-length]
                        (gen/fmap (fn [[lead tail]] (str lead tail))
                                  (gen/tuple (gen/elements (seq solana-lead-chars))
                                             (chars-gen base58-chars tail-length)))))
   :opaque (gen/fmap #(str "unit-" % "-addr") gen/string-alphanumeric)})

(def ^:private label-gen
  (gen/one-of [(gen/return {:label nil :raw nil})
               (gen/bind canonical-chain-gen
                         (fn [chain]
                           (gen/fmap (fn [spelling] {:label chain :raw spelling})
                                     (gen/elements (get chain-aliases chain)))))
               (gen/elements [{:label "arbitrum" :raw "arbitrum"}
                              {:label "monad" :raw "Monad"}
                              {:label :unknown :raw "mystery-chain"}])]))

(def ^:private address-entry-gen
  (gen/let [address-format (gen/elements ["bitcoin" "ethereum" "solana" :opaque])
            address (get address-by-format-gen address-format)
            {:keys [label raw]} label-gen
            label-field (gen/elements [:sourceCoinType :sourceChain])
            destination (gen/elements ["hyperliquid" "Hyperliquid" "hl" "ethereum"])]
    {:format address-format
     :label label
     :to-hyperliquid? (not= "ethereum" destination)
     :payload (cond-> {:address address
                       :destinationChain destination}
                raw (assoc label-field raw))}))

(def ^:private known-labels
  #{"bitcoin" "ethereum" "solana" "arbitrum" "monad"})

(defn- eligible-for-source?
  [source {:keys [format label to-hyperliquid?]}]
  (and to-hyperliquid?
       (or (= label source)
           (and (not (contains? known-labels label))
                (= format source)))))

(deftest existing-deposit-address-selection-only-reuses-addresses-for-the-requested-chain-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [entries (gen/vector address-entry-gen 0 5)
                               source canonical-chain-gen
                               source-spelling-index (gen/choose 0 4)]
                  (let [source-spelling (nth (get chain-aliases source) source-spelling-index)
                        addresses (mapv (comp funding-hyperunit/normalize-operation-address :payload)
                                        entries)
                        selected (hyperunit-runtime/select-existing-hyperunit-deposit-address
                                  {:operations [] :addresses addresses}
                                  source-spelling
                                  "btc"
                                  "0x1234567890abcdef1234567890abcdef12345678")
                        eligible (filter #(eligible-for-source? source %) entries)
                        eligible-addresses (set (map (comp :address :payload) eligible))
                        labelled (filter #(and (:to-hyperliquid? %) (= source (:label %))) entries)]
                    (cond
                      (empty? eligible) (nil? selected)
                      (seq labelled) (= (get-in (first labelled) [:payload :address])
                                        (:address selected))
                      :else (contains? eligible-addresses (:address selected))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest hyperunit-source-chain-candidates-try-full-name-then-short-alias-for-any-spelling-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [chain canonical-chain-gen
                               spelling-index (gen/choose 0 4)]
                  (let [spelling (nth (get chain-aliases chain) spelling-index)]
                    (= [chain (get short-alias chain)]
                       (common/hyperunit-source-chain-candidates spelling)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private network-failure-phrase-gen
  (gen/elements ["Failed to fetch" "failed to fetch" "NetworkError when attempting to fetch resource."
                 "TypeError: Network request failed" "NETWORKERROR"]))

(deftest hyperunit-request-error-message-explains-network-failures-with-asset-and-network-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [phrase network-failure-phrase-gen
                               prefix gen/string-alphanumeric
                               asset (gen/elements ["btc" "eth" "sol" "fartcoin"])
                               chain canonical-chain-gen]
                  (let [message (address-client/hyperunit-request-error-message
                                 (js/Error. (str prefix " " phrase))
                                 {:asset asset :source-chain chain})]
                    (and (str/includes? message (str/upper-case asset))
                         (str/includes? message (str/capitalize chain))
                         (str/starts-with? message "Unable to reach HyperUnit")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest hyperunit-request-error-message-passes-other-errors-through-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [message (gen/fmap #(str "HyperUnit said " %) gen/string-alphanumeric)
                               chain canonical-chain-gen]
                  (= (str/trim message)
                     (address-client/hyperunit-request-error-message
                      (js/Error. message)
                      {:asset "btc" :source-chain chain}))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- token-text
  [value]
  (some-> value str/trim str/lower-case not-empty))

(deftest operation-address-keeps-a-source-chain-only-label-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [address (address-by-format-gen :opaque)
                               coin-type (gen/one-of [(gen/return nil)
                                                      (gen/elements ["btc" " ETH " "Solana"])])
                               source-chain (gen/one-of [(gen/return nil)
                                                         (gen/elements ["bitcoin" " Ethereum " "SOL"])])]
                  (let [normalized (funding-hyperunit/normalize-operation-address
                                    (cond-> {:address address :destinationChain "hyperliquid"}
                                      coin-type (assoc :sourceCoinType coin-type)
                                      source-chain (assoc :sourceChain source-chain)))]
                    (and (= (token-text source-chain) (:source-chain normalized))
                         (= (or (token-text coin-type) (token-text source-chain))
                            (:source-coin-type normalized))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private own-chain-address-gen
  (gen/one-of [(gen/tuple (gen/return "bitcoin") (address-by-format-gen "bitcoin"))
               (gen/tuple (gen/return "bitcoin")
                          (gen/fmap (fn [[prefix tail]] (str prefix tail))
                                    (gen/tuple (gen/elements ["bc1q" "tb1q" "BC1Q"])
                                               (chars-gen bech32-chars 38))))
               (gen/tuple (gen/return "bitcoin")
                          (gen/fmap (fn [[lead tail]] (str lead tail))
                                    (gen/tuple (gen/elements ["1" "3"])
                                               (chars-gen base58-chars 33))))
               (gen/tuple (gen/elements ["ethereum" "eth" "monad" "plasma"])
                          (address-by-format-gen "ethereum"))
               (gen/tuple (gen/elements ["solana" "sol"]) (address-by-format-gen "solana"))]))

(deftest protocol-address-matches-its-own-source-chain-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[chain address] own-chain-address-gen
                               padding (gen/elements ["" " "])]
                  (true? (common/protocol-address-matches-source-chain? chain (str padding address padding)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest protocol-address-separates-evm-from-non-evm-chains-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [evm-address (address-by-format-gen "ethereum")
                               bitcoin-address (address-by-format-gen "bitcoin")
                               solana-address (address-by-format-gen "solana")
                               evm-chain (gen/elements ["ethereum" "monad" "plasma"])
                               non-evm-chain (gen/elements ["bitcoin" "solana"])]
                  (and (false? (common/protocol-address-matches-source-chain? non-evm-chain evm-address))
                       (false? (common/protocol-address-matches-source-chain? evm-chain bitcoin-address))
                       (false? (common/protocol-address-matches-source-chain? evm-chain solana-address)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- requested-source
  [url]
  (js/decodeURIComponent (first (str/split (second (str/split url #"/gen/" 2)) #"/"))))

(defn- address-response
  [source]
  #js {:ok true
       :status 200
       :json (fn [] (js/Promise.resolve (clj->js {:address (str "addr-" source)})))})

(def ^:private rejected-response
  #js {:ok false
       :status 502
       :json (fn [] (js/Promise.resolve #js {}))
       :text (fn [] (js/Promise.resolve "candidate rejected"))})

(defn- run-source-fallback-case!
  [{:keys [chain spelling accepted]}]
  (let [attempts (atom [])
        original-fetch (.-fetch js/globalThis)
        restore! (fn [outcome]
                   (set! (.-fetch js/globalThis) original-fetch)
                   (assoc outcome :attempts @attempts))]
    (set! (.-fetch js/globalThis)
          (fn [url _init]
            (let [source (requested-source url)]
              (swap! attempts conj source)
              (js/Promise.resolve (if (contains? accepted source)
                                    (address-response source)
                                    rejected-response)))))
    (-> (transport-runtime/fetch-hyperunit-address-with-source-fallbacks!
         "https://unit.test" [] spelling "hyperliquid" "btc"
         "0x1234567890abcdef1234567890abcdef12345678")
        (.then (fn [result] (restore! {:address (:address result)}))
               (fn [_err] (restore! {:address nil}))))))

(defn- source-fallback-failure
  [{:keys [chain accepted] :as case*} {:keys [address attempts]}]
  (let [candidates [chain (get short-alias chain)]
        first-accepted (some #(when (contains? accepted %) %) candidates)
        expected-attempts (if first-accepted
                            (vec (take (inc (.indexOf candidates first-accepted)) candidates))
                            candidates)
        expected-address (some->> first-accepted (str "addr-"))]
    (when-not (and (= expected-attempts attempts)
                   (= expected-address address))
      {:case case* :address address :attempts attempts})))

(def ^:private source-fallback-case-gen
  (gen/let [chain canonical-chain-gen
            spelling-index (gen/choose 0 4)
            full-accepted? gen/boolean
            short-accepted? gen/boolean]
    {:chain chain
     :spelling (nth (get chain-aliases chain) spelling-index)
     :accepted (cond-> #{}
                 full-accepted? (conj chain)
                 short-accepted? (conj (get short-alias chain)))}))

(deftest address-generation-retries-each-source-chain-spelling-in-order-property-test
  (async done
    (let [cases (gen/sample source-fallback-case-gen 60)]
      (-> (reduce (fn [chain* case*]
                    (.then chain*
                           (fn [failures]
                             (.then (run-source-fallback-case! case*)
                                    (fn [outcome]
                                      (if-let [failure (source-fallback-failure case* outcome)]
                                        (conj failures failure)
                                        failures))))))
                  (js/Promise.resolve [])
                  cases)
          (.then (fn [failures]
                   (is (empty? failures) (pr-str (first failures)))
                   (done)))
          (.catch (fn [err]
                    (is false (str "Unexpected source fallback error: " err))
                    (done)))))))

(def ^:private deposit-owner-address
  "0x1234567890abcdef1234567890abcdef12345678")

(def ^:private no-existing-addresses-response
  #js {:ok true
       :status 200
       :json (fn [] (js/Promise.resolve #js {:addresses #js [] :operations #js []}))})

(defn- run-deposit-submit-case!
  [{:keys [spelling asset]} respond]
  (let [generated-sources (atom [])
        original-fetch (.-fetch js/globalThis)
        restore! (fn [response]
                   (set! (.-fetch js/globalThis) original-fetch)
                   {:response response :generated-sources @generated-sources})]
    (set! (.-fetch js/globalThis)
          (fn [url _init]
            (if (str/includes? url "/gen/")
              (let [source (requested-source url)]
                (swap! generated-sources conj source)
                (respond {:kind :gen :source source}))
              (respond {:kind :operations}))))
    (-> (transport-runtime/submit-hyperunit-address-deposit-request!
         (atom {:wallet {:chain-id nil}})
         deposit-owner-address
         {:fromChain spelling :asset asset})
        (.then restore!
               (fn [err] (restore! {:status "unexpected-rejection" :error err}))))))

(defn- run-deposit-cases!
  [cases run-case! failure-of done]
  (-> (reduce (fn [chain* case*]
                (.then chain*
                       (fn [failures]
                         (.then (run-case! case*)
                                (fn [outcome]
                                  (if-let [failure (failure-of case* outcome)]
                                    (conj failures failure)
                                    failures))))))
              (js/Promise.resolve [])
              cases)
      (.then (fn [failures]
               (is (zero? (count failures)) (pr-str (first failures)))
               (done)))
      (.catch (fn [err]
                (is false (str "Unexpected deposit submit error: " err))
                (done)))))

(def ^:private deposit-case-gen
  (gen/let [chain canonical-chain-gen
            spelling-index (gen/choose 0 4)
            asset (gen/elements ["btc" "eth" "sol" "fartcoin"])
            phrase network-failure-phrase-gen]
    {:chain chain
     :spelling (nth (get chain-aliases chain) spelling-index)
     :asset asset
     :phrase phrase}))

(defn- alias-only-responder
  [{:keys [chain]}]
  (let [alias (get short-alias chain)]
    (fn [{:keys [kind source]}]
      (js/Promise.resolve
       (cond
         (= :operations kind) no-existing-addresses-response
         (= alias source) (address-response source)
         :else rejected-response)))))

(deftest deposit-submit-generates-an-address-through-source-chain-fallbacks-property-test
  (async done
    (run-deposit-cases!
     (gen/sample deposit-case-gen 40)
     (fn [case*]
       (run-deposit-submit-case! case* (alias-only-responder case*)))
     (fn [{:keys [chain] :as case*} {:keys [response generated-sources]}]
       (let [alias (get short-alias chain)]
         (when-not (and (= "ok" (:status response))
                        (= (str "addr-" alias) (:deposit-address response))
                        (false? (:reused-address? response))
                        (= [chain alias] generated-sources))
           {:case case* :response response :generated-sources generated-sources})))
     done)))

(deftest deposit-submit-explains-network-failures-with-asset-and-network-property-test
  (async done
    (run-deposit-cases!
     (gen/sample deposit-case-gen 40)
     (fn [{:keys [phrase] :as case*}]
       (run-deposit-submit-case! case*
                                 (fn [_request]
                                   (js/Promise.reject (js/TypeError. phrase)))))
     (fn [{:keys [spelling asset] :as case*} {:keys [response]}]
       (let [error-text (str (:error response))
             network-label (str/capitalize (str/lower-case (str/trim spelling)))]
         (when-not (and (= "err" (:status response))
                        (str/starts-with? error-text "Unable to reach HyperUnit")
                        (str/includes? error-text (str/upper-case asset))
                        (str/includes? error-text network-label))
           {:case case* :response response})))
     done)))
