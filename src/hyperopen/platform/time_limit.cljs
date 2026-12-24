(ns hyperopen.platform.time-limit
  (:require [hyperopen.platform :as platform]))

(def interrupted-after-ms
  "Longer than any step of a press takes. When more time has passed, the computer slept."
  (* 5 60 1000))

(def interrupted-message
  "This was interrupted for more than five minutes and not sent.")

(defn interrupted?
  [since-ms now-ms]
  (> (- now-ms since-ms) interrupted-after-ms))

(defn in-one-go
  "`send!` for requests that one press sends one after another. A request is rejected and
  not sent when the step before it began too long ago: the computer slept since, and what
  was worked out before may have been done elsewhere or no longer be wanted."
  ([send!]
   (in-one-go send! #(platform/now-ms)))
  ([send! now-ms]
   (let [last-step-ms (atom (now-ms))]
     (fn [& args]
       (let [at-ms (now-ms)]
         (if (interrupted? @last-step-ms at-ms)
           (js/Promise.reject (ex-info interrupted-message {:delivery :not-sent
                                                            :reason :interrupted}))
           (do (reset! last-step-ms at-ms)
               (apply send! args))))))))

(defn within
  "`promise`, or a rejection that says `message` when it has not settled after `limit-ms`."
  [limit-ms message promise]
  (js/Promise.
   (fn [resolve reject]
     (let [timer (platform/set-timeout! #(reject (js/Error. message)) limit-ms)
           settle (fn [settle!]
                    (fn [value]
                      (platform/clear-timeout! timer)
                      (settle! value)))]
       (.then promise (settle resolve) (settle reject))))))
