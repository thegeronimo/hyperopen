(ns hyperopen.position-risk.controls
  (:require [hyperopen.account.context :as context]))

(def path [:account-info :positions])
(def durations [15 30 60 120 240 480 720 1440 4320 10080])

(defn scope [state]
  [(str (or (:network state) :mainnet)) (context/effective-account-address state)])

(defn selected-holding [state]
  (when-let [[account base] (get-in state (conj path :holding))]
    (when (= account (scope state)) base)))

(defn detail-open?
  "Whether the account panel shows the risk detail of a position or a holding."
  [state]
  (case (get-in state [:account-info :selected-tab])
    :balances (some? (selected-holding state))
    :positions (let [{:keys [risk? expanded-risk]} (get-in state path)]
                 (boolean (and risk? expanded-risk)))
    false))

(defn expanded-coin [state]
  (let [{:keys [risk? expanded-risk expanded-scope]} (get-in state path)]
    (when (and risk? (= :positions (get-in state [:account-info :selected-tab]))
               (= expanded-scope (scope state)))
      (if (vector? expanded-risk) (get expanded-risk 3) expanded-risk))))

(defn opened?
  "Whether `state` shows the risk detail of another position or holding than `old`."
  [old state]
  (letfn [(detail [state]
            (let [tab (get-in state [:account-info :selected-tab])]
              [tab (if (= :balances tab) (selected-holding state) (expanded-coin state))]))]
    (and (not (identical? (:account-info old) (:account-info state)))
         (some? (peek (detail state)))
         (not= (detail old) (detail state)))))

(defn reminder [trade minutes revision]
  (when (and (:key trade) (some #{minutes} durations))
    {:trade (pr-str (:key trade)) :duration minutes :revision revision
     :deadline (+ (:opened-at trade) (* minutes 60000))}))

(defn due? [trade value now]
  (and (:key trade) (= (pr-str (:key trade)) (:trade value))
       (number? (:deadline value)) (<= (:deadline value) now)
       (not= (:revision value) (:delivered value))))

(defn action [state op value]
  (let [ui (get-in state path)
        save (fn [k v] [[:effects/save (conj path k) v]])
        toggle (fn [k] (save k (when (not= value (get ui k)) value)))]
    (case op
      :view [[:effects/save-many [[(conj path :risk?) (= value :risk)]
                                  [(conj path :expanded-risk) nil]
                                  [(conj path :editing-risk) nil]
                                  [(conj path :inspected-risk) nil]]]]
      :holding [[:effects/save-many [[(conj path :holding)
                                      (when (and value (not= value (selected-holding state))) [(scope state) value])]
                                     [(conj path :editing-risk) nil] [(conj path :inspected-risk) nil]]]]
      :expand [[:effects/save-many [[(conj path :expanded-scope) (scope state)]
                                    [(conj path :expanded-risk) (when (not= value (:expanded-risk ui)) value)]
                                    [(conj path :editing-risk) nil] [(conj path :inspected-risk) nil]]]]
      :edit (toggle :editing-risk)
      :inspect (save :inspected-risk value)
      :dismiss [[:effects/save [:risk-notices]
                 (filterv #(not= value (:revision %)) (:risk-notices state))]]
      :sort (let [{:keys [column direction]} (:risk-sort ui {:column :giveback :direction :desc})]
              (save :risk-sort {:column value
                                :direction (if (and (= column value) (= direction :desc))
                                             :asc :desc)}))
      (:reminder :clear-history) (save :risk-intent [op value])
      [])))

(defn sort-rows [rows {:keys [column direction]}]
  (let [field (or column :giveback)
        value (if (= :coin field) :coin-label
                  #(or (get-in % [:analytics field]) (get-in % [:analytics :observed field])))]
    (sort (fn [a b]
            (let [x (value a) y (value b)]
              (cond (= x y) (compare (:row-key a) (:row-key b))
                    (nil? x) 1 (nil? y) -1
                    (= direction :asc) (compare x y)
                    :else (compare y x))))
          rows)))
