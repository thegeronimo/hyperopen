(ns hyperopen.strategies.domain.settings
  "The settings of sleeves when several tabs are open: what a tab changed,
  how that joins what is stored, and what the stored settings allow. Pure."
  (:require [clojure.string :as str]))

(defn active?
  "Only armed sleeves with capital run cycles."
  [sleeve]
  (and (:armed? sleeve) (pos? (or (:allocated-usd sleeve) 0))))

(defn changes
  "What to write when a tab's sleeves go from `before` to `after`
  (`{id sleeve}`): the changed ones under `:sleeves`, the tab's own earlier
  copies of them under `:before`, the ids of those that are gone under
  `:removed`."
  [before after]
  (let [changed (into {} (remove (fn [[id sleeve]] (= sleeve (get before id)))) after)
        earlier (select-keys before (keys changed))
        removed (into [] (remove #(contains? after %)) (keys before))]
    (cond-> {:sleeves changed}
      (seq earlier) (assoc :before earlier)
      (seq removed) (assoc :removed removed))))

(defn- nested? [k & values]
  (and (contains? #{:parameters :review-rule} k) (every? map? values)))

(defn with-changes
  "`stored` with only what differs between `before` and `after`; parameters
  and the review rule are taken field by field."
  [stored before after]
  (reduce (fn [acc k]
            (let [old (get before k)
                  new (get after k)]
              (cond
                (and (= old new) (= (contains? before k) (contains? after k))) acc
                (nested? k old new (get acc k)) (assoc acc k (with-changes (get acc k) old new))
                (contains? after k) (assoc acc k new)
                :else (dissoc acc k))))
          stored
          (into (set (keys before)) (keys after))))

(defn entry-refusal
  "Why `sleeve` lets no live entry order leave, or nil."
  [sleeve]
  (cond
    (nil? sleeve) :sleeve/missing
    (not (active? sleeve)) :sleeve/paused
    (not= :live (:mode sleeve)) :sleeve/paper
    :else nil))

(defn- address [holder] (some-> (get-in holder [:account :address]) str/lower-case))

(defn approval-refusal
  "Why `run` cannot be approved on its account with the `stored` sleeve, or
  nil."
  [stored run]
  (cond
    (nil? stored) :sleeve/missing
    (not= (address stored) (address run)) :sleeve/account-changed
    :else nil))
