(ns hyperopen.domain.liquidation-fills-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.domain.liquidation-fills :as liquidation-fills]
            [hyperopen.ui.fx :as fx]
            [hyperopen.ui.sfx :as sfx]
            [hyperopen.ui.voice :as voice]
            [hyperopen.views.account-info.tabs.trade-history :as trade-history-tab]
            [hyperopen.views.account-info.tabs.trade-history.shared :as trade-history-shared]
            [hyperopen.views.account-info.vm :as account-info-vm]
            [hyperopen.views.trading-chart.utils.chart-trades-model :as chart-trades-model]
            [hyperopen.views.trading-chart.vm :as chart-vm]
            [hyperopen.websocket.user-runtime.fills :as user-fills]))

(def ^:private hex-char-gen
  (gen/elements (vec "0123456789abcdef")))

(def ^:private hex-tail-gen
  (gen/fmap #(apply str %) (gen/vector hex-char-gen 39)))

(def ^:private mangling-gen
  (gen/tuple (gen/vector gen/boolean 40)
             (gen/elements ["" " " "  " "\t"])
             (gen/elements ["" " " "\n"])))

(defn- mangle
  [address [flips left right]]
  (str left
       (apply str (map (fn [flip c] (if flip (str/upper-case c) c))
                       (concat [false false] flips)
                       address))
       right))

(def ^:private user-pair-gen
  (gen/let [tail hex-tail-gen
            mangle-a mangling-gen
            mangle-b mangling-gen
            same? gen/boolean]
    (let [user (str "0x1" tail)
          account-base (if same? user (str "0x2" tail))]
      {:same? same?
       :user (mangle user mangle-a)
       :account (mangle account-base mangle-b)})))

(def ^:private crossed-gen
  (gen/elements [true false nil]))

(deftest own-liquidation-requires-the-liquidated-user-to-be-the-viewed-account-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [same? user account]} user-pair-gen
                               crossed crossed-gen]
                  (let [fill {:liquidation {:liquidatedUser user :method "market"}
                              :crossed crossed
                              :dir "Open Long"}]
                    (and (= same? (liquidation-fills/own-liquidation-fill? fill account))
                         (= (not same?) (liquidation-fills/counterparty-liquidation-fill? fill account))
                         (= same? (liquidation-fills/own-liquidation-row? fill account))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest own-liquidation-without-account-follows-the-crossed-flag-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [user]} user-pair-gen
                               crossed crossed-gen
                               account (gen/elements [nil "" "   "])]
                  (let [fill {:liquidation {:liquidatedUser user} :crossed crossed}]
                    (= (not (false? crossed))
                       (liquidation-fills/own-liquidation-fill? fill account)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest payload-without-liquidated-user-is-always-own-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [account]} user-pair-gen
                               crossed crossed-gen
                               payload-user (gen/elements [nil "" "  "])
                               use-account? gen/boolean]
                  (let [viewer (when use-account? account)
                        fill {:liquidation (cond-> {:method "market"}
                                             (some? payload-user) (assoc :liquidatedUser payload-user))
                              :crossed crossed}]
                    (and (true? (liquidation-fills/own-liquidation-fill? fill viewer))
                         (false? (liquidation-fills/counterparty-liquidation-fill? fill viewer))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest fills-without-a-liquidation-map-are-never-own-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [account]} user-pair-gen
                               crossed crossed-gen
                               payload (gen/elements [nil "liquidation" 7 [] true])
                               use-account? gen/boolean]
                  (let [viewer (when use-account? account)
                        fill {:liquidation payload :crossed crossed :dir "Open Long"}]
                    (and (false? (liquidation-fills/own-liquidation-fill? fill viewer))
                         (not (liquidation-fills/counterparty-liquidation-fill? fill viewer))
                         (not (liquidation-fills/own-liquidation-row? fill viewer))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private dir-gen
  (gen/one-of [(gen/elements ["Open Long" "Close Short" "Buy" "Sell" "" nil])
               (gen/fmap (fn [[pre word post]] (str pre word post))
                         (gen/tuple (gen/elements ["" "Auto "])
                                    (gen/elements ["Liquidated" "LIQUIDATED" "liquidation" "Liquidat"])
                                    (gen/elements ["" " Isolated Long" " Cross Short"])))]))

(deftest liquidated-dir-marks-the-row-own-regardless-of-payload-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [same? user account]} user-pair-gen
                               dir dir-gen
                               with-payload? gen/boolean]
                  (let [row (cond-> {:dir dir :crossed false}
                              with-payload? (assoc :liquidation {:liquidatedUser user}))
                        dir-hit? (boolean (some-> dir str/lower-case (str/includes? "liquidat")))]
                    (= (or dir-hit? (and with-payload? same?))
                       (liquidation-fills/own-liquidation-row? row account)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private day-sec 86400)

(def ^:private first-candle-sec 1700006400)

(def ^:private liquidation-fill-entry-gen
  (gen/tuple gen/boolean mangling-gen (gen/elements ["B" "A"]) crossed-gen))

(def ^:private viewed-liquidation-fills-gen
  (gen/let [tail hex-tail-gen
            viewer-mangling mangling-gen
            entries (gen/vector liquidation-fill-entry-gen 1 8)]
    (let [viewer (str "0x1" tail)
          other (str "0x2" tail)]
      {:account (mangle viewer viewer-mangling)
       :other-account other
       :entries (mapv (fn [[own? user-mangling side crossed]]
                        {:own? own?
                         :side side
                         :crossed crossed
                         :liquidated-user (mangle (if own? viewer other) user-mangling)})
                      entries)})))

(defn- chart-fill
  [idx {:keys [side crossed liquidated-user]}]
  {:coin "HYPE"
   :tid (inc idx)
   :side side
   :px "10"
   :sz "1"
   :time (* 1000 (+ first-candle-sec (* idx day-sec) 3600))
   :crossed crossed
   :dir (if (= "B" side) "Open Long" "Open Short")
   :liquidation {:liquidatedUser liquidated-user :markPx "10" :method "market"}})

(defn- chart-candles
  [n]
  (mapv (fn [idx]
          {:time (+ first-candle-sec (* idx day-sec)) :open 10 :high 11 :low 9 :close 10})
        (range n)))

(deftest chart-draws-a-liquidation-marker-only-for-the-viewed-accounts-own-liquidations-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [account entries]} viewed-liquidation-fills-gen]
                  (let [{:keys [groups]} (chart-trades-model/build-chart-trades
                                          {:active-asset "HYPE"
                                           :fills (vec (map-indexed chart-fill entries))
                                           :market-by-key {}
                                           :candle-data (chart-candles (count entries))
                                           :perp? true
                                           :account-address account})]
                    (= (vec (map-indexed (fn [idx {:keys [own? side]}]
                                           [(+ first-candle-sec (* idx day-sec))
                                            (cond own? :liquidation (= "B" side) :buy :else :sell)])
                                         entries))
                       (mapv (juxt :time :side-kind) groups)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- expected-chart-side-kinds
  [entries]
  (vec (map-indexed (fn [idx {:keys [own? side]}]
                      [(+ first-candle-sec (* idx day-sec))
                       (cond own? :liquidation (= "B" side) :buy :else :sell)])
                    entries)))

(defn- raw-day-candles
  [n]
  (mapv (fn [idx]
          {:t (* 1000 (+ first-candle-sec (* idx day-sec))) :o "10" :h "11" :l "9" :c "10" :v "1"})
        (range n)))

(defn- chart-state
  [account fills]
  {:active-asset "HYPE"
   :active-market {:price-decimals 2}
   :asset-selector {:market-by-key {}}
   :candles {"HYPE" {:1d (raw-day-candles (count fills))}}
   :chart-options {:selected-timeframe :1d
                   :selected-chart-type :candlestick
                   :active-indicators {}
                   :volume-visible? true}
   :orders {:open-orders [] :fills fills}
   :trading-settings {:show-chart-trades? true}
   :wallet {:address account}})

(deftest chart-view-model-draws-liquidation-markers-for-the-wallet-account-only-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [account entries]} viewed-liquidation-fills-gen]
                  (let [fills (vec (map-indexed chart-fill entries))
                        model (chart-vm/chart-view-model (chart-state account fills) (fn [_ _] nil))
                        groups (get-in model [:chart-runtime-options :chart-trades :groups])]
                    (= (expected-chart-side-kinds entries)
                       (mapv (juxt :time :side-kind) groups)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private liquidation-label-prefix
  "Market Order Liquidation: ")

(defn- hiccup-strings
  [node]
  (filter string? (tree-seq #(or (vector? %) (seq? %)) seq node)))

(defn- trade-history-close-row
  [idx {:keys [side crossed liquidated-user]}]
  {:coin "HYPE"
   :tid (inc idx)
   :side side
   :px "10"
   :sz "1"
   :time (* 1000 (+ first-candle-sec (* idx day-sec)))
   :crossed crossed
   :dir (if (= "B" side) "Close Short" "Close Long")
   :liquidation {:liquidatedUser liquidated-user :markPx "10" :method "market"}})

(deftest trade-history-tab-labels-liquidations-of-the-wallet-account-only-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [account entries]} viewed-liquidation-fills-gen]
                  (let [rows (vec (map-indexed trade-history-close-row entries))
                        vm (account-info-vm/account-info-vm
                            {:account-info {:selected-tab :trade-history}
                             :asset-selector {:market-by-key {}}
                             :orders {:open-orders []
                                      :open-orders-snapshot []
                                      :open-orders-snapshot-by-dex {}
                                      :order-history []
                                      :fills rows}
                             :spot {:meta nil :clearinghouse-state nil}
                             :perp-dex-clearinghouse {}
                             :wallet {:address account}})
                        rendered (trade-history-tab/trade-history-table (:trade-history-rows vm)
                                                                        (:trade-history-state vm))
                        liquidation-labels (set (filter #(str/starts-with? % liquidation-label-prefix)
                                                        (hiccup-strings rendered)))]
                    (= (set (keep (fn [[{:keys [own?]} row]]
                                    (when own? (str liquidation-label-prefix (:dir row))))
                                  (map vector entries rows)))
                       liquidation-labels))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest trade-history-labels-a-close-as-a-liquidation-only-for-the-viewed-account-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [same? user account]} user-pair-gen
                               crossed crossed-gen
                               dir (gen/elements ["Close Long" "Close Short"])]
                  (let [row {:coin "HYPE"
                             :side (if (= "Close Long" dir) "A" "B")
                             :px "10"
                             :sz "1"
                             :dir dir
                             :crossed crossed
                             :liquidation {:liquidatedUser user :markPx "10" :method "market"}}
                        label (trade-history-shared/trade-history-direction-label row account)]
                    (if same?
                      (= (str liquidation-label-prefix dir) label)
                      (not (str/starts-with? (str label) liquidation-label-prefix))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- own-flags-in-order
  [own-by-tid sorted-rows]
  (mapv (comp own-by-tid :tid) sorted-rows))

(defn- liquidations-sort-last?
  [own-flags]
  (= (sort-by #(if % 1 0) own-flags) own-flags))

(deftest direction-sort-places-only-the-viewed-accounts-liquidations-after-closes-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [account entries]} viewed-liquidation-fills-gen]
                  (let [rows (vec (map-indexed trade-history-close-row entries))
                        own-by-tid (zipmap (map :tid rows) (map :own? entries))
                        sorted (trade-history-shared/sort-trade-history-by-column rows "Direction" :asc {} account)]
                    (liquidations-sort-last? (own-flags-in-order own-by-tid sorted)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest memoized-direction-sort-follows-a-change-of-viewed-account-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [account other-account entries]} viewed-liquidation-fills-gen]
                  (trade-history-shared/reset-trade-history-sort-cache!)
                  (let [rows (vec (map-indexed trade-history-close-row entries))
                        sort-state {:column "Direction" :direction :asc}
                        sorted-for (fn [viewer]
                                     (trade-history-shared/memoized-sorted-trade-history
                                      rows :all sort-state {} "" viewer))
                        first-sorted (sorted-for account)
                        second-sorted (sorted-for other-account)]
                    (and (liquidations-sort-last?
                          (own-flags-in-order (zipmap (map :tid rows) (map :own? entries)) first-sorted))
                         (liquidations-sort-last?
                          (own-flags-in-order (zipmap (map :tid rows) (map (comp not :own?) entries)) second-sorted))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- hiccup-node-with-data-role
  [node data-role]
  (first (filter #(and (vector? %) (map? (second %)) (= data-role (:data-role (second %))))
                 (tree-seq #(or (vector? %) (seq? %)) seq node))))

(defn- rendered-row-liquidation-flags
  [rendered]
  (mapv (fn [row-node]
          (boolean (some #(str/starts-with? % liquidation-label-prefix) (hiccup-strings row-node))))
        (drop 2 (hiccup-node-with-data-role rendered "account-tab-rows-viewport"))))

(deftest trade-history-tab-direction-sort-orders-rendered-rows-by-the-wallet-accounts-liquidations-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [account entries]} viewed-liquidation-fills-gen
                               direction (gen/elements [:asc :desc])]
                  (trade-history-shared/reset-trade-history-sort-cache!)
                  (let [rows (vec (map-indexed trade-history-close-row entries))
                        vm (account-info-vm/account-info-vm
                            {:account-info {:selected-tab :trade-history
                                            :trade-history {:sort {:column "Direction" :direction direction}}}
                             :asset-selector {:market-by-key {}}
                             :orders {:open-orders []
                                      :open-orders-snapshot []
                                      :open-orders-snapshot-by-dex {}
                                      :order-history []
                                      :fills rows}
                             :spot {:meta nil :clearinghouse-state nil}
                             :perp-dex-clearinghouse {}
                             :wallet {:address account}})
                        rendered (trade-history-tab/trade-history-table (:trade-history-rows vm)
                                                                        (:trade-history-state vm))
                        closes-then-liquidations (sort-by #(if % 1 0) (map :own? entries))]
                    (= (vec (if (= :asc direction)
                              closes-then-liquidations
                              (reverse closes-then-liquidations)))
                       (rendered-row-liquidation-flags rendered)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- celebration-for
  [account rows]
  (let [calls (atom [])]
    (with-redefs [voice/degen? (constantly true)
                  fx/rekt-overlay! (fn
                                     ([] (swap! calls conj :rekt-overlay))
                                     ([_] (swap! calls conj :rekt-overlay)))
                  sfx/rekt! (fn [] (swap! calls conj :rekt-sound))
                  fx/confetti! (fn
                                 ([] (swap! calls conj :confetti))
                                 ([_] (swap! calls conj :confetti)))
                  sfx/fill! (fn [_] (swap! calls conj :fill-sound))]
      (#'user-fills/celebrate-fills! {:wallet {:address account}} rows))
    @calls))

(deftest rekt-celebration-fires-only-when-an-incoming-fill-liquidated-the-viewed-account-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [account entries]} viewed-liquidation-fills-gen]
                  (let [rows (vec (map-indexed chart-fill entries))]
                    (= (if (some :own? entries)
                         [:rekt-overlay :rekt-sound]
                         [:confetti :fill-sound])
                       (celebration-for account rows)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
