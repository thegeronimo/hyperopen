(ns hyperopen.strategies.defaults
  "Default `[:strategies]` app state (HO-SPEC-015 v0.3). The registry starts
  with the shipped documents; imported documents, sleeves and runs arrive from
  IndexedDB through `[:effects/strategies-io :load-persisted {}]`."
  (:require [hyperopen.strategies.registry :as registry]))

(defn ui-state []
  {:selected-strategy-id nil
   :selected-sleeve-id nil
   :settings-open? false
   :parameter-drafts {}
   :parameter-errors {}
   :persisted? false
   :load-error nil})

(defn state []
  {:registry {:documents (registry/registry-index (registry/shipped-documents))}
   :sleeves {}
   :runs {}
   :busy #{}
   :replay {}
   :watcher {:last-tick-ms nil}
   :ui (ui-state)
   :dev {:clock-ms nil}})
