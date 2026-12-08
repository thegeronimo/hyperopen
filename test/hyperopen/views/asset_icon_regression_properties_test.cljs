(ns hyperopen.views.asset-icon-regression-properties-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.asset-icon :as asset-icon]))

(def ^:private base-url
  "https://app.hyperliquid.xyz/coins/")

(def ^:private upper-gen
  (gen/elements (vec "ABCDEFGHIJLMNOPQRSTUVWXYZ")))

(def ^:private alpha-base-gen
  (gen/fmap #(apply str %) (gen/vector upper-gen 2 6)))

(def ^:private indexed-coin-gen
  (gen/fmap #(str "@" %) gen/nat))

(def ^:private padding-gen
  (gen/elements ["" " " "  " "\t" " \n "]))

(def ^:private field-pool-gen
  (gen/one-of [(gen/return nil)
               (gen/return "")
               (gen/return "   ")
               (gen/return "@107")
               (gen/return "BTC")
               (gen/return " BTC ")
               (gen/return "xyz:GOLD")
               (gen/return "PURR/USDC")
               (gen/return "@5")
               alpha-base-gen
               indexed-coin-gen]))

(def ^:private market-gen
  (gen/fmap (fn [[coin symbol base dex underlying market-type]]
              (cond-> {}
                (some? coin) (assoc :coin coin)
                (some? symbol) (assoc :symbol symbol)
                (some? base) (assoc :base base)
                (some? dex) (assoc :dex dex)
                (some? underlying) (assoc :underlying underlying)
                market-type (assoc :market-type market-type)))
            (gen/tuple field-pool-gen field-pool-gen field-pool-gen
                       field-pool-gen field-pool-gen
                       (gen/elements [nil :perp :spot :outcome]))))

(def ^:private blank-gen
  (gen/elements [nil "" " " "   " "\t"]))

(defn- pad-strings
  [pad-left pad-right market]
  (into {}
        (map (fn [[k v]]
               [k (if (string? v) (str pad-left v pad-right) v)]))
        market))

(defn- key-from-url
  [url]
  (subs url (count base-url) (- (count url) (count ".svg"))))

(defn- passes?
  [result]
  (is (true? (:pass? result)) (pr-str (:shrunk result))))

(deftest market-icon-url-is-well-formed-or-nil-property-test
  (passes?
   (tc/quick-check
    200
    (prop/for-all [market market-gen]
      (let [url (asset-icon/market-icon-url market)
            icon-key (asset-icon/market-icon-key market)]
        (and (= (nil? url) (nil? icon-key))
             (or (nil? url)
                 (let [k (key-from-url url)]
                   (and (str/starts-with? url base-url)
                        (str/ends-with? url ".svg")
                        (seq k)
                        (= k (str/trim k))
                        (not (str/starts-with? k "@"))
                        (not= k ".svg"))))))))))

(deftest market-icon-url-ignores-surrounding-whitespace-property-test
  (passes?
   (tc/quick-check
    200
    (prop/for-all [market market-gen
                   left padding-gen
                   right padding-gen]
      (= (asset-icon/market-icon-url market)
         (asset-icon/market-icon-url (pad-strings left right market)))))))

(deftest market-icon-url-is-nil-for-blank-identity-fields-property-test
  (passes?
   (tc/quick-check
    100
    (prop/for-all [coin blank-gen
                   symbol blank-gen
                   base blank-gen
                   market-type (gen/elements [nil :perp :spot])]
      (nil? (asset-icon/market-icon-url
             (cond-> {:coin coin :symbol symbol :base base}
               market-type (assoc :market-type market-type))))))))

(deftest indexed-spot-coin-resolves-to-base-spot-key-property-test
  (passes?
   (tc/quick-check
    200
    (prop/for-all [coin indexed-coin-gen
                   base alpha-base-gen
                   quote-sym alpha-base-gen
                   shape (gen/elements [:symbol-and-base :symbol-only :base-only])
                   market-type (gen/elements [nil :spot])]
      (let [market (cond-> {:coin coin}
                     market-type (assoc :market-type market-type)
                     (#{:symbol-and-base :symbol-only} shape)
                     (assoc :symbol (str base "/" quote-sym))
                     (#{:symbol-and-base :base-only} shape)
                     (assoc :base base))
            icon-key (asset-icon/market-icon-key market)]
        (and (= (str base "_spot") icon-key)
             (= (str base-url base "_spot.svg")
                (asset-icon/market-icon-url market))))))))

(deftest slash-symbol-marks-market-spot-without-indexed-coin-property-test
  (passes?
   (tc/quick-check
    200
    (prop/for-all [base alpha-base-gen
                   quote-sym alpha-base-gen
                   coin-shape (gen/elements [:none :blank :base])
                   with-base? gen/boolean]
      (let [market (cond-> {:symbol (str base "/" quote-sym)}
                     (= :blank coin-shape) (assoc :coin "  ")
                     (= :base coin-shape) (assoc :coin base)
                     with-base? (assoc :base base))]
        (and (= (str base "_spot") (asset-icon/market-icon-key market))
             (= (str base-url base "_spot.svg")
                (asset-icon/market-icon-url market))))))))

(deftest explicit-spot-market-always-yields-spot-suffixed-key-property-test
  (passes?
   (tc/quick-check
    200
    (prop/for-all [coin (gen/one-of [indexed-coin-gen alpha-base-gen])
                   base alpha-base-gen]
      (let [icon-key (asset-icon/market-icon-key
                      {:coin coin :base base :market-type :spot})]
        (and (some? icon-key)
             (str/ends-with? icon-key "_spot")
             (not (str/starts-with? icon-key "@"))))))))

(deftest indexed-coin-without-base-has-no-icon-property-test
  (passes?
   (tc/quick-check
    100
    (prop/for-all [coin indexed-coin-gen
                   market-type (gen/elements [nil :perp])]
      (let [market (cond-> {:coin coin} market-type (assoc :market-type market-type))]
        (nil? (asset-icon/market-icon-url market)))))))
