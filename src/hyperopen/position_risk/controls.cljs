(ns hyperopen.position-risk.controls)

(def path [:account-info :positions])
(def durations [15 30 60 120 240 480 720 1440 4320 10080])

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
      :view (save :risk? (= value :risk))
      :expand [[:effects/save-many [[(conj path :expanded-risk) (when (not= value (:expanded-risk ui)) value)]
                                    [(conj path :editing-risk) nil] [(conj path :inspected-risk) nil]]]]
      :edit (toggle :editing-risk)
      :inspect (save :inspected-risk value)
      :dismiss [[:effects/save [:risk-notice] nil]]
      :sort (let [{:keys [column direction]} (:risk-sort ui {:column :giveback :direction :desc})]
              (save :risk-sort {:column value
                                :direction (if (and (= column value) (= direction :desc))
                                             :asc :desc)}))
      (:reminder :clear-history) (save :risk-intent [op value])
      [])))

(defn sort-rows [rows {:keys [column direction]}]
  (let [field (or column :giveback)
        value (if (= :coin field) :coin-label #(get-in % [:analytics field]))]
    (sort (fn [a b]
            (let [x (value a) y (value b)]
              (cond (= x y) (compare (:row-key a) (:row-key b))
                    (nil? x) 1 (nil? y) -1
                    (= direction :asc) (compare x y)
                    :else (compare y x))))
          rows)))
