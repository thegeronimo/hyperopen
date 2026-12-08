(ns hyperopen.funding.application.modal-commands-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.domain.assets :as assets-domain]))

(def ^:private modal-path
  [:funding-ui :modal])

(def ^:private untouched-modal-keys
  [:mode :deposit-search-input :withdraw-search-input :to-perp? :transfer-dex :send-token])

(defn- saved-modal
  [effects]
  (some (fn [[effect-id path value]]
          (when (and (= :effects/save effect-id) (= modal-path path))
            value))
        effects))

(defn- randomize-case
  [text upper-flags]
  (apply str (map (fn [ch upper?]
                    (if upper? (str/upper-case ch) (str/lower-case ch)))
                  text
                  (concat upper-flags (repeat false)))))

(def ^:private deposit-asset-keys
  (mapv :key (assets-domain/deposit-assets {})))

(def ^:private deposit-asset-choice-gen
  (gen/fmap (fn [[asset-key style upper-flags]]
              {:expected asset-key
               :raw (case style
                      :keyword asset-key
                      :string (name asset-key)
                      :cased-padded (str "  " (randomize-case (name asset-key) upper-flags) " "))})
            (gen/tuple (gen/elements deposit-asset-keys)
                       (gen/elements [:keyword :string :cased-padded])
                       (gen/vector gen/boolean 0 6))))

(def ^:private text-gen
  (gen/one-of [(gen/elements ["" "12" "0.5" "1,000" "abc"])
               gen/string-alphanumeric]))

(def ^:private prior-deposit-modal-gen
  (gen/hash-map :open? (gen/return true)
                :mode (gen/elements [:deposit :withdraw :transfer :send])
                :deposit-step (gen/elements [:asset-select :amount-entry "amount-entry"])
                :amount-input text-gen
                :error (gen/elements [nil "Boom" "Amount too small"])
                :deposit-selected-asset-key (gen/one-of [(gen/return nil) (gen/elements deposit-asset-keys)])
                :deposit-generated-address (gen/elements [nil "bc1generated"])
                :deposit-generated-asset-key (gen/elements [nil :btc])
                :deposit-search-input text-gen
                :withdraw-search-input text-gen
                :to-perp? gen/boolean
                :transfer-dex (gen/elements ["" "xyz"])
                :send-token (gen/elements [nil "USDC"])))

(defn- state-with-modal
  ([modal]
   (state-with-modal modal "0x1234567890abcdef1234567890abcdef12345678"))
  ([modal wallet]
   {:wallet {:address wallet}
    :funding-ui {:modal modal}}))

(defn- untouched?
  [before after]
  (= (select-keys before untouched-modal-keys)
     (select-keys after untouched-modal-keys)))

(deftest selecting-a-deposit-asset-advances-to-amount-entry-with-a-cleared-amount-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [prior prior-deposit-modal-gen
                               {:keys [raw expected]} deposit-asset-choice-gen
                               via-select-action? gen/boolean]
                  (let [state (state-with-modal prior)
                        effects (if via-select-action?
                                  (funding-actions/select-funding-deposit-asset state raw)
                                  (funding-actions/set-funding-modal-field state [:deposit-selected-asset-key] raw))
                        modal (saved-modal effects)]
                    (and (= :amount-entry (:deposit-step modal))
                         (= "" (:amount-input modal))
                         (= expected (:deposit-selected-asset-key modal))
                         (nil? (:error modal))
                         (nil? (:deposit-generated-address modal))
                         (nil? (:deposit-generated-asset-key modal))
                         (untouched? prior modal)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private raw-deposit-step-gen
  (gen/elements [:asset-select :amount-entry "asset-select" " Asset-Select " "amount-entry"
                 " AMOUNT-ENTRY" :bogus nil "x"]))

(defn- expected-deposit-step
  [raw]
  (if (or (= :amount-entry raw)
          (and (string? raw) (= "amount-entry" (str/lower-case (str/trim raw)))))
    :amount-entry
    :asset-select))

(deftest returning-to-deposit-asset-select-clears-amount-and-amount-entry-keeps-it-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [prior prior-deposit-modal-gen
                               raw-step raw-deposit-step-gen
                               via-return-action? gen/boolean]
                  (let [state (state-with-modal prior)
                        effects (if via-return-action?
                                  (funding-actions/return-to-funding-deposit-asset-select state)
                                  (funding-actions/set-funding-modal-field state [:deposit-step] raw-step))
                        step (if via-return-action? :asset-select (expected-deposit-step raw-step))
                        modal (saved-modal effects)]
                    (and (= step (:deposit-step modal))
                         (= (if (= :asset-select step) "" (:amount-input prior))
                            (:amount-input modal))
                         (= (:deposit-selected-asset-key prior) (:deposit-selected-asset-key modal))
                         (untouched? prior modal)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private hex-char-gen
  (gen/elements (vec "0123456789abcdef")))

(def ^:private wallet-choice-gen
  (gen/one-of
   [(gen/fmap (fn [[hex-chars upper-flags padded?]]
                (let [canonical (str "0x" (apply str hex-chars))]
                  {:raw (cond-> (str "0x" (randomize-case (apply str hex-chars) upper-flags))
                          padded? (#(str " " % "  ")))
                   :expected canonical}))
              (gen/tuple (gen/vector hex-char-gen 40)
                         (gen/vector gen/boolean 0 40)
                         gen/boolean))
    (gen/fmap (fn [raw] {:raw raw :expected ""})
              (gen/elements [nil "" "   " "0x123" "not-an-address"
                             "0x1234567890abcdef1234567890abcdef1234567"]))]))

(def ^:private withdraw-asset-raw-gen
  (gen/one-of [(gen/elements (mapv :key (assets-domain/withdraw-assets {})))
               (gen/elements [:usdt :nope nil "BTC" " eth " "garbage"])]))

(def ^:private prior-withdraw-modal-gen
  (gen/hash-map :open? (gen/return true)
                :mode (gen/return :withdraw)
                :withdraw-step (gen/elements [:asset-select :amount-entry])
                :amount-input text-gen
                :destination-input (gen/one-of [(gen/elements ["" "0xdeadbeef" "bc1stale"])
                                                gen/string-alphanumeric])
                :withdraw-search-input text-gen
                :deposit-search-input text-gen
                :to-perp? gen/boolean
                :transfer-dex (gen/elements ["" "xyz"])
                :send-token (gen/elements [nil "USDC"])))

(deftest selecting-a-withdraw-asset-defaults-destination-to-connected-wallet-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [prior prior-withdraw-modal-gen
                               {:keys [raw expected]} wallet-choice-gen
                               asset-raw withdraw-asset-raw-gen
                               via-select-action? gen/boolean]
                  (let [state (state-with-modal prior raw)
                        effects (if via-select-action?
                                  (funding-actions/select-funding-withdraw-asset state asset-raw)
                                  (funding-actions/set-funding-modal-field state [:withdraw-selected-asset-key] asset-raw))
                        modal (saved-modal effects)]
                    (and (= expected (:destination-input modal))
                         (= :amount-entry (:withdraw-step modal))
                         (= "" (:amount-input modal))
                         (untouched? prior modal)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest editing-other-withdraw-fields-never-rewrites-the-destination-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [prior prior-withdraw-modal-gen
                               {:keys [raw]} wallet-choice-gen
                               [path value] (gen/one-of
                                             [(gen/tuple (gen/return [:amount-input]) text-gen)
                                              (gen/tuple (gen/return [:withdraw-search-input]) text-gen)
                                              (gen/tuple (gen/return [:withdraw-step])
                                                         (gen/elements [:asset-select :amount-entry]))])]
                  (let [state (state-with-modal prior raw)
                        modal (saved-modal (funding-actions/set-funding-modal-field state path value))]
                    (= (:destination-input prior) (:destination-input modal)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
