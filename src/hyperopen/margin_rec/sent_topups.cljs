(ns hyperopen.margin-rec.sent-topups
  "The top-ups that were sent and may still be missing in the account data.

  The latest one of each account and position holds that position back: it is not
  offered or topped up again until the account data are newer than the last moment at
  which the exchange carries the request out. Data without a time are taken as newer
  once they show another size or margin. One that certainly came to nothing is taken
  back."
  (:require [hyperopen.account.requests :as account-requests]
            [hyperopen.config :as config]))

(def path
  [:margin-rec :sent-topups])

(def ^:private slack-ms 5000)

(def ^:private longest-wait-ms
  (+ (get-in config/config [:trading :agent-expires-after-ms])
     slack-ms))

(defn- topup-key
  [state position-key]
  (account-requests/for-this-account state {:position-key position-key}))

(defn account-data
  "What the exchange last told about the positions of a dex, nil before it told anything."
  [state dex]
  (get-in state (if (seq dex)
                  [:perp-dex-clearinghouse dex]
                  [:webdata2 :clearinghouseState])))

(defn note
  "All sent top-ups, with the ones that leave now for `positions`."
  [state positions now-ms]
  (reduce (fn [sent {:keys [position-key szi equity]}]
            (assoc sent
                   (topup-key state position-key)
                   {:szi szi :equity equity :sent-at now-ms}))
          (get-in state path {})
          positions))

(defn take-back
  "The state after a request has come to nothing. `before` and `after` are the states
  right before and right after it was noted."
  [state before after]
  (let [earlier (get-in before path)
        noted (remove (fn [[k topup]] (= topup (get earlier k))) (get-in after path))]
    (reduce (fn [state* [k topup]]
              (cond
                (not= topup (get-in state* (conj path k))) state*
                (contains? earlier k) (assoc-in state* (conj path k) (get earlier k))
                :else (update-in state* path dissoc k)))
            state
            noted)))

(defn held?
  "True while a sent top-up of the position may be missing in the account data."
  [state {:keys [position-key dex szi equity]}]
  (if-let [{:keys [sent-at] :as topup} (get (get-in state path)
                                            (topup-key state position-key))]
    (let [data-at (:time (account-data state dex))]
      (if (and (number? sent-at) (number? data-at))
        (<= data-at (+ sent-at longest-wait-ms))
        (= [szi equity] [(:szi topup) (:equity topup)])))
    false))

(defn held-keys
  [state positions]
  (into #{}
        (comp (filter #(held? state %)) (map :position-key))
        positions))

(defn mark-recs
  "Marks the recommendations that were just followed with :topup-sent?."
  [state positions recs]
  (reduce (fn [recs* position-key]
            (cond-> recs*
              (contains? recs* position-key)
              (assoc-in [position-key :topup-sent?] true)))
          recs
          (held-keys state positions)))
