(ns hyperopen.vol-range.contracts-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.vol-range.application.draft-scope :as draft-scope]
            [hyperopen.vol-range.application.snapshots :as snapshots]
            [hyperopen.vol-range.contracts :as contracts]))

(def ^:private gen-scope
  (gen/let [network (gen/elements [nil :hyperliquid-mainnet])
            account (gen/elements [nil "0xabc" "0xdef"])
            market-type (gen/elements [nil :spot :perp :hip3])
            dex (gen/elements [nil "" "xyz" "abc"])
            index (gen/choose 0 3)]
    {:network network :account-address account :market-type market-type :dex dex :spot-pair-index index}))

(defn- identity-tuple [{:keys [network account-address market-type dex spot-pair-index]}]
  [(or network (contracts/current-network)) (or account-address "none") (or market-type :unknown) (or dex "") spot-pair-index])

(deftest scope-key-is-injective-over-the-identifying-tuple-property-test
  (let [result (tc/quick-check
                300
                (prop/for-all [a gen-scope b gen-scope]
                  (= (= (identity-tuple a) (identity-tuple b))
                     (= (contracts/scope-key a) (contracts/scope-key b)))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest scope-key-separates-markets-sharing-an-index-property-test
  (let [result (tc/quick-check
                150
                (prop/for-all [base gen-scope
                               other-type (gen/elements [:spot :perp :hip3])
                               other-dex (gen/elements ["xyz" "abc" "other"])]
                  (let [spot (assoc base :market-type :spot :dex nil)
                        different-type (assoc spot :market-type (if (= :spot other-type) :perp other-type))
                        different-dex (assoc spot :dex other-dex)]
                    (and (not= (contracts/scope-key spot) (contracts/scope-key different-type))
                         (not= (contracts/scope-key spot) (contracts/scope-key different-dex))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(def ^:private gen-active-market
  (gen/let [market-type (gen/elements [:spot :perp])
            dex (gen/elements [nil "xyz" "abc"])
            idx (gen/choose 0 3)]
    {:market-type market-type :dex dex :idx idx :coin (str (when dex (str dex ":")) "C" idx)}))

(def ^:private gen-wallet (gen/elements [nil "0x1111111111111111111111111111111111111111"
                                         "0x2222222222222222222222222222222222222222"]))

(defn- app-state [wallet market]
  (cond-> {:active-market market}
    wallet (assoc :wallet {:address wallet})))

(defn- market-identity [{:keys [market-type dex idx]}] [market-type (or dex "") idx])

(deftest ticket-scope-key-tells-apart-markets-sharing-an-index-property-test
  (let [result (tc/quick-check
                300
                (prop/for-all [wallet gen-wallet m1 gen-active-market m2 gen-active-market]
                  (let [s1 (app-state wallet m1)
                        s2 (app-state wallet m2)]
                    (and (= (some-> (:dex m1) str) (:dex (snapshots/current-scope s1)))
                         (= (= (market-identity m1) (market-identity m2))
                            (= (draft-scope/current-scope-key s1) (draft-scope/current-scope-key s2)))))))]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
