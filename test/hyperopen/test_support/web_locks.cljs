(ns hyperopen.test-support.web-locks
  "A stand-in for `navigator.locks`, which the tests otherwise run without.")

(defn- put!
  [value]
  (js/Object.defineProperty js/navigator "locks"
                            #js {:value value :configurable true :writable true}))

(defn stand-in!
  "Lets `request` answer the requests for locks. Returns what takes it away again."
  [{:keys [request]}]
  (let [before (.-locks js/navigator)]
    (put! #js {:request request})
    #(put! before)))
