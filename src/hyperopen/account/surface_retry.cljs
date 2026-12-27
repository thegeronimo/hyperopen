(ns hyperopen.account.surface-retry
  "Timers that ask again for a part of the shown account, or for the market list,
  after the request for it failed. The request itself has tried several times by
  then, within seconds; these waits outlast a rate limit or an outage."
  (:require [hyperopen.platform :as platform]))

(def ^:private waits-ms
  [5000 15000 30000 60000 120000])

(defonce ^:private timers
  (atom {}))

(defn- wait-ms
  [failures]
  (nth waits-ms (dec failures) (peek waits-ms)))

(defn- page-hidden?
  []
  (and (exists? js/document)
       (= "hidden" (.-visibilityState js/document))))

(defn schedule!
  "Calls `ask-again!` after a wait that grows with the number of `failures` so
  far; a hidden page keeps waiting. Each surface has one timer, the latest."
  [surface failures ask-again!]
  (some-> (get @timers surface) platform/clear-timeout!)
  (swap! timers assoc surface
         (platform/set-timeout!
          (fn []
            (swap! timers dissoc surface)
            (if (page-hidden?)
              (schedule! surface failures ask-again!)
              (ask-again!)))
          (wait-ms failures))))

(defn cancel-all!
  []
  (run! platform/clear-timeout! (vals @timers))
  (reset! timers {}))
