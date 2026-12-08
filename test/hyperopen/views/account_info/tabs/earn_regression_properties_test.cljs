(ns hyperopen.views.account-info.tabs.earn-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.tabs.earn :as earn-tab]
            [hyperopen.views.earn-view :as earn-view]
            [hyperopen.views.earn.vm :as earn-vm]))

(def ^:private minus "−")

(def ^:private color-token-pattern #"^text-(trading-text|ho-)")

(defn- color-tokens
  [node]
  (filterv #(re-find color-token-pattern %) (hiccup/class-values (:class (hiccup/node-attrs node)))))

(defn- td-nodes
  [root]
  (hiccup/find-all-nodes root #(= :td (first %))))

(defn- tr-nodes
  [root]
  (hiccup/find-all-nodes root #(= :tr (first %))))

(def ^:private gen-label
  (gen/fmap #(str/join %) (gen/vector gen/char-alphanumeric 1 8)))

(def ^:private gen-token
  (gen/elements ["0" "150" "235" "268"]))

(def ^:private gen-kind
  (gen/elements [:supplied :collateral :borrowed]))

(def ^:private gen-position
  (gen/let [kind gen-kind
            token gen-token
            amount gen-label
            value gen-label
            apy gen-label
            interest gen-label
            symbol gen-label
            ltv-label (gen/one-of [(gen/return nil) gen-label])]
    {:key (str token "-" (name kind))
     :token token
     :symbol symbol
     :kind kind
     :amount amount
     :value value
     :apy apy
     :interest interest
     :ltv-label ltv-label}))

(def ^:private gen-positions
  (gen/vector gen-position 1 6))

(def ^:private gen-by-token-maps
  (gen/tuple (gen/map gen-token gen-label)
             (gen/map gen-token gen/boolean)))

(def ^:private summary-fixture
  {:health-factor "130%" :health-status :safe :limit-used-label "40%"
   :liquidation-px "$1" :primary-collateral-symbol "HYPE" :net-apy "5%" :has-debt? true})

(defn- tab-view
  [positions utilization-by-token above-kink-by-token]
  (earn-tab/earn-tab-content
   {:earn {:positions positions
           :summary summary-fixture
           :utilization-by-token utilization-by-token
           :above-kink-by-token above-kink-by-token}}))

(defn- body-rows
  [view]
  (-> view
      (hiccup/find-first-node #(= :tbody (first %)))
      tr-nodes))

(defn- cell-text
  [td]
  (str/join (filter string? (hiccup/collect-strings td))))

(deftest account-earn-tab-cells-carry-exactly-one-color-class-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [positions gen-positions
                               [util kink] gen-by-token-maps]
                  (let [tds (->> (tab-view positions util kink) body-rows (mapcat td-nodes))]
                    (and (seq tds)
                         (every? #(= 1 (count (color-tokens %))) tds)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-earn-tab-apy-and-interest-cells-follow-position-kind-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [positions gen-positions
                               [util kink] gen-by-token-maps]
                  (let [rows (body-rows (tab-view positions util kink))]
                    (every? (fn [[{:keys [kind apy interest]} row]]
                              (let [tds (vec (td-nodes row))
                                    expected (case kind
                                               :supplied "text-ho-buy"
                                               :borrowed "text-ho-sell"
                                               "text-ho-text-dim")]
                                (and (= [expected] (color-tokens (tds 4)))
                                     (= [expected] (color-tokens (tds 5)))
                                     (= apy (cell-text (tds 4)))
                                     (= interest (cell-text (tds 5))))))
                            (map vector positions rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-earn-tab-borrowed-amounts-are-negative-and-sell-toned-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [positions gen-positions
                               [util kink] gen-by-token-maps]
                  (let [rows (body-rows (tab-view positions util kink))]
                    (every? (fn [[{:keys [kind amount value]} row]]
                              (let [tds (vec (td-nodes row))
                                    amount-text (cell-text (tds 2))
                                    value-text (cell-text (tds 3))]
                                (if (= :borrowed kind)
                                  (and (= (str minus amount) amount-text)
                                       (= (str minus value) value-text)
                                       (= ["text-ho-sell"] (color-tokens (tds 2))))
                                  (and (= amount amount-text)
                                       (= value value-text)
                                       (= ["text-trading-text"] (color-tokens (tds 2)))))))
                            (map vector positions rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-earn-tab-collateral-type-cell-shows-ltv-label-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [positions gen-positions
                               [util kink] gen-by-token-maps]
                  (let [rows (body-rows (tab-view positions util kink))]
                    (every? (fn [[{:keys [kind ltv-label]} row]]
                              (let [type-td (second (td-nodes row))
                                    text (cell-text type-td)]
                                (and (= [(case kind
                                           :supplied "text-ho-buy"
                                           :collateral "text-trading-text-secondary"
                                           "text-ho-sell")]
                                        (color-tokens type-td))
                                     (if (and (= :collateral kind) ltv-label)
                                       (= (str "Collateral · " ltv-label " LTV") text)
                                       (= (case kind :supplied "Supplied" :collateral "Collateral" "Borrowed")
                                          text)))))
                            (map vector positions rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-earn-tab-utilization-cell-tone-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [positions gen-positions
                               [util kink] gen-by-token-maps]
                  (let [rows (body-rows (tab-view positions util kink))]
                    (every? (fn [[{:keys [kind token]} row]]
                              (let [td (nth (td-nodes row) 6)
                                    pool? (not= :collateral kind)]
                                (= [(cond (not pool?) "text-ho-text-dim"
                                          (get kink token) "text-ho-warn"
                                          :else "text-trading-text-secondary")]
                                   (color-tokens td))))
                            (map vector positions rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private page-state
  {:wallet {:address "0x1111111111111111111111111111111111111111" :connected? true}
   :account {:mode :unified :abstraction-raw "unifiedAccount"}
   :spot {:meta {:tokens [{:index 0 :name "USDC" :weiDecimals 8}]}}
   :borrow-lend {:reserves [] :user-state {:positions []}}
   :borrow-lend-ui {:active-tab :markets :modal {:open? false}}})

(def ^:private gen-pool
  (gen/let [token gen-token
            symbol gen-label
            labels (gen/vector gen-label 5)
            above-kink? gen/boolean]
    (let [[a b c d e] labels]
      {:token token :symbol symbol :supply-apy a :borrow-apy b :utilization 0.5
       :utilization-label c :above-kink? above-kink? :supplied d :borrowed e :available a})))

(def ^:private gen-collateral
  (gen/let [token gen-token
            symbol gen-label
            labels (gen/vector gen-label 5)
            has-position? gen/boolean]
    (let [[a b c d e] labels]
      {:token token :symbol symbol :oracle-px a :ltv b :threshold c
       :total-supplied-usd d :mine e :has-position? has-position?})))

(defn- page-section-cells
  [view data-role]
  (->> (hiccup/find-by-data-role view data-role) body-rows (mapcat td-nodes)))

(deftest earn-page-pool-and-collateral-cells-carry-exactly-one-color-class-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [pools (gen/vector gen-pool 1 5)
                               collateral (gen/vector gen-collateral 1 5)]
                  (let [vm (assoc (earn-vm/earn-vm page-state) :tab :markets :pools pools :collateral collateral)
                        view (earn-view/earn-view page-state vm)
                        cells (concat (page-section-cells view "earn-pools")
                                      (page-section-cells view "earn-collateral"))]
                    (and (seq cells)
                         (every? #(= 1 (count (color-tokens %))) cells)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest earn-page-position-cells-carry-one-color-class-and-kind-tone-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [positions gen-positions]
                  (let [vm (assoc (earn-vm/earn-vm page-state) :tab :positions :positions positions :returns nil)
                        view (earn-view/earn-view page-state vm)
                        rows (->> (hiccup/find-by-data-role view "earn-positions") body-rows)]
                    (and (= (count positions) (count rows))
                         (every? #(every? (fn [td] (= 1 (count (color-tokens td)))) (td-nodes %)) rows)
                         (every? (fn [[{:keys [kind]} row]]
                                   (let [tds (vec (td-nodes row))
                                         expected (case kind
                                                    :supplied "text-ho-buy"
                                                    :borrowed "text-ho-sell"
                                                    "text-ho-text-dim")]
                                     (and (= [expected] (color-tokens (tds 3)))
                                          (= [expected] (color-tokens (tds 4))))))
                                 (map vector positions rows))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private lending-owner "0x1111111111111111111111111111111111111111")

(def ^:private gen-lending-token-ids
  (gen/vector-distinct (gen/elements [0 150 235 268 300 412]) {:min-elements 1 :max-elements 5}))

(def ^:private gen-positive-ltv
  (gen/double* {:min 0.01 :max 0.95 :NaN? false :infinite? false}))

(def ^:private gen-lending-leg
  (gen/let [ltv (gen/one-of [(gen/return 0) gen-positive-ltv])
            oracle-px (gen/double* {:min 0.01 :max 5000 :NaN? false :infinite? false})
            supplied (gen/choose 1 100000)
            borrowed (gen/one-of [(gen/return 0) (gen/choose 1 50000)])]
    {:ltv ltv :oracle-px oracle-px :supplied supplied :borrowed borrowed}))

(def ^:private gen-lending-book
  (gen/let [tokens gen-lending-token-ids
            first-collateral-ltv gen-positive-ltv
            legs (gen/vector gen-lending-leg (count tokens))]
    (mapv (fn [token leg] (assoc leg :token token))
          tokens
          (assoc-in (vec legs) [0 :ltv] first-collateral-ltv))))

(defn- lending-state
  [book]
  {:wallet {:address lending-owner :connected? true}
   :router {:path "/trade"}
   :account {:mode :unified :abstraction-raw "unifiedAccount"}
   :spot {:meta {:tokens (mapv (fn [{:keys [token]}] {:index token :name (str "TK" token) :weiDecimals 8}) book)}}
   :borrow-lend {:reserves (mapv (fn [{:keys [token oracle-px ltv]}]
                                   {:token token :oracle-px oracle-px :ltv ltv :utilization 0.4
                                    :borrow-apy 0.08 :supply-apy 0.05 :total-supplied 1000000
                                    :total-borrowed 400000 :available 600000})
                                 book)
                 :user-address lending-owner
                 :user-state {:positions (mapv #(select-keys % [:token :supplied :borrowed]) book)}}})

(deftest account-earn-tab-collateral-rows-carry-vm-ltv-label-into-type-cell-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [book gen-lending-book]
                  (let [model (earn-tab/earn-tab-model (lending-state book))
                        rows-by-key (into {} (map (juxt :key identity)) (:positions model))
                        view (earn-tab/earn-tab-content {:earn model})]
                    (every? (fn [{:keys [token ltv]}]
                              (let [row-key (str token "-supply")
                                    row (get rows-by-key row-key)
                                    type-text (cell-text (second (td-nodes (hiccup/find-by-data-role
                                                                            view
                                                                            (str "account-earn-row-" row-key)))))]
                                (if (pos? ltv)
                                  (let [label (earn-vm/format-pct ltv 0)]
                                    (and (= :collateral (:kind row))
                                         (= label (:ltv-label row))
                                         (= (str "Collateral · " label " LTV") type-text)))
                                  (and (= :supplied (:kind row))
                                       (nil? (:ltv-label row))
                                       (= "Supplied" type-text)))))
                            book))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private gen-history-row
  (gen/let [key gen-label
            labels (gen/vector gen-label 4)]
    (let [[time token supply borrow] labels]
      {:key key :time time :token token :supply supply :borrow borrow})))

(deftest earn-page-history-cells-carry-one-color-class-per-column-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [history (gen/vector-distinct-by :key gen-history-row {:min-elements 1 :max-elements 6})]
                  (let [vm (assoc (earn-vm/earn-vm page-state) :tab :history :history history)
                        rows (->> (hiccup/find-by-data-role (earn-view/earn-view page-state vm) "earn-history")
                                  body-rows)]
                    (and (= (count history) (count rows))
                         (every? (fn [[{:keys [token]} row]]
                                   (let [tds (vec (td-nodes row))]
                                     (and (= [["text-ho-text-secondary"] ["text-ho-text"] ["text-ho-buy"] ["text-ho-sell"]]
                                             (mapv color-tokens tds))
                                          (= token (cell-text (tds 1))))))
                                 (map vector history rows))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
