(ns hyperopen.domain.account-ledger-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.domain.account-ledger :as account-ledger]
            [hyperopen.views.portfolio.account-activity.model :as account-activity-model]))

(def ^:private hex-tail-gen
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (vec "0123456789abcdef")) 39)))

(def ^:private case-flips-gen
  (gen/vector gen/boolean 42))

(defn- flip-case
  [address flips]
  (apply str (map (fn [flip c] (if flip (str/upper-case c) c)) flips address)))

(defn- recase
  [address flips]
  (flip-case (str/lower-case address) flips))

(def ^:private parties-gen
  (gen/let [tail hex-tail-gen
            flips-a case-flips-gen
            flips-b case-flips-gen
            flips-c case-flips-gen
            view-flips-a case-flips-gen
            view-flips-b case-flips-gen]
    (let [sender (str "0xa" tail)
          receiver (str "0xb" tail)]
      {:sender (flip-case sender flips-a)
       :receiver (flip-case receiver flips-b)
       :third-party (flip-case (str "0xc" tail) flips-c)
       :sender-view (recase sender view-flips-a)
       :receiver-view (recase receiver view-flips-b)})))

(def ^:private amount-text-gen
  (gen/fmap (fn [cents] (str (/ cents 100)))
            (gen/choose 1 100000000)))

(def ^:private two-party-type-gen
  (gen/elements ["send" "spotTransfer" "internalTransfer" "subAccountTransfer"]))

(def ^:private amount-key-gen
  (gen/elements [:amount :usdc]))

(defn- transfer-row
  [type amount-key amount {:keys [sender receiver]} viewer]
  (account-ledger/normalize-ledger-row
   {:time 1770000000000
    :hash "0xhash"
    :delta {:type type
            :token "USDC"
            amount-key amount
            :user sender
            :destination receiver}}
   viewer))

(deftest two-party-transfer-direction-follows-the-viewer-property-test
  (let [result (tc/quick-check
                200
                (prop/for-all [type two-party-type-gen
                               amount-key amount-key-gen
                               amount amount-text-gen
                               parties parties-gen]
                  (let [magnitude (js/parseFloat amount)
                        as-receiver (transfer-row type amount-key amount parties (:receiver-view parties))
                        as-sender (transfer-row type amount-key amount parties (:sender-view parties))
                        as-third (transfer-row type amount-key amount parties (:third-party parties))]
                    (and (= magnitude (:signed-amount as-receiver))
                         (= (- magnitude) (:signed-amount as-sender))
                         (= (- magnitude) (:signed-amount as-third))
                         (str/starts-with? (:amount-text as-receiver) "+")
                         (str/starts-with? (:amount-text as-sender) "-")))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest swapping-the-viewer-between-the-two-parties-negates-the-account-change-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [type two-party-type-gen
                               amount-key amount-key-gen
                               amount amount-text-gen
                               parties parties-gen]
                  (let [mirrored {:sender (:receiver parties) :receiver (:sender parties)}
                        original-view (transfer-row type amount-key amount parties (:receiver-view parties))
                        mirrored-view (transfer-row type amount-key amount mirrored (:receiver-view parties))]
                    (= (:signed-amount original-view)
                       (- (:signed-amount mirrored-view))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-class-transfer-direction-follows-to-perp-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [to-perp? gen/boolean
                               amount amount-text-gen
                               parties parties-gen]
                  (let [row (account-ledger/normalize-ledger-row
                             {:time 1770000000000
                              :delta {:type "accountClassTransfer"
                                      :usdc amount
                                      :toPerp to-perp?}}
                             (:sender parties))]
                    (= (if to-perp? ["Spot" "Perps"] ["Perps" "Spot"])
                       [(:from-label row) (:to-label row)]))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private ledger-entry-gen
  (gen/tuple two-party-type-gen amount-text-gen gen/boolean case-flips-gen))

(defn- entry-time
  [idx]
  (+ 1770000000000 (* idx 1000)))

(defn- viewed-transfer
  [viewer counterparty idx [type amount incoming? flips]]
  (let [viewer* (flip-case viewer flips)
        counterparty* (flip-case counterparty flips)]
    {:time (entry-time idx)
     :hash (str "0xhash" idx)
     :delta {:type type
             :token "USDC"
             :amount amount
             :user (if incoming? counterparty* viewer*)
             :destination (if incoming? viewer* counterparty*)}}))

(def ^:private viewer-ledger-gen
  (gen/let [tail hex-tail-gen
            viewer-view-flips case-flips-gen
            entries (gen/vector ledger-entry-gen 1 10)]
    (let [viewer (str "0xd" tail)
          counterparty (str "0xe" tail)]
      {:viewer-view (recase viewer viewer-view-flips)
       :raw-rows (vec (map-indexed (partial viewed-transfer viewer counterparty) entries))
       :expected (into {}
                       (map-indexed
                        (fn [idx [_ amount incoming? _]]
                          [(entry-time idx)
                           (* (if incoming? 1 -1) (js/parseFloat amount))]))
                       entries)})))

(defn- signed-amounts-by-time
  [rows]
  (into {} (map (juxt :time-ms :signed-amount)) rows))

(deftest normalizing-a-viewed-ledger-credits-incoming-and-debits-outgoing-transfers-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [viewer-view raw-rows expected]} viewer-ledger-gen]
                  (let [rows (account-ledger/normalize-ledger-rows raw-rows viewer-view)]
                    (and (= (count raw-rows) (count rows))
                         (= expected (signed-amounts-by-time rows))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest merging-rest-and-live-ledgers-keeps-the-viewer-direction-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [{:keys [viewer-view raw-rows expected]} viewer-ledger-gen
                               split-seed gen/nat
                               overlap-seed gen/nat]
                  (let [split (mod split-seed (inc (count raw-rows)))
                        primary (subvec raw-rows 0 split)
                        secondary (subvec raw-rows (max 0 (- split (mod overlap-seed 3))))
                        rows (account-ledger/merge-ledger-rows primary secondary viewer-view)]
                    (and (= (count raw-rows) (count rows))
                         (= expected (signed-amounts-by-time rows))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest account-activity-rows-read-transfer-direction-for-the-wallet-account-property-test
  (let [result (tc/quick-check
                100
                (prop/for-all [{:keys [viewer-view raw-rows expected]} viewer-ledger-gen
                               split-seed gen/nat]
                  (let [split (mod split-seed (inc (count raw-rows)))
                        rows (account-activity-model/normalized-rows
                              {:wallet {:address viewer-view}
                               :portfolio {:ledger-updates (subvec raw-rows 0 split)}
                               :orders {:ledger (subvec raw-rows split)}})]
                    (and (= (count raw-rows) (count rows))
                         (= expected (signed-amounts-by-time rows))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
