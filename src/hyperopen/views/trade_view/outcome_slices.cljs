(ns hyperopen.views.trade-view.outcome-slices
  "The parts of the app state that only outcome markets need on the trade page."
  (:require [clojure.string :as str]
            [hyperopen.outcomes.application.merge-submission :as merge-submission]))

(defn books
  "Outcome share values are marked at the best bid, so the account tables get
   the outcome books (and the fee rates that price the exit), nothing else."
  [state]
  {:orderbooks (into {}
                     (filter (fn [[coin _]]
                               (and (string? coin) (str/starts-with? coin "#"))))
                     (:orderbooks state))
   :portfolio {:user-fees (get-in state [:portfolio :user-fees])}})

(defn underlying-price
  "An outcome ladder's ticket draws its rungs against the underlying's live
   price; pass that one number rather than the whole market catalog."
  [state]
  (when-let [subject (get-in state [:active-market :outcome-subject])]
    {:outcome-underlying-price
     (or (get-in state [:active-assets :contexts subject :mark])
         (get-in state [:asset-selector :market-by-key (str "perp:" subject) :mark]))}))

(defn ticket
  "What only an outcome market's ticket reads: the merge ticket, the typed limit and the
   fee rates that say what an exit pays."
  [state]
  (when (= :outcome (get-in state [:active-market :market-type]))
    {:outcome-ticket (merge-submission/shown-ticket state)
     :portfolio {:user-fees (get-in state [:portfolio :user-fees])}}))
