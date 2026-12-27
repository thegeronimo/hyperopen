(ns hyperopen.startup.runtime.support)

(defn startup-state
  [{:keys [startup-runtime runtime]}]
  (if startup-runtime
    @startup-runtime
    (:startup @runtime)))

(defn swap-startup-state!
  [{:keys [startup-runtime runtime]} update-fn & args]
  (if startup-runtime
    (apply swap! startup-runtime update-fn args)
    (swap! runtime update :startup
           (fn [state]
             (apply update-fn state args)))))

(def ^:private default-route-aware-delay-ms
  1200)

(defn route-aware-delay-ms
  [value]
  (if (number? value)
    (max 0 (js/Math.floor value))
    default-route-aware-delay-ms))
