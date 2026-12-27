(ns hyperopen.views.portfolio.page-inputs
  "Tells whether a store write can change what the Portfolio page shows.

  Live feeds write to the store many times a second on every route, mostly data
  this page does not show. Every root of the state counts as shown unless it is
  listed in `shown-part-by-root`."
  (:require [clojure.string :as str]
            [hyperopen.portfolio.actions :as portfolio-actions]
            [hyperopen.views.account-info.projections.outcome-contexts :as outcome-contexts]
            [hyperopen.views.portfolio.vm.benchmarks.selector :as benchmark-selector]
            [hyperopen.views.portfolio.vm.utils :as vm-utils]))

(defn- outcome-books
  "Books of outcome shares, which the page values at their best bid."
  [state]
  (into {}
        (filter (fn [[coin _book]]
                  (str/starts-with? (str coin) "#")))
        (:orderbooks state)))

(defn- outcome-market-contexts
  [state]
  (update (:active-assets state) :contexts outcome-contexts/outcome-alias-index))

(defn- benchmark-candles
  [state]
  (vm-utils/benchmark-candle-slots
   state
   (benchmark-selector/selected-returns-benchmark-coins state)
   (:interval (portfolio-actions/returns-benchmark-candle-request
               (portfolio-actions/effective-summary-time-range state)))))

(defn- shown-connection-state
  [state]
  (cond-> (:websocket state)
    (not (get-in state [:websocket-ui :show-surface-freshness-cues?]))
    (dissoc :health)))

(defn- without-snapshot-time
  [snapshot]
  (if (map? snapshot)
    (dissoc snapshot :time)
    snapshot))

(def ^:private shown-part-by-root
  {:market-observations (constantly nil)
   :orderbooks outcome-books
   :active-assets outcome-market-contexts
   :candles benchmark-candles
   :websocket shown-connection-state
   :webdata2 #(update (:webdata2 %) :clearinghouseState without-snapshot-time)
   :perp-dex-clearinghouse #(update-vals (:perp-dex-clearinghouse %) without-snapshot-time)
   :orders :orders})

(defn running-clock-shown?
  "True while the page shows a clock that counts seconds: the TWAP tab with a
  running order."
  [state]
  (and (= :twap (portfolio-actions/normalize-portfolio-account-info-tab
                 (get-in state [:portfolio-ui :account-info-tab])))
       (boolean (seq (get-in state [:orders :twap-states])))))

(defn unchanged?
  "True when everything the page shows is the same in both app states."
  [previous state]
  (or (identical? previous state)
      (and (= (count previous) (count state))
           (every? (fn [[root value]]
                     (or (identical? value (get previous root ::absent))
                         (when-let [shown-part (get shown-part-by-root root)]
                           (= (shown-part previous) (shown-part state)))))
                   state))))
