(ns hyperopen.funding.domain.availability-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.funding.actions :as funding-actions]
            [hyperopen.funding.domain.amounts :as amounts]
            [hyperopen.funding.domain.assets :as assets-domain]
            [hyperopen.funding.domain.availability :as availability]
            [hyperopen.funding.domain.policy :as policy]))

(def ^:private wallet-address
  "0x1234567890abcdef1234567890abcdef12345678")

(def ^:private withdrawable-keys
  [:withdrawable
   :withdrawableUsd
   :withdrawableUSDC
   :availableToWithdraw
   :availableToWithdrawUsd
   :availableToWithdrawUSDC])

(def ^:private usdc-asset
  {:key :usdc :symbol "USDC"})

(defn- cents->amount
  [cents]
  (/ cents 100))

(defn- render-amount
  [amount style]
  (case style
    :number amount
    :string (str amount)
    :padded-string (str "  " amount " ")))

(def ^:private render-style-gen
  (gen/elements [:number :string :padded-string]))

(def ^:private signed-cents-gen
  (gen/one-of [(gen/return 0)
               (gen/choose 1 100)
               (gen/choose 0 50000000)
               (gen/choose -5000000 -1)]))

(def ^:private nonnegative-cents-gen
  (gen/one-of [(gen/return 0)
               (gen/choose 1 100)
               (gen/choose 0 50000000)]))

(def ^:private withdrawable-source-gen
  (gen/one-of
   [(gen/hash-map :kind (gen/return :direct)
                  :key (gen/elements withdrawable-keys)
                  :cents signed-cents-gen
                  :style render-style-gen)
    (gen/hash-map :kind (gen/return :summary)
                  :summary-key (gen/elements [:marginSummary :crossMarginSummary])
                  :account-dollars (gen/choose 0 200000)
                  :margin-dollars (gen/choose 0 200000)
                  :style render-style-gen)]))

(defn- source->fields
  [{:keys [kind key cents style summary-key account-dollars margin-dollars]}]
  (case kind
    :direct {key (render-amount (cents->amount cents) style)}
    :summary {summary-key {:accountValue (render-amount account-dollars style)
                           :totalMarginUsed (render-amount margin-dollars style)}}))

(defn- source->expected-withdrawable
  [{:keys [kind cents account-dollars margin-dollars]}]
  (case kind
    :direct (max 0 (cents->amount cents))
    :summary (max 0 (- account-dollars margin-dollars))))

(defn- clearinghouse-at
  [placement fields]
  (case placement
    :root fields
    :nested {:clearinghouseState fields}))

(defn- spot-usdc-row
  [{:keys [shape total-dollars hold-dollars coin]}]
  (case shape
    :available {:coin coin :available (str total-dollars)}
    :total-hold {:coin coin :total (str total-dollars) :hold (str hold-dollars)}))

(defn- spot-usdc-expected
  [{:keys [shape total-dollars hold-dollars]}]
  (case shape
    :available total-dollars
    :total-hold (max 0 (- total-dollars hold-dollars))))

(def ^:private spot-usdc-gen
  (gen/hash-map :shape (gen/elements [:available :total-hold])
                :total-dollars (gen/choose 0 100000)
                :hold-dollars (gen/choose 0 100000)
                :coin (gen/elements ["USDC" "usdc" " USDC "])))

(defn- withdraw-state
  [{:keys [mode placement source spot]}]
  (cond-> {:wallet {:address wallet-address}
           :webdata2 {:clearinghouseState (clearinghouse-at placement (source->fields source))}}
    mode (assoc :account {:mode mode})
    spot (assoc-in [:spot :clearinghouse-state :balances] [(spot-usdc-row spot)])))

(deftest usdc-withdraw-max-reads-root-or-nested-clearinghouse-equally-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [source withdrawable-source-gen
                               mode (gen/elements [nil :classic])
                               spot (gen/one-of [(gen/return nil) spot-usdc-gen])]
                  (let [expected (source->expected-withdrawable source)
                        root-state (withdraw-state {:mode mode :placement :root :source source :spot spot})
                        nested-state (withdraw-state {:mode mode :placement :nested :source source :spot spot})
                        root-max (availability/withdraw-max-amount root-state usdc-asset)
                        nested-max (availability/withdraw-max-amount nested-state usdc-asset)]
                    (and (== expected root-max)
                         (== expected nested-max)
                         (== expected (policy/withdraw-max-amount nested-state usdc-asset))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest usdc-withdraw-max-is-finite-and-never-negative-property-test
  (let [garbage-gen (gen/elements [nil "" "  " "abc" "NaN-ish" {} [] :keyword])
        value-gen (gen/one-of [garbage-gen
                               (gen/fmap (fn [[cents style]] (render-amount (cents->amount cents) style))
                                         (gen/tuple signed-cents-gen render-style-gen))])
        result (tc/quick-check
                200
                (prop/for-all [mode (gen/elements [nil :classic :unified])
                               placement (gen/elements [:root :nested])
                               fields (gen/map (gen/elements withdrawable-keys) value-gen {:max-elements 3})
                               spot-total (gen/one-of [(gen/return nil) value-gen])]
                  (let [state (cond-> {:webdata2 {:clearinghouseState (clearinghouse-at placement fields)}}
                                mode (assoc :account {:mode mode})
                                (some? spot-total) (assoc-in [:spot :clearinghouse-state :balances]
                                                             [{:coin "USDC" :total spot-total}]))
                        max-amount (availability/withdraw-max-amount state usdc-asset)]
                    (and (number? max-amount)
                         (js/isFinite max-amount)
                         (>= max-amount 0)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest unified-usdc-withdraw-max-uses-spot-usdc-and-classic-ignores-it-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [source withdrawable-source-gen
                               placement (gen/elements [:root :nested])
                               spot spot-usdc-gen]
                  (let [perps-expected (source->expected-withdrawable source)
                        spot-expected (spot-usdc-expected spot)
                        unified (withdraw-state {:mode :unified :placement placement :source source :spot spot})
                        unified-without-spot (withdraw-state {:mode :unified :placement placement :source source})
                        classic (withdraw-state {:mode :classic :placement placement :source source :spot spot})]
                    (and (== spot-expected (availability/withdraw-max-amount unified usdc-asset))
                         (== spot-expected (availability/withdraw-available-amount unified usdc-asset))
                         (== perps-expected (availability/withdraw-max-amount unified-without-spot usdc-asset))
                         (== perps-expected (availability/withdraw-max-amount classic usdc-asset))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- asset-text-fields
  [{:keys [symbol name network]}]
  (keep identity [symbol name network]))

(defn- asset-matches-term?
  [asset term]
  (some (fn [field]
          (str/includes? (str/lower-case field) term))
        (asset-text-fields asset)))

(defn- subsequence?
  [xs ys]
  (loop [xs (seq xs)
         ys (seq ys)]
    (cond
      (nil? xs) true
      (nil? ys) false
      (= (first xs) (first ys)) (recur (next xs) (next ys))
      :else (recur xs (next ys)))))

(defn- randomize-case
  [text upper-flags]
  (apply str (map (fn [ch upper?]
                    (if upper? (str/upper-case ch) (str/lower-case ch)))
                  text
                  (concat upper-flags (repeat false)))))

(def ^:private withdraw-asset-texts
  (vec (mapcat asset-text-fields (assets-domain/withdraw-assets {}))))

(def ^:private search-term-gen
  (gen/one-of
   [(gen/elements ["" "   " "\t"])
    (gen/fmap (fn [[text start len upper-flags left-pad right-pad]]
                (let [start* (mod start (count text))
                      end* (min (count text) (+ start* 1 len))]
                  (str left-pad
                       (randomize-case (subs text start* end*) upper-flags)
                       right-pad)))
              (gen/tuple (gen/elements withdraw-asset-texts)
                         gen/nat
                         (gen/choose 0 6)
                         (gen/vector gen/boolean 0 8)
                         (gen/elements ["" " " "  "])
                         (gen/elements ["" " " "\t"])))
    gen/string-alphanumeric]))

(deftest withdraw-assets-filtered-is-exactly-the-matching-subsequence-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [raw-term search-term-gen
                               spot (gen/one-of [(gen/return nil) spot-usdc-gen])]
                  (let [state (cond-> {:wallet {:address wallet-address}}
                                spot (assoc-in [:spot :clearinghouse-state :balances] [(spot-usdc-row spot)]))
                        term (str/lower-case (str/trim raw-term))
                        all-assets (availability/withdraw-assets state)
                        filtered (availability/withdraw-assets-filtered state {:withdraw-search-input raw-term})]
                    (if (str/blank? term)
                      (= all-assets filtered)
                      (and (subsequence? filtered all-assets)
                           (every? #(asset-matches-term? % term) filtered)
                           (= (count filtered)
                              (count (filter #(asset-matches-term? % term) all-assets))))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private non-usdc-withdraw-coins
  (vec (keep (fn [{:keys [key symbol spot-coin]}]
               (when (not= :usdc key)
                 {:key key :coin (or spot-coin symbol)}))
             (assets-domain/withdraw-assets {}))))

(def ^:private spot-holding-gen
  (gen/hash-map :present? gen/boolean
                :shape (gen/elements [:available :total-hold])
                :total-cents nonnegative-cents-gen
                :hold-cents nonnegative-cents-gen
                :coin-case (gen/elements [:upper :lower :padded])))

(defn- holding-row
  [symbol {:keys [shape total-cents hold-cents coin-case]}]
  (let [coin (case coin-case
               :upper symbol
               :lower (str/lower-case symbol)
               :padded (str " " symbol " "))]
    (case shape
      :available {:coin coin :available (str (cents->amount total-cents))}
      :total-hold {:coin coin
                   :total (str (cents->amount total-cents))
                   :hold (str (cents->amount hold-cents))})))

(defn- holding-expected
  [{:keys [present? shape total-cents hold-cents]}]
  (cond
    (not present?) 0
    (= :available shape) (cents->amount total-cents)
    :else (cents->amount (max 0 (- total-cents hold-cents)))))

(defn- row-annotation-matches?
  [row expected]
  (let [expected-text (amounts/amount->text expected)]
    (and (== expected (:available-amount row))
         (= expected-text (:available-detail-display row))
         (= (if (pos? expected) expected-text "-") (:available-display row)))))

(deftest withdraw-asset-rows-carry-each-assets-own-available-balance-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [source withdrawable-source-gen
                               placement (gen/elements [:root :nested])
                               holdings (gen/vector spot-holding-gen (count non-usdc-withdraw-coins))]
                  (let [holding-by-key (zipmap (map :key non-usdc-withdraw-coins) holdings)
                        state (assoc-in (withdraw-state {:mode :classic :placement placement :source source})
                                        [:spot :clearinghouse-state :balances]
                                        (vec (keep (fn [[{:keys [coin]} holding]]
                                                     (when (:present? holding)
                                                       (holding-row coin holding)))
                                                   (map vector non-usdc-withdraw-coins holdings))))
                        expected-for (fn [{:keys [key]}]
                                       (if (= :usdc key)
                                         (source->expected-withdrawable source)
                                         (holding-expected (get holding-by-key key))))
                        rows (availability/withdraw-assets state)
                        vm-rows (:withdraw-assets
                                 (funding-actions/funding-modal-view-model
                                  (assoc-in state [:funding-ui :modal]
                                            {:open? true :mode :withdraw :withdraw-step :asset-select})))]
                    (and (= (mapv :key (assets-domain/withdraw-assets state)) (mapv :key rows))
                         (every? #(row-annotation-matches? % (expected-for %)) rows)
                         (= (count rows) (count vm-rows))
                         (every? #(row-annotation-matches? % (expected-for %)) vm-rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private dex-name-gen
  (gen/such-that (fn [dex]
                   (let [trimmed (str/trim dex)]
                     (and (seq trimmed)
                          (not= "spot" (str/lower-case trimmed)))))
                 (gen/one-of [(gen/elements ["xyz" "flx" "vntl" " xyz " "km"])
                              gen/string-alphanumeric])
                 100))

(def ^:private pooled-account-gen
  (gen/elements [{:mode :unified}
                 {:mode :classic :abstraction-raw "dexAbstraction"}
                 {:mode :classic :abstraction-raw " DexAbstraction "}
                 {:mode nil :abstraction-raw "dexabstraction"}]))

(def ^:private named-bucket-gen
  (gen/one-of [(gen/return :absent)
               (gen/return {})
               (gen/fmap (fn [cents] {:withdrawable (str (cents->amount cents))})
                         nonnegative-cents-gen)]))

(defn- pooled-transfer-state
  [account dex default-cents named-bucket]
  {:wallet {:address wallet-address}
   :account account
   :spot {:meta {:tokens [{:index 0
                           :name "USDC"
                           :tokenId "0x6d1e7cde53ba9467b783cb7c530ce054"}]}
          :clearinghouse-state {:balances []}}
   :webdata2 {:clearinghouseState {:withdrawable (str (cents->amount default-cents))}}
   :perp-dex-clearinghouse (if (= :absent named-bucket)
                             {}
                             {(str/trim dex) named-bucket})})

(deftest pooled-named-dex-perps-to-spot-max-is-default-perps-balance-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [account pooled-account-gen
                               dex dex-name-gen
                               default-cents nonnegative-cents-gen
                               named-bucket named-bucket-gen]
                  (let [state (pooled-transfer-state account dex default-cents named-bucket)
                        modal {:to-perp? false :transfer-dex dex}]
                    (== (cents->amount default-cents)
                        (availability/transfer-max-amount state modal)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest pooled-named-dex-perps-to-spot-preview-validates-against-default-perps-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [account pooled-account-gen
                               dex dex-name-gen
                               default-cents (gen/choose 1 50000000)
                               named-bucket named-bucket-gen
                               amount-fraction (gen/choose 1 1000)
                               excess-cents (gen/choose 1 1000000)]
                  (let [state (pooled-transfer-state account dex default-cents named-bucket)
                        within-cents (max 1 (quot (* default-cents amount-fraction) 1000))
                        within (policy/transfer-preview state {:to-perp? false
                                                               :transfer-dex dex
                                                               :amount-input (str (cents->amount within-cents))})
                        beyond (policy/transfer-preview state {:to-perp? false
                                                               :transfer-dex dex
                                                               :amount-input (str (cents->amount (+ default-cents excess-cents)))})]
                    (and (true? (:ok? within))
                         (= "" (get-in within [:request :action :sourceDex]))
                         (= "spot" (get-in within [:request :action :destinationDex]))
                         (false? (:ok? beyond))
                         (= "Amount exceeds available balance." (:display-message beyond))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest siloed-named-dex-perps-to-spot-max-stays-the-named-bucket-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [account (gen/elements [nil
                                                      {:mode :classic}
                                                      {:mode :classic :abstraction-raw "default"}
                                                      {:mode :classic :abstraction-raw "disabled"}])
                               dex dex-name-gen
                               default-cents nonnegative-cents-gen
                               named-cents nonnegative-cents-gen]
                  (let [state (pooled-transfer-state account dex default-cents
                                                     {:withdrawable (str (cents->amount named-cents))})]
                    (== (cents->amount named-cents)
                        (availability/transfer-max-amount state {:to-perp? false :transfer-dex dex})))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
