(ns hyperopen.test-support.press
  "Handles an action the way the running app does: what it saves is in the store before
  anything is sent, and what it sends goes through the guard."
  (:require [hyperopen.runtime.account-requests :as account-requests]))

(defn- save
  [state [path value]]
  (assoc-in state path value))

(defn perform!
  "Performs `effects`. Returns the results of those that `handlers`, a map from effect id
  to (fn [ctx store & args]), knows."
  [store handlers effects]
  (reduce (fn [results [effect-id & args]]
            (case effect-id
              :effects/save (do (swap! store save args) results)
              :effects/save-many (do (swap! store #(reduce save % (first args))) results)
              (if-let [handler (get handlers effect-id)]
                (conj results
                      (apply (account-requests/wrap-effect-handler effect-id handler)
                             nil store args))
                results)))
          []
          effects))

(defn press!
  "What a click on a button with `action`, a (fn [state & args]) that returns effects, does."
  [store handlers action & args]
  (perform! store handlers (apply action @store args)))

(defn answer-later
  "A promise together with the functions that settle it."
  []
  (let [settle (atom nil)
        promise (js/Promise. (fn [resolve reject]
                               (reset! settle {:resolve! resolve :reject! reject})))]
    (assoc @settle :promise promise)))

(defn soon
  "Resolves to true as soon as `(ready?)` is true, to false when that does not happen."
  [ready?]
  (js/Promise. (fn [resolve _]
                 ((fn look [turns]
                    (cond
                      (ready?) (resolve true)
                      (zero? turns) (resolve false)
                      :else (js/setImmediate look (dec turns))))
                  500))))
