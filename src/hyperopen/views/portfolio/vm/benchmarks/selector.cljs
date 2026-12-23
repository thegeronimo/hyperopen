(ns hyperopen.views.portfolio.vm.benchmarks.selector
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.portfolio.actions :as portfolio-actions]
            [hyperopen.views.portfolio.vm.benchmarks.market-signature :as market-signature]
            [hyperopen.views.portfolio.vm.utils :as vm-utils]))

(def ^:private vault-benchmark-prefix
  "vault:")

(def ^:private max-vault-benchmark-options
  100)

(def ^:private empty-vault-benchmark-rows-signature
  {:count 0
   :rolling-hash 1
   :xor-hash 0})

(defn- parse-cache-order
  [value]
  (let [parsed (cond
                 (number? value) value
                 (string? value) (js/parseInt value 10)
                 :else js/NaN)]
    (when (and (number? parsed)
               (not (js/isNaN parsed)))
      (js/Math.floor parsed))))

(defn market-type-token
  [value]
  (cond
    (keyword? value) value
    (string? value) (some-> value str/trim str/lower-case keyword)
    :else nil))

(defn benchmark-open-interest
  [market]
  (let [open-interest (vm-utils/optional-number (:openInterest market))]
    (if (vm-utils/finite-number? open-interest)
      open-interest
      0)))

(defn benchmark-option-label
  [market]
  (let [symbol (some-> (:symbol market) str str/trim)
        coin (some-> (:coin market) str str/trim)
        dex (some-> (:dex market) str str/trim str/upper-case)
        market-type (market-type-token (:market-type market))
        type-label (case market-type
                     :spot "SPOT"
                     :perp "PERP"
                     nil)
        primary-label (or symbol coin "")]
    (cond
      (and (seq dex) (seq type-label)) (str primary-label " (" dex " " type-label ")")
      (seq type-label) (str primary-label " (" type-label ")")
      :else primary-label)))

(defn benchmark-option-rank
  [market]
  [(- (benchmark-open-interest market))
   (or (parse-cache-order (:cache-order market))
       js/Number.MAX_SAFE_INTEGER)
   (str/lower-case (or (some-> (:symbol market) str str/trim) ""))
   (str/lower-case (or (some-> (:coin market) str str/trim) ""))
   (str/lower-case (or (some-> (:key market) str str/trim) ""))])

(defn- normalize-vault-address
  [value]
  (some-> value str str/trim str/lower-case))

(defn vault-benchmark-value
  [vault-address]
  (str vault-benchmark-prefix vault-address))

(defn vault-benchmark-address
  [benchmark]
  (let [benchmark* (some-> benchmark str str/trim)
        benchmark-lower (some-> benchmark* str/lower-case)]
    (when (and (seq benchmark-lower)
               (str/starts-with? benchmark-lower vault-benchmark-prefix))
      (normalize-vault-address (subs benchmark* (count vault-benchmark-prefix))))))

(defn- short-address
  [address]
  (when (and (string? address)
             (>= (count address) 10))
    (str (subs address 0 6)
         "..."
         (subs address (- (count address) 4)))))

(defn trader-benchmark-label
  [value]
  (when-let [address (or (portfolio-actions/trader-benchmark-address value)
                         (account-context/normalize-address value))]
    (str "Trader " (or (short-address address) address))))

(defn- trader-benchmark-option
  [address]
  (when-let [value (portfolio-actions/trader-benchmark-value address)]
    {:value value
     :label (trader-benchmark-label value)}))

(defn- searched-trader-benchmark-option
  [search]
  (when-let [address (or (portfolio-actions/trader-benchmark-address search)
                         (account-context/normalize-address search))]
    (trader-benchmark-option address)))

(defn benchmark-vault-tvl
  [row]
  (let [tvl (vm-utils/optional-number (:tvl row))]
    (if (vm-utils/finite-number? tvl)
      tvl
      0)))

(defn benchmark-vault-name
  [row]
  (some-> (:name row) str str/trim))

(defn benchmark-vault-option-rank
  [row]
  [(- (benchmark-vault-tvl row))
   (str/lower-case (or (benchmark-vault-name row) ""))
   (str/lower-case (or (normalize-vault-address (:vault-address row)) ""))])

(defn benchmark-vault-row-signature
  [row]
  (hash [(normalize-vault-address (:vault-address row))
         (benchmark-vault-name row)
         (benchmark-vault-tvl row)
         (get-in row [:relationship :type])]))

(defn benchmark-vault-rows-signature
  [rows]
  (reduce (fn [{:keys [count rolling-hash xor-hash] :as signature} row]
            (if (map? row)
              (let [row-hash (benchmark-vault-row-signature row)]
                {:count (inc count)
                 :rolling-hash (market-signature/mix-benchmark-markets-hash rolling-hash row-hash)
                 :xor-hash (bit-xor (bit-or xor-hash 0) (bit-or row-hash 0))})
              signature))
          empty-vault-benchmark-rows-signature
          (or rows [])))

(defn benchmark-vault-row?
  [row]
  (and (map? row)
       (seq (normalize-vault-address (:vault-address row)))
       (not= :child (get-in row [:relationship :type]))))

(defn eligible-vault-benchmark-rows
  [rows]
  (->> (or rows [])
       (filter benchmark-vault-row?)
       (sort-by benchmark-vault-option-rank)
       (take max-vault-benchmark-options)
       vec))

(defn build-vault-benchmark-selector-options
  [rows]
  (let [top-rows (eligible-vault-benchmark-rows rows)]
    (->> top-rows
         (reduce (fn [{:keys [seen options]} row]
                   (if-let [vault-address (normalize-vault-address (:vault-address row))]
                     (if (contains? seen vault-address)
                       {:seen seen
                        :options options}
                       (let [name (or (benchmark-vault-name row)
                                      vault-address)]
                         {:seen (conj seen vault-address)
                          :options (conj options
                                         {:value (vault-benchmark-value vault-address)
                                          :label (str name " (VAULT)")
                                          :tvl (benchmark-vault-tvl row)})}))
                     {:seen seen
                      :options options}))
                 {:seen #{}
                  :options []})
         :options
         vec)))

(defn build-benchmark-selector-options
  [markets]
  (let [ordered-markets (->> (or markets [])
                             (filter map?)
                             (sort-by benchmark-option-rank))]
    (->> ordered-markets
         (reduce (fn [{:keys [seen options]} market]
                   (if-let [coin (portfolio-actions/normalize-portfolio-returns-benchmark-coin
                                  (:coin market))]
                     (if (contains? seen coin)
                       {:seen seen
                        :options options}
                       {:seen (conj seen coin)
                        :options (conj options
                                       {:value coin
                                        :label (benchmark-option-label market)
                                        :open-interest (benchmark-open-interest market)})})
                     {:seen seen
                      :options options}))
                 {:seen #{}
                  :options []})
         :options
         vec)))

(defonce benchmark-selector-options-cache
  (atom nil))

(defonce eligible-vault-benchmark-rows-cache
  (atom nil))

(defonce vault-benchmark-selector-options-cache
  (atom nil))

(defonce returns-benchmark-selector-model-cache
  (atom nil))

(defonce returns-benchmark-selector-derived-cache
  (atom nil))

(defn memoized-eligible-vault-benchmark-rows
  [rows]
  (let [cache @eligible-vault-benchmark-rows-cache]
    (cond
      (and (map? cache)
           (identical? rows (:rows cache)))
      (:eligible-rows cache)

      :else
      (let [rows-signature (benchmark-vault-rows-signature rows)]
        (if (and (map? cache)
                 (= rows-signature (:rows-signature cache)))
          (do
            (reset! eligible-vault-benchmark-rows-cache (assoc cache
                                                               :rows rows
                                                               :rows-signature rows-signature))
            (:eligible-rows cache))
          (let [eligible-rows (eligible-vault-benchmark-rows rows)]
            (reset! eligible-vault-benchmark-rows-cache {:rows rows
                                                         :rows-signature rows-signature
                                                         :eligible-rows eligible-rows})
            eligible-rows))))))

(def ^:dynamic *build-benchmark-selector-options*
  build-benchmark-selector-options)

(def ^:dynamic *build-vault-benchmark-selector-options*
  build-vault-benchmark-selector-options)

(defn- memoized-benchmark-selector-options-result
  [markets]
  (let [cache @benchmark-selector-options-cache]
    (cond
      (and (map? cache)
           (identical? markets (:markets cache)))
      cache

      :else
      (let [signature (market-signature/benchmark-markets-signature markets)]
        (if (and (map? cache)
                 (= signature (:markets-signature cache)))
          (do
            (reset! benchmark-selector-options-cache (assoc cache
                                                            :markets markets
                                                            :markets-signature signature))
            @benchmark-selector-options-cache)
          (let [options (*build-benchmark-selector-options* markets)]
            (reset! benchmark-selector-options-cache {:markets markets
                                                      :markets-signature signature
                                                      :options options})
            @benchmark-selector-options-cache))))))

(defn memoized-benchmark-selector-options
  [markets]
  (:options (memoized-benchmark-selector-options-result markets)))

(defn- memoized-vault-benchmark-selector-options-result
  [rows]
  (let [cache @vault-benchmark-selector-options-cache]
    (cond
      (and (map? cache)
           (identical? rows (:rows cache)))
      cache

      :else
      (let [rows-signature (benchmark-vault-rows-signature rows)]
        (if (and (map? cache)
                 (= rows-signature (:rows-signature cache)))
          (do
            (reset! vault-benchmark-selector-options-cache (assoc cache
                                                                  :rows rows
                                                                  :rows-signature rows-signature))
            @vault-benchmark-selector-options-cache)
          (let [options (*build-vault-benchmark-selector-options* rows)]
            (reset! vault-benchmark-selector-options-cache {:rows rows
                                                            :rows-signature rows-signature
                                                            :options options})
            @vault-benchmark-selector-options-cache))))))

(defn memoized-vault-benchmark-selector-options
  [rows]
  (:options (memoized-vault-benchmark-selector-options-result rows)))

(defn reset-portfolio-vm-cache!
  []
  (reset! benchmark-selector-options-cache nil)
  (reset! eligible-vault-benchmark-rows-cache nil)
  (reset! vault-benchmark-selector-options-cache nil)
  (reset! returns-benchmark-selector-derived-cache nil)
  (reset! returns-benchmark-selector-model-cache nil))

(defn- suggestions-shown?
  [state]
  (or (boolean (get-in state [:portfolio-ui :returns-benchmark-suggestions-open?]))
      (not (str/blank? (str (get-in state [:portfolio-ui :returns-benchmark-search]))))))

(defn- market-options-result
  "Options ranked by open interest. While the suggestions are not shown only the
  names in them are, so the last result stands until a name changes."
  [state]
  (let [markets (get-in state [:asset-selector :markets])
        cache @benchmark-selector-options-cache]
    (if (and (map? cache)
             (not (suggestions-shown? state))
             (market-signature/same-market-names? markets (:markets cache)))
      cache
      (memoized-benchmark-selector-options-result markets))))

(defn- benchmark-selector-options-result
  [state]
  (let [market-result (market-options-result state)
        vault-result (memoized-vault-benchmark-selector-options-result
                      (get-in state [:vaults :merged-index-rows]))]
    {:options (into (vec (:options market-result))
                    (:options vault-result))
     :options-signature {:markets (:markets-signature market-result)
                         :vault-rows (:rows-signature vault-result)}}))

(defn benchmark-selector-options
  [state]
  (:options (benchmark-selector-options-result state)))

(defn normalize-benchmark-search-query
  [value]
  (-> (or value "")
      str
      str/trim
      str/lower-case))

(defn benchmark-option-matches-search?
  [option search-query]
  (or (str/blank? search-query)
      (str/includes? (str/lower-case (or (:label option) "")) search-query)
      (str/includes? (str/lower-case (or (:value option) "")) search-query)))

(def ^:dynamic *benchmark-option-matches-search?*
  benchmark-option-matches-search?)

(defn selected-returns-benchmark-coins
  [state]
  (let [coins (portfolio-actions/normalize-portfolio-returns-benchmark-coins
               (get-in state [:portfolio-ui :returns-benchmark-coins]))]
    (if (seq coins)
      coins
      (if-let [legacy-coin (portfolio-actions/normalize-portfolio-returns-benchmark-coin
                            (get-in state [:portfolio-ui :returns-benchmark-coin]))]
        [legacy-coin]
        []))))

(defn selected-benchmark-options
  [options selected-coins]
  (let [options-by-coin (into {} (map (juxt :value identity)) options)]
    (mapv (fn [coin]
            (or (get options-by-coin coin)
                (when-let [label (trader-benchmark-label coin)]
                  {:value coin
                   :label label
                   :open-interest 0})
                {:value coin
                 :label coin
                 :open-interest 0}))
          selected-coins)))

(defn- memoized-returns-benchmark-selector-derived
  [state]
  (let [{:keys [options options-signature]} (benchmark-selector-options-result state)
        option-values (into #{} (map :value) options)
        selected-coins (->> (selected-returns-benchmark-coins state)
                            (filter (fn [coin]
                                      (if (vault-benchmark-address coin)
                                        (contains? option-values coin)
                                        true)))
                            vec)
        search (or (get-in state [:portfolio-ui :returns-benchmark-search]) "")
        cache @returns-benchmark-selector-derived-cache]
    (if (and (map? cache)
             (= options-signature (:options-signature cache))
             (= selected-coins (:selected-coins cache))
             (= search (:search cache)))
      cache
      (let [selected-coin-set (set selected-coins)
            search-query (normalize-benchmark-search-query search)
            trader-option (searched-trader-benchmark-option search-query)
            candidate-options (cond->> options
                                trader-option (cons trader-option))
            selected-options (selected-benchmark-options options selected-coins)
            candidates (if (str/blank? search-query)
                         (->> options
                              (remove (fn [{:keys [value]}]
                                        (contains? selected-coin-set value)))
                              vec)
                         (->> candidate-options
                              (remove (fn [{:keys [value]}]
                                        (contains? selected-coin-set value)))
                              (filter #(*benchmark-option-matches-search?* % search-query))
                              vec))
            top-coin (some-> candidates first :value)
            empty-message (cond
                            (seq candidates) nil
                            (empty? options) "No benchmark symbols available."
                            (seq search-query) "No matching symbols."
                            :else "All symbols selected.")
            label-options (into (vec options)
                                (keep (fn [coin]
                                        (when-let [address (portfolio-actions/trader-benchmark-address coin)]
                                          (trader-benchmark-option address))))
                                selected-coins)
            label-options (cond-> label-options
                            trader-option (conj trader-option))
            derived {:options-signature options-signature
                     :selected-coins selected-coins
                     :search search
                     :selected-options selected-options
                     :candidates candidates
                     :top-coin top-coin
                     :empty-message empty-message
                     :label-by-coin (into {} (map (juxt :value :label)) label-options)}]
        (reset! returns-benchmark-selector-derived-cache derived)
        derived))))

(defn returns-benchmark-selector-model
  [state]
  (let [derived (memoized-returns-benchmark-selector-derived state)
        suggestions-open? (boolean (get-in state [:portfolio-ui :returns-benchmark-suggestions-open?]))
        cache @returns-benchmark-selector-model-cache]
    (if (and (map? cache)
             (= (:options-signature derived) (:options-signature cache))
             (= (:selected-coins derived) (:selected-coins cache))
             (= (:search derived) (:search cache))
             (= suggestions-open? (:suggestions-open? cache)))
      (:model cache)
      (let [model (-> derived
                      (dissoc :options-signature :search)
                      (assoc :coin-search (:search derived)
                             :suggestions-open? suggestions-open?))]
        (reset! returns-benchmark-selector-model-cache {:options-signature (:options-signature derived)
                                                        :selected-coins (:selected-coins derived)
                                                        :search (:search derived)
                                                        :suggestions-open? suggestions-open?
                                                        :model model})
        model))))
