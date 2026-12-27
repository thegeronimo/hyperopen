(ns hyperopen.strategies.domain.unentered
  "A live run that never sent an entry order opened nothing, so its end sends
  nothing. Pure."
  (:require [hyperopen.strategies.domain.attention :as attention]
            [hyperopen.strategies.domain.cycle :as cycle]
            [hyperopen.strategies.domain.holdings :as holdings]))

(defn unentered?
  "True for a live run that is held or closing although it never sent an
  entry order."
  [run]
  (and (= :live (:provenance run))
       (contains? #{:holding :exit-submitted} (:state run))
       (not (holdings/entry-sent? run))))

(defn end-run
  "End `run` as skipped and tell the user."
  [run now-ms]
  (-> (dissoc run :held-step)
      (cycle/skip-run {:id :entry} now-ms "No entry order was sent, so there is nothing to close.")
      (attention/note :missed-entry now-ms
                      "No entry order was sent this weekend. The run has ended without opening anything.")))
