(ns hyperopen.views.account-info.tabs.open-orders.sorting-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is use-fixtures]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.test-support.hiccup :as hiccup]
            [hyperopen.views.account-info.shared :as shared]
            [hyperopen.views.account-info.tabs.open-orders :as open-orders-tab]
            [hyperopen.views.account-info.tabs.open-orders.sorting :as sorting]
            [hyperopen.views.account-info.vm :as vm]))

(defn- reset-cache-fixture
  [f]
  (sorting/reset-open-orders-sort-cache!)
  (f)
  (sorting/reset-open-orders-sort-cache!))

(use-fixtures :each reset-cache-fixture)

(def ^:private coin-pool
  ["BTC" "ETH" "@107" "@108" "@109" "xyz:GOLD"])

(def ^:private spot-coins
  ["@107" "@108" "@109"])

(def ^:private label-pool
  ["HYPE" "AAA" "ZZZ" "PURR" "MMM" "BTC"])

(def ^:private columns
  ["Coin" "Time" "Type" "Direction" "Size" "Original Size" "Order Value" "Price"])

(def ^:private search-pool
  ["" "h" "hy" "a" "aa" "z" "zz" "p" "m" "btc" "eth" "gold" "xyz" "@10"])

(def ^:private order-gen
  (gen/fmap (fn [[coin side sz px time]]
              {:coin coin
               :side side
               :sz (str sz)
               :orig-sz (str sz)
               :px (str px)
               :type "Limit"
               :time time})
            (gen/tuple (gen/elements coin-pool)
                       (gen/elements ["B" "A" "S"])
                       (gen/choose 1 50)
                       (gen/choose 1 500)
                       (gen/choose 1700000000000 1700000009000))))

(def ^:private orders-gen
  (gen/fmap (fn [orders] (vec (map-indexed #(assoc %2 :oid (inc %1)) orders)))
            (gen/vector order-gen 0 8)))

(def ^:private market-by-key-gen
  (gen/fmap (fn [entries]
              (into {}
                    (keep (fn [[coin label present?]]
                            (when present?
                              [(str "spot:" coin)
                               {:coin coin
                                :symbol (str label "/USDC")
                                :base label
                                :market-type :spot}])))
                    entries))
            (gen/vector (gen/tuple (gen/elements spot-coins)
                                   (gen/elements label-pool)
                                   gen/boolean)
                        0 3)))

(def ^:private sort-state-gen
  (gen/fmap (fn [[column direction]] {:column column :direction direction})
            (gen/tuple (gen/elements columns)
                       (gen/elements [:asc :desc]))))

(def ^:private call-gen
  (gen/hash-map :orders-index (gen/choose 0 1)
                :market-index (gen/choose 0 2)
                :direction-filter (gen/elements [:all :long :short])
                :sort-state sort-state-gen
                :coin-search (gen/elements search-pool)))

(defn- display-label
  [coin market-by-key]
  (str/lower-case (:base-label (shared/resolve-coin-display coin market-by-key))))

(defn- non-decreasing?
  [xs]
  (every? (fn [[a b]] (<= (compare a b) 0)) (partition 2 1 xs)))

(deftest coin-column-sort-orders-by-market-resolved-base-label-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [orders orders-gen
                               market-by-key market-by-key-gen
                               direction (gen/elements [:asc :desc])]
                  (let [sorted (sorting/sort-open-orders-by-column orders "Coin" direction market-by-key)
                        labels (map #(display-label (:coin %) market-by-key) sorted)
                        ordered-labels (if (= :asc direction) labels (reverse labels))]
                    (and (= (sort (map :oid orders)) (sort (map :oid sorted)))
                         (non-decreasing? ordered-labels)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- run-call
  [orders-pool market-pool {:keys [orders-index market-index direction-filter sort-state coin-search]}]
  (sorting/memoized-sorted-open-orders (nth orders-pool orders-index)
                                       direction-filter
                                       sort-state
                                       (nth market-pool market-index)
                                       coin-search))

(deftest memoized-sorted-open-orders-cache-is-transparent-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [orders-pool (gen/vector orders-gen 2)
                               market-pool (gen/vector market-by-key-gen 3)
                               calls (gen/vector call-gen 2 6)]
                  (sorting/reset-open-orders-sort-cache!)
                  (let [cached-results (mapv #(run-call orders-pool market-pool %) calls)
                        fresh-results (mapv (fn [call]
                                              (sorting/reset-open-orders-sort-cache!)
                                              (run-call orders-pool market-pool call))
                                            calls)]
                    (= fresh-results cached-results))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private stable-call-gen
  (gen/fmap (fn [[orders market-a market-b search column]]
              {:orders orders
               :market-a market-a
               :market-b market-b
               :coin-search search
               :column column})
            (gen/tuple orders-gen
                       market-by-key-gen
                       market-by-key-gen
                       (gen/elements search-pool)
                       (gen/elements columns))))

(deftest memoized-sorted-open-orders-reflects-market-change-for-same-orders-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [orders market-a market-b coin-search column]} stable-call-gen]
                  (let [sort-state {:column column :direction :asc}
                        call (fn [market]
                               (sorting/memoized-sorted-open-orders orders :all sort-state market coin-search))]
                    (sorting/reset-open-orders-sort-cache!)
                    (call market-a)
                    (let [after-change (call market-b)]
                      (sorting/reset-open-orders-sort-cache!)
                      (= after-change (call market-b))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest coin-search-includes-every-row-whose-market-label-contains-the-query-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [{:keys [orders market-a coin-search column]} stable-call-gen
                               direction (gen/elements [:asc :desc])]
                  (let [sort-state {:column column :direction direction}
                        result-rows (sorting/memoized-sorted-open-orders orders :all sort-state market-a coin-search)
                        result-oids (set (map :oid result-rows))
                        query (str/lower-case coin-search)
                        label-matches? (fn [row]
                                         (str/includes? (display-label (:coin row) market-a) query))]
                    (and (every? (set (map :oid orders)) result-oids)
                         (every? (fn [row] (contains? result-oids (:oid row)))
                                 (filter label-matches? orders))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- labels-follow-coin-sort?
  [rows orders market-by-key direction]
  (let [labels (map #(display-label (:coin %) market-by-key) rows)
        ordered-labels (if (= :asc direction) labels (reverse labels))]
    (and (= (sort (map :oid orders)) (sort (map :oid rows)))
         (non-decreasing? ordered-labels))))

(deftest memoized-coin-sort-orders-by-market-resolved-base-label-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [orders orders-gen
                               prior-market market-by-key-gen
                               market-by-key market-by-key-gen
                               direction (gen/elements [:asc :desc])]
                  (sorting/reset-open-orders-sort-cache!)
                  (let [sort-state {:column "Coin" :direction direction}
                        _ (sorting/memoized-sorted-open-orders orders :all sort-state prior-market "")
                        after-prior (sorting/memoized-sorted-open-orders orders :all sort-state market-by-key "")
                        repeated (sorting/memoized-sorted-open-orders orders :all sort-state market-by-key "")]
                    (and (labels-follow-coin-sort? after-prior orders market-by-key direction)
                         (= after-prior repeated)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private ordered-spot-labels
  ["AAA" "MMM" "ZZZ"])

(defn- spot-market-by-key
  [labels]
  (into {}
        (map (fn [coin label]
               [(str "spot:" coin)
                {:coin coin
                 :symbol (str label "/USDC")
                 :base label
                 :market-type :spot}])
             spot-coins
             labels)))

(def ^:private relabelled-spot-orders-gen
  (gen/fmap (fn [[labels [first-coin second-coin] orders]]
              {:prior-market (spot-market-by-key labels)
               :market-by-key (spot-market-by-key (map {"AAA" "ZZZ" "MMM" "MMM" "ZZZ" "AAA"} labels))
               :orders (vec (map-indexed #(assoc %2 :oid (inc %1))
                                         (concat [(assoc (first orders) :coin first-coin)
                                                  (assoc (second orders) :coin second-coin)]
                                                 (drop 2 orders))))})
            (gen/tuple (gen/shuffle ordered-spot-labels)
                       (gen/fmap #(take 2 %) (gen/shuffle spot-coins))
                       (gen/vector order-gen 2 8))))

(deftest memoized-coin-sort-follows-relabelled-markets-for-same-orders-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [orders prior-market market-by-key]} relabelled-spot-orders-gen
                               direction (gen/elements [:asc :desc])
                               coin-search (gen/elements ["" "a" "z" "m"])]
                  (sorting/reset-open-orders-sort-cache!)
                  (let [sort-state {:column "Coin" :direction direction}
                        _ (sorting/memoized-sorted-open-orders orders :all sort-state prior-market "")
                        unfiltered (sorting/memoized-sorted-open-orders orders :all sort-state market-by-key "")
                        searched (sorting/memoized-sorted-open-orders orders :all sort-state market-by-key coin-search)
                        searched-labels (map #(display-label (:coin %) market-by-key) searched)]
                    (and (labels-follow-coin-sort? unfiltered orders market-by-key direction)
                         (non-decreasing? (if (= :asc direction) searched-labels (reverse searched-labels)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(defn- rendered-coin-labels
  [content]
  (->> (hiccup/find-all-nodes content #(contains? (hiccup/node-class-set %) "account-table-row"))
       (map (fn [row]
              (let [coin-cell (nth (vec (hiccup/node-children row)) 2)]
                (first (remove str/blank? (hiccup/collect-strings coin-cell))))))
       vec))

(deftest open-orders-table-renders-coin-sorted-rows-with-market-labels-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [orders orders-gen
                               market-by-key market-by-key-gen
                               direction (gen/elements [:asc :desc])]
                  (sorting/reset-open-orders-sort-cache!)
                  (let [content (open-orders-tab/open-orders-tab-content orders
                                                                         {:column "Coin" :direction direction}
                                                                         {:market-by-key market-by-key})
                        labels (map str/lower-case (rendered-coin-labels content))
                        expected (map #(display-label (:coin %) market-by-key) orders)
                        ordered-labels (if (= :asc direction) labels (reverse labels))]
                    (and (= (sort expected) (sort labels))
                         (non-decreasing? ordered-labels)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-info-vm-hands-market-metadata-to-open-orders-state-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [market-by-key market-by-key-gen]
                  (vm/reset-account-info-vm-cache!)
                  (let [state {:account-info {:selected-tab :open-orders}
                               :asset-selector {:market-by-key market-by-key}
                               :webdata2 {}
                               :orders {:open-orders []
                                        :open-orders-snapshot []
                                        :open-orders-snapshot-by-dex {}}
                               :spot {:meta nil :clearinghouse-state nil}
                               :account {:mode :classic}
                               :perp-dex-clearinghouse {}}]
                    (= market-by-key
                       (get-in (vm/account-info-vm state) [:open-orders-state :market-by-key])))))]
    (vm/reset-account-info-vm-cache!)
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
