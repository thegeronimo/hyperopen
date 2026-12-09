(ns hyperopen.asset-selector.actions-regression-properties-rows-test
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [hyperopen.views.asset-selector.rows :as rows]))

(defn- rendered-strings
  [hiccup]
  (filter string? (tree-seq coll? seq hiccup)))

(def ^:private optional-change-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap #(/ % 100) (gen/choose -50000 50000))]))

(def ^:private optional-funding-rate-gen
  (gen/one-of [(gen/return nil)
               (gen/fmap #(/ % 1000000) (gen/choose -900 900))]))

(def ^:private row-market-gen
  (gen/let [base (gen/elements ["BTC" "ETH" "HYPE" "PURR"])
            market-type (gen/elements [:perp :spot])
            mark (gen/choose 1 90000)
            volume (gen/one-of [(gen/return nil) (gen/choose 1 5000000)])
            change optional-change-gen
            change-pct optional-change-gen
            funding-rate optional-funding-rate-gen
            carry-absent-keys? gen/boolean]
    (let [stats (cond-> {}
                  (or carry-absent-keys? (some? change)) (assoc :change24h change)
                  (or carry-absent-keys? (some? change-pct)) (assoc :change24hPct change-pct)
                  (or carry-absent-keys? (some? funding-rate)) (assoc :fundingRate funding-rate))]
      (merge {:key (str (name market-type) ":" base)
              :coin base
              :symbol (str base "-USDC")
              :base base
              :market-type market-type
              :mark mark
              :markRaw (str mark)
              :volume24h volume}
             stats))))

(def ^:private desktop-change-pattern #" \(-?\d+\.\d\d%\)$")

(def ^:private funding-rate-pattern #"^[+-]?\d+\.\d{4}%$")

(def ^:private trailing-percent-pattern #"%$")

(defn- matching
  [pattern strings]
  (filter #(re-find pattern %) strings))

(deftest desktop-row-shows-change-and-funding-only-when-the-market-carries-them-property-test
  (let [property
        (prop/for-all [market row-market-gen
                       selected? gen/boolean]
          (let [{:keys [change24h change24hPct fundingRate market-type]} market
                strings (rendered-strings (rows/asset-list-item market selected? false #{} #{} #{}))
                change-strings (matching desktop-change-pattern strings)
                funding-strings (matching funding-rate-pattern strings)
                change-known? (and (some? change24h) (some? change24hPct))
                funding-known? (and (= :perp market-type) (some? fundingRate))]
            (and (if change-known?
                   (and (= 1 (count change-strings))
                        (str/ends-with? (first change-strings)
                                        (str " (" (.toFixed change24hPct 2) "%)"))
                        (= (>= change24h 0) (str/starts-with? (first change-strings) "+")))
                   (and (empty? change-strings)
                        (some #{"—"} strings)))
                 (if funding-known?
                   (= [(str (if (>= fundingRate 0) "+" "") (.toFixed (* fundingRate 100) 4) "%")]
                      (vec funding-strings))
                   (empty? funding-strings)))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))

(deftest mobile-row-shows-a-change-percentage-only-when-the-market-carries-it-property-test
  (let [property
        (prop/for-all [market row-market-gen
                       selected? gen/boolean]
          (let [{:keys [change24h change24hPct]} market
                strings (rendered-strings (rows/mobile-asset-list-item market selected? false #{}))
                percent-strings (matching trailing-percent-pattern strings)]
            (if (and (some? change24h) (some? change24hPct))
              (and (= 1 (count percent-strings))
                   (= (neg? change24hPct) (str/starts-with? (first percent-strings) "-")))
              (and (empty? percent-strings)
                   (some #{"—"} strings)))))
        result (tc/quick-check 200 property)]
    (is (true? (:pass? result)) (pr-str (:shrunk result)))))
