(ns hyperopen.position-risk.requests
  (:require [hyperopen.api.default :as api]
            [hyperopen.api.default.state :as api-state]
            [hyperopen.api.endpoints.market :as market]
            [hyperopen.api.endpoints.orders :as orders]
            [hyperopen.platform :as platform]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.volatility :as vol]))

(defn individual-fills! [address until]
  (letfn [(page! [from rows]
            (-> (orders/request-user-fills-by-time!
                 api-state/post-info! address
                 {:start-ms from :end-ms until :aggregate? false}
                 {:priority :low :dedupe-key [:risk-fills address from until]})
                (.then
                 (fn [page]
                   (when-not (sequential? page) (throw (js/Error. "Missing fill page")))
                   (let [next-time (when (seq page) (apply max (map :time page)))
                         accumulated (into rows page)]
                     (cond
                       (< (count page) 2000) accumulated
                       (or (> (count accumulated) 14000) (<= next-time from))
                       (throw (js/Error. "Ambiguous fill page boundary"))
                       :else (page! next-time accumulated)))))))]
    (page! 0 [])))

(defn funding! [address from through]
  (-> (api/request-user-funding-history!
       address {:start-time-ms from :end-time-ms through :priority :low})
      (.then (fn [rows] {:from from :through through :rows rows}))))

(defn forecast! [network coin now]
  (let [origin (vol/boundary now vol/hour)]
    (letfn [(load! [retry?]
              (let [key [:volatility network coin origin retry?]]
                (-> (market/request-candle-snapshot!
                     api-state/post-info! platform/now-ms coin
                     {:interval :1h :bars 2161 :priority :low :end-time-ms origin
                      :dedupe-key key :cache-key key})
                    (.then (fn [rows]
                             (let [model (vol/forecast network coin rows now)]
                               (if (and (not retry?) (:retry? model))
                                 (load! true)
                                 model)))))))]
      (load! false))))

(defn candles! [coin [step end bars]]
  (-> (api/request-candle-snapshot! coin :interval step :bars bars :end-time-ms end :priority :low)
      (.then (fn [rows]
               (into {} (keep (fn [row]
                                (when-let [bar (history/candle step row)]
                                  (when (<= (:at bar) end)
                                    [[step (:from bar)] bar])))) rows)))))
