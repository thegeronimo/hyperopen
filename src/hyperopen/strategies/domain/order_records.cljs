(ns hyperopen.strategies.domain.order-records
  "The records a live run keeps of its orders, by client order id: what was
  planned and what came back. Pure."
  (:require [hyperopen.strategies.domain.cycle :as cycle]))

(defn order-record
  "The run's record of one order: what was planned and what came back. Without
  an answer in `outcome` its status is `:unknown`."
  [intent outcome now-ms]
  (merge (select-keys intent [:cloid :coin :side :size :limit-px :kind :attempt-index :child-index :reduce-only?])
         {:status :unknown :filled-size 0 :sent-at-ms now-ms}
         (select-keys outcome [:status :filled-size :avg-px :oid :error :mid-at-send :sent-at-ms
                               :nonce :http-status :delivery])))

(defn answered?
  "True when `run` knows what became of the order `cloid`."
  [run cloid]
  (let [status (get-in run [:orders cloid :status])]
    (and (some? status) (not= :unknown status))))

(defn- fill-of [record]
  (when (pos? (or (:filled-size record) 0))
    {:coin (:coin record) :side (:side record) :size (:filled-size record)
     :px (:avg-px record) :usd (* (:filled-size record) (or (:avg-px record) 0))
     :cloid (:cloid record) :kind (:kind record) :at-ms (:sent-at-ms record)}))

(defn with-records
  "`run` with `records` of its orders; what they filled moves the positions."
  [run records]
  (let [fills (keep fill-of records)
        run (reduce (fn [r rec] (assoc-in r [:orders (:cloid rec)] rec)) run records)]
    (cond-> (reduce (fn [r fill] (update-in r [:fills (:kind fill)] (fnil conj []) fill)) run fills)
      (seq fills) (update :positions cycle/positions-after fills))))
