(ns hyperopen.strategies.domain.attempts
  "What the stored send attempts of a live run say about its orders. Pure.

  An attempt is `{:run-id :kind :nonce :cloids :orders :at-ms
  :expires-after-ms}`, stored right before its request left. An entry or trim
  order that was tried and has no record on the run may have been carried out,
  so it counts as `:unknown`: it is never sent again and no trim is worked out
  while it is missing. An attempt that does not say which orders it sent is
  only counted: with one of those the run sends no further entry order."
  (:require [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.live-cycle :as live-cycle]
            [hyperopen.strategies.domain.order-records :as records]))

(def ^:private planned-kinds
  "Kinds whose orders are stored on the run before they are sent."
  #{:entry :trim})

(defn- open-live-run? [run]
  (and (live-cycle/live-run? run)
       (not (contracts/terminal-run-state? (:state run)))))

(def ^:private other-kinds #{:exit :flatten :cancel})

(defn- kind-of [attempt] (some-> (:kind attempt) keyword))

(defn- planned [run attempt]
  (let [kind (kind-of attempt)]
    (when (contains? planned-kinds kind)
      (into {} (map (juxt :cloid identity)) (get-in run [:intents kind])))))

(defn- understood? [run {:keys [cloids] :as attempt}]
  (or (contains? other-kinds (kind-of attempt))
      (let [intents (planned run attempt)]
        (and (seq cloids)
             (every? #(or (contains? intents %) (contains? (:orders run) %)) cloids)))))

(defn not-understood
  "How many of `attempts` do not say which orders of `run` they sent."
  [run attempts]
  (count (remove #(understood? run %) attempts)))

(defn unanswered
  "`{cloid record}` of the entry and trim orders in `attempts` that the open
  live `run` has no record of."
  [run attempts]
  (if (open-live-run? run)
    (into {}
          (mapcat (fn [{:keys [cloids nonce at-ms] :as attempt}]
                    (let [intents (planned run attempt)]
                      (keep (fn [cloid]
                              (when-let [intent (and (not (contains? (:orders run) cloid)) (get intents cloid))]
                                [cloid (records/order-record intent {:nonce nonce} at-ms)]))
                            cloids))))
          attempts)
    {}))

(defn- by-cloid [orders] (into {} (map (juxt :cloid identity)) orders))

(defn unsettled
  "The orders in `attempts` that the open live `run` has no answer for, each
  with its `:kind`, `:nonce`, `:sent-at-ms` and `:expires-after-ms`. One that
  only an attempt of an older version tells of has no `:coin`."
  [run attempts]
  (if (open-live-run? run)
    (let [tried (into {}
                      (mapcat (fn [{:keys [cloids orders nonce at-ms expires-after-ms] :as attempt}]
                                (let [known (merge (by-cloid orders) (planned run attempt))]
                                  (map (fn [cloid]
                                         [cloid (assoc (get known cloid)
                                                       :cloid cloid :kind (kind-of attempt) :nonce nonce
                                                       :sent-at-ms at-ms :expires-after-ms expires-after-ms)])
                                       cloids))))
                      attempts)]
      (into []
            (comp (remove #(records/answered? run (key %))) (map val))
            (merge-with merge tried (:orders run))))
    []))

(defn with-attempts
  "`run` with what the journal's attempts add to it: a record for every order
  that was tried and has none, and the number of attempts that cannot be
  read. `journaled` is everything the journal holds about the run."
  [run {:keys [unanswered unreadable-attempts]}]
  (cond-> run
    (seq unanswered) (update :orders #(merge unanswered %))
    (pos? (or unreadable-attempts 0)) (assoc :unreadable-attempts unreadable-attempts)))
