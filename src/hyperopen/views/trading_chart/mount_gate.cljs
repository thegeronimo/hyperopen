(ns hyperopen.views.trading-chart.mount-gate
  "Decides what the chart host's Replicant lifecycle hook does. A host whose
   candle request has not answered yet is marked deferred instead of mounting
   an empty chart: the chart's price axis, legend and volume overlay are then
   first laid out against real candles, so nothing shifts when they arrive.
   A mounted chart is never torn down for the flag."
  (:require [hyperopen.views.trading-chart.runtime-state :as chart-runtime]))

(defn mount-deferred?
  [node]
  (true? (:mount-deferred? (chart-runtime/get-state node))))

(defn lifecycle-step
  "Returns :mount, :update, :unmount or :wait for a Replicant `life-cycle`
   on `node`, recording or clearing the deferral in the node's runtime state."
  [life-cycle node defer-mount?]
  (let [deferred? (mount-deferred? node)]
    (case life-cycle
      :replicant.life-cycle/mount
      (if defer-mount?
        (do (chart-runtime/set-state! node {:mount-deferred? true})
            :wait)
        :mount)

      :replicant.life-cycle/update
      (cond
        (not deferred?) :update
        defer-mount? :wait
        :else (do (chart-runtime/clear-state! node)
                  :mount))

      :replicant.life-cycle/unmount
      (if deferred?
        (do (chart-runtime/clear-state! node)
            :wait)
        :unmount)

      :wait)))
