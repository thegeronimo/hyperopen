(ns hyperopen.vaults.adapters.webdata-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.vaults.adapters.webdata :as webdata]
            [hyperopen.vaults.detail.activity :as activity]
            [hyperopen.views.vaults.detail-vm :as detail-vm]))

(def ^:private vault-address
  "0x1234567890abcdef1234567890abcdef12345678")

(defn- flip-case
  [text flips]
  (apply str
         (map (fn [c flip?]
                (if flip? (str/upper-case c) (str/lower-case c)))
              text
              (concat flips (repeat false)))))

(defn- cased
  [text]
  (gen/fmap #(flip-case text %) (gen/vector gen/boolean (count text))))

(defn- padded
  [text-gen]
  (gen/let [text text-gen
            lead (gen/choose 0 2)
            trail (gen/choose 0 2)]
    (str (apply str (repeat lead " ")) text (apply str (repeat trail " ")))))

(def ^:private long-side-gen
  (padded (gen/bind (gen/elements ["long" "buy" "b"]) cased)))

(def ^:private short-side-gen
  (padded (gen/bind (gen/elements ["short" "sell" "a" "s"]) cased)))

(def ^:private unknown-side-gen
  (gen/elements ["" "   " "flat" "none" "x" "hold"]))

(def ^:private amount-gen
  (gen/fmap #(/ % 100) (gen/choose -500000 500000)))

(def ^:private amount-text-gen
  (gen/one-of [(gen/fmap str amount-gen) amount-gen]))

(defn- amount-number
  [raw]
  (if (string? raw) (js/Number raw) raw))

(def ^:private ledger-case-gen
  (gen/let [[type-text type-key] (gen/elements [["vaultDeposit" :deposit]
                                                ["vaultWithdraw" :withdraw]])
            type-flips (gen/vector gen/boolean 13)
            raw amount-text-gen
            amount-field (gen/elements [:usdc :amount :value])
            nested? gen/boolean]
    {:type-key type-key
     :raw raw
     :row (let [delta {:type (flip-case type-text type-flips) amount-field raw}]
            (if nested?
              {:time 1 :delta delta}
              (assoc delta :time 1)))}))

(deftest ledger-signed-amount-follows-type-not-input-sign-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [type-key raw row]} ledger-case-gen]
                  (let [[entry] (webdata/ledger-updates [row] vault-address)
                        magnitude (Math/abs (amount-number raw))
                        signed (:signed-amount entry)]
                    (and (= type-key (:type-key entry))
                         (= (amount-number raw) (:amount entry))
                         (= magnitude (Math/abs signed))
                         (if (= :withdraw type-key)
                           (<= signed 0)
                           (>= signed 0))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest ledger-updates-drop-rows-with-unknown-types-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [type-text (gen/elements ["deposit" "withdraw" "transfer" "" "vaultCreate"])
                               raw amount-text-gen]
                  (empty? (webdata/ledger-updates [{:time 1 :delta {:type type-text :usdc raw}}]
                                                  vault-address))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private side-case-gen
  (gen/one-of [(gen/fmap (fn [s] [s :long]) long-side-gen)
               (gen/fmap (fn [s] [s :short]) short-side-gen)
               (gen/fmap (fn [s] [s nil]) unknown-side-gen)]))

(deftest open-orders-side-key-classifies-side-tokens-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[side expected] side-case-gen]
                  (let [[row] (webdata/open-orders {:openOrders [{:coin "BTC" :side side :sz "1" :limitPx "2"}]})]
                    (= expected (:side-key row)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest order-history-side-key-classifies-side-tokens-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[side expected] side-case-gen]
                  (let [[row] (webdata/order-history [{:order {:coin "BTC" :side side :sz "1"}
                                                       :status "filled"
                                                       :statusTimestamp 1}])]
                    (= expected (:side-key row)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private status-groups
  {:positive ["filled" "triggered" "executed" "completed" "success"]
   :negative ["canceled" "cancelled" "rejected" "failed" "error"]
   :neutral ["open" "pending" "resting" "new" "partially filled" "partial"]})

(def ^:private status-case-gen
  (gen/let [[expected words] (gen/elements (vec status-groups))
            word (gen/elements words)
            flips (gen/vector gen/boolean 20)
            separator (gen/elements [" " "_" "-" "  " " - "])
            prefix (gen/elements ["" " " "(" "  "])
            suffix (gen/elements ["" " " ")" "!" " ."])]
    [(str prefix (flip-case (str/replace word " " separator) flips) suffix)
     expected]))

(deftest order-history-status-key-partitions-statuses-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[status expected] status-case-gen]
                  (let [[row] (webdata/order-history [{:order {:coin "BTC" :side "B" :sz "1"}
                                                       :status status
                                                       :statusTimestamp 1}])]
                    (= expected (:status-key row)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest order-history-unrecognized-status-has-no-status-key-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [status (gen/elements ["mystery" "unknown" "xyz" "scheduled"])]
                  (let [[row] (webdata/order-history [{:order {:coin "BTC" :side "B" :sz "1"}
                                                       :status status
                                                       :statusTimestamp 1}])]
                    (nil? (:status-key row)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private size-gen
  (gen/fmap #(/ % 10) (gen/one-of [(gen/choose -1000 -1) (gen/choose 1 1000)])))

(deftest positions-side-key-prefers-side-token-then-size-sign-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [size size-gen
                               [side expected] side-case-gen]
                  (let [with-side (first (webdata/positions
                                          {:assetPositions [{:position {:coin "BTC" :szi (str size) :side side}}]}))
                        without-side (first (webdata/positions
                                             {:assetPositions [{:position {:coin "BTC" :szi (str size)}}]}))]
                    (and (= (if (neg? size) :short :long) (:side-key without-side))
                         (= (or expected (if (neg? size) :short :long))
                            (:side-key with-side))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest funding-history-side-key-prefers-side-token-then-size-sign-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [size size-gen
                               [side expected] side-case-gen]
                  (let [with-side (first (webdata/funding-history
                                          [{:time 1 :coin "BTC" :szi size :side side}]))
                        without-side (first (webdata/funding-history
                                             [{:time 1 :coin "BTC" :szi size}]))]
                    (and (= (if (neg? size) :short :long) (:side-key without-side))
                         (= (or expected (if (neg? size) :short :long))
                            (:side-key with-side))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest fills-side-key-classifies-plain-side-tokens-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [[side expected] side-case-gen]
                  (let [[row] (webdata/fills [{:coin "BTC" :side side :sz "1" :px "1" :time 1}])]
                    (= expected (:side-key row)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private activity-tab-values
  (mapv :value activity/tabs))

(deftest detail-vm-activity-table-config-wires-columns-and-direction-support-for-every-tab-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [selected-tab (gen/elements activity-tab-values)
                               direction-filter (gen/elements [:all :long :short])
                               filter-open? gen/boolean]
                  (detail-vm/reset-vault-detail-vm-cache!)
                  (let [state {:router {:path (str "/vaults/" vault-address)}
                               :vaults-ui {:detail-activity-tab selected-tab
                                           :detail-activity-direction-filter direction-filter
                                           :detail-activity-filter-open? filter-open?}}
                        vm (detail-vm/vault-detail-vm state {:now-ms 1})
                        table-config (:activity-table-config vm)]
                    (and (= selected-tab (:selected-activity-tab vm))
                         (= (set activity-tab-values) (set (keys table-config)))
                         (every? (fn [tab]
                                   (and (= (activity/supports-direction-filter? tab)
                                           (get-in table-config [tab :supports-direction-filter?]))
                                        (= (mapv #(select-keys % [:id :label]) (activity/tab-columns tab))
                                           (get-in table-config [tab :columns]))))
                                 activity-tab-values)))))]
    (detail-vm/reset-vault-detail-vm-cache!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
