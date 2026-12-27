(ns hyperopen.position-risk.module
  "Lazy-module entry for the position risk and volatility runtime.

  Loaded after startup through hyperopen.position-risk-modules; nothing in
  here may be required from :main."
  (:require [hyperopen.position-risk.runtime :as runtime]))

(defn ^:export start
  [store]
  (runtime/start! store))

(goog/exportSymbol "hyperopen.position_risk.module.start" start)
