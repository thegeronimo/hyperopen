(ns hyperopen.trading.order-type-registry)

(def ^:private default-order-type-capabilities
  {:sections []
   :limit-like? false
   :supports-tpsl? true
   :supports-post-only? false
   :show-scale-preview? false
   :show-liquidation-row? true
   :show-slippage-row? false})

(def order-type-config
  {:market {:label "Market"
            :show-slippage-row? true}
   :limit {:label "Limit"
           :limit-like? true}
   :stop-market {:label "Stop Market"
                 :sections [:trigger]
                 :limit-like? false
                 :supports-tpsl? true}
   :stop-limit {:label "Stop Limit"
                :sections [:trigger]
                :limit-like? true
                :supports-tpsl? true
                :supports-post-only? false}
   :take-market {:label "Take Market"
                 :sections [:trigger]
                 :limit-like? false
                 :supports-tpsl? true}
   :take-limit {:label "Take Limit"
                :sections [:trigger]
                :limit-like? true
                :supports-tpsl? true
                :supports-post-only? false}
   :scale {:label "Scale"
           :sections [:scale]
           :limit-like? false
           :supports-tpsl? false
           :supports-post-only? true
           :show-scale-preview? true
           :show-liquidation-row? false}
   :twap {:label "TWAP"
          :sections [:twap]
          :limit-like? false
          :supports-tpsl? false}})

(def pro-order-type-order
  [:scale :stop-limit :stop-market :take-limit :take-market :twap])

(defn pro-order-types []
  pro-order-type-order)

(defn order-type-entry [order-type]
  (let [key* (if (keyword? order-type) order-type :limit)
        raw-entry (or (get order-type-config key*)
                      (get order-type-config :limit))]
    (merge default-order-type-capabilities raw-entry)))

(defn order-type-label [order-type]
  (or (:label (order-type-entry order-type))
      "Stop Market"))

(defn supports-tpsl?
  "True when orders of this type can carry TP/SL legs on the wire."
  [order-type]
  (boolean (:supports-tpsl? (order-type-entry order-type))))

(defn order-type-sections [order-type]
  (:sections (order-type-entry order-type)))
