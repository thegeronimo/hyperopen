(ns hyperopen.strategies.registry
  "The strategy documents the app ships, and lookups over any set of
  documents by identity."
  (:require [hyperopen.strategies.catalog.weekend-reversal :as weekend]
            [hyperopen.strategies.contracts :as contracts]))

(defn shipped-documents
  "Every shipped document version. Older versions stay so runs recorded on
  them still resolve their own rule."
  []
  weekend/documents)

(def parameter-carryovers
  "`{[strategy-id version] (fn [params] carried)}`: for a sleeve leaving that
  shipped version, the next version's values for settings the user changed
  under parameters that were renamed or replaced."
  {[:weekend-reversal 1] weekend/carry-v1-parameters})

(defn registry-index
  "Map of `[id version]` to document."
  [documents]
  (into {} (map (juxt contracts/document-key identity)) documents))

(defn document-by-id
  "The highest version among `documents` with `:id` equal to `id`, or nil."
  [documents id]
  (let [matches (filter #(= id (:id %)) documents)]
    (when (seq matches)
      (apply max-key :version matches))))
