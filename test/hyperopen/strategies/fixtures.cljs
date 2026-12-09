(ns hyperopen.strategies.fixtures
  "Shared fixtures for Strategies tests: the research note's worked example,
  a small venue market list, and instants on a January (EST) and a July (EDT)
  weekend so daylight saving is exercised. Monday 18 January 2027 is a US
  holiday, so that weekend also shows the cycle still ends Sunday 20:00."
  (:require [hyperopen.strategies.catalog.weekend-reversal :as weekend]))

(def document
  "Version 1 of the shipped rule: an explicit coin-list universe, no cap and a
  flat cost, which the generic runtime tests drive. Version 2's own rules are
  covered in `weekend-reversal-v2-test`."
  weekend/document-v1)

(def default-parameters
  (into {} (map (fn [[k v]] [k (:default v)])) (:parameters document)))

(def worked-example-rows
  "Four markets, own moves +2.0%, +0.5%, -0.5%, -2.0% as exact ratios so the
  log returns demean to the published relative moves within rounding."
  [{:coin "xyz:A" :market {:coin "xyz:A" :dex "xyz" :sz-decimals 3 :max-leverage 10 :only-isolated? false :delisted? false}
    :snapshots {:reference {:mid 100.0 :last-trade-age-ms 1000} :signal {:mid 102.0 :last-trade-age-ms 1000}}}
   {:coin "xyz:B" :market {:coin "xyz:B" :dex "xyz" :sz-decimals 3 :max-leverage 10 :only-isolated? false :delisted? false}
    :snapshots {:reference {:mid 100.0 :last-trade-age-ms 1000} :signal {:mid 100.5 :last-trade-age-ms 1000}}}
   {:coin "xyz:C" :market {:coin "xyz:C" :dex "xyz" :sz-decimals 3 :max-leverage 10 :only-isolated? false :delisted? false}
    :snapshots {:reference {:mid 100.0 :last-trade-age-ms 1000} :signal {:mid 99.5 :last-trade-age-ms 1000}}}
   {:coin "xyz:D" :market {:coin "xyz:D" :dex "xyz" :sz-decimals 3 :max-leverage 10 :only-isolated? false :delisted? false}
    :snapshots {:reference {:mid 100.0 :last-trade-age-ms 1000} :signal {:mid 98.0 :last-trade-age-ms 1000}}}])

(def worked-example-gross-usd 100000)

(def worked-example-parameters
  (assoc default-parameters :universe-coins ["xyz:A" "xyz:B" "xyz:C" "xyz:D"] :minimum-eligible 4))

(def venue-markets
  "Shape of one `metaAndAssetCtxs` row after normalization (see
  `hyperopen.strategies.contracts/market-fields`)."
  [{:coin "xyz:NVDA" :dex "xyz" :sz-decimals 3 :max-leverage 10 :only-isolated? false :delisted? false :growth-mode? true :day-volume 309673478.0 :mark 132.63}
   {:coin "xyz:TSLA" :dex "xyz" :sz-decimals 3 :max-leverage 20 :only-isolated? false :delisted? false :growth-mode? true :day-volume 123012417.0 :mark 368.76}
   {:coin "xyz:CRWV" :dex "xyz" :sz-decimals 2 :max-leverage 10 :only-isolated? true :delisted? false :growth-mode? true :day-volume 53422097.0 :mark 46.445}
   {:coin "xyz:MSTR" :dex "xyz" :sz-decimals 3 :max-leverage 10 :only-isolated? true :delisted? false :growth-mode? false :day-volume 31990210.0 :mark 63.866}
   {:coin "xyz:GOLD" :dex "xyz" :sz-decimals 2 :max-leverage 20 :only-isolated? false :delisted? false :growth-mode? true :day-volume 1.0 :mark 4000.0}
   {:coin "xyz:OLD" :dex "xyz" :sz-decimals 2 :max-leverage 10 :only-isolated? false :delisted? true :growth-mode? false :day-volume 0.0 :mark 1.0}])

(def january
  "EST weekend. 15 to 17 January 2027; Monday 18 January is a US holiday."
  {:friday-16-00 1800046800000
   :saturday-11-00 1800115200000
   :saturday-12-00 1800118800000
   :sunday-20-00 1800234000000
   :sunday-20-30 1800235800000
   :monday-09-00 1800280800000})

(def july
  "EDT weekend, 17 to 19 July 2026."
  {:friday-16-00 1784318400000
   :saturday-11-00 1784386800000
   :sunday-20-00 1784505600000})

(def minute-ms 60000)
(def hour-ms 3600000)
