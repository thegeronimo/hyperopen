(ns hyperopen.position-risk.requests
  (:require [hyperopen.api.default :as api]
            [hyperopen.api.default.state :as api-state]
            [hyperopen.api.endpoints.market :as market]
            [hyperopen.api.endpoints.orders :as orders]
            [hyperopen.platform :as platform]
            [hyperopen.portfolio.vault-attribution-effects :as ledger]
            [hyperopen.position-risk.history :as history]
            [hyperopen.position-risk.volatility :as vol]))

(defn individual-fills! [address until active?]
  (letfn [(page! [from rows]
            (-> (orders/request-user-fills-by-time!
                 api-state/post-info! address
                 {:start-ms from :end-ms until :aggregate? false}
                 {:priority :low :active?-fn active? :dedupe-key [:risk-fills address from until]})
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

(defn transfers! [address through active?]
  (-> (ledger/fetch-ledger-pages!
       (fn [user from _ opts]
         (api/request-user-non-funding-ledger-updates!
          user from through (assoc opts :priority :low :active?-fn active?)))
       address)
      (.catch (fn [_] {:partial? true}))))

(defn funding! [address from through active?]
  (-> (api/request-user-funding-history!
       address {:start-time-ms from :end-time-ms through :priority :low :active?-fn active?})
      (.then (fn [rows] {:from from :through through :rows rows}))))

(defn forecast! [network coin now active?]
  (let [origin (vol/boundary now vol/hour)
        key [:volatility network coin origin]]
    (-> (market/request-candle-snapshot!
         api-state/post-info! platform/now-ms coin
         {:interval :1h :bars 2161 :priority :low :end-time-ms origin
          :active?-fn active? :dedupe-key key :cache-key key})
        (.then #(vol/forecast network coin % now)))))

(defn candles! [coin [step end bars] active?]
  (-> (market/request-candle-snapshot!
       api-state/post-info! platform/now-ms coin
       {:interval step :bars bars :end-time-ms end :priority :low
        :active?-fn active? :dedupe-key [:risk-history coin step end bars]})
      (.then (fn [rows]
               (into {} (keep (fn [row]
                                (when-let [bar (history/candle step row)]
                                  (when (and (<= (:at bar) end) (= coin (:s row coin))
                                             (= (name step) (:i row (name step))))
                                    [[step (:from bar)] bar])))) rows)))))
