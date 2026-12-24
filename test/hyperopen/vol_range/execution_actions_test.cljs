(ns hyperopen.vol-range.execution-actions-test
  "Release A action handlers emit only the vol-range-execute effect (or a
  save), never place twice while in flight, and only place a :ready review."
  (:require [cljs.test :refer-macros [deftest is]]
            [hyperopen.platform :as platform]
            [hyperopen.vol-range.application.dock-model :as dock-model]
            [hyperopen.vol-range.application.grid-store :as grid-store]
            [hyperopen.vol-range.execution-actions :as a]))

(def ready-review {:vol-range {:ui {:review-open? true} :frozen-review {:status :ready :legs [{}]}}})

(deftest place-requires-an-open-ready-review-and-is-single-flight-test
  (is (= [[:effects/vol-range-execute :place {}]] (a/place-vol-range-orders ready-review)))
  (is (= [] (a/place-vol-range-orders (assoc-in ready-review [:vol-range :frozen-review :status] :invalid))))
  (is (= [] (a/place-vol-range-orders (assoc-in ready-review [:vol-range :ui :review-open?] false))))
  (is (= [] (a/place-vol-range-orders (assoc-in ready-review [:vol-range :execution :busy [:place]] true)))
      "a double click while placing sends nothing"))

(deftest ladder-operations-target-known-grids-once-test
  (let [s {:vol-range {:execution {:grids {"g1" {:grid-id "g1"}}}}}]
    (is (= [[:effects/vol-range-execute :cancel {:grid-id "g1"}]] (a/cancel-vol-ladder s "g1")))
    (is (= [] (a/cancel-vol-ladder s "nope")))
    (is (= [] (a/cancel-vol-ladder (assoc-in s [:vol-range :execution :busy [:cancel "g1"]] true) "g1")))
    (is (= [[:effects/vol-range-execute :refresh {:grid-id "g1"}]] (a/refresh-vol-ladder s "g1")))
    (is (= [[:effects/save-many [[[:vol-range :execution :selected-grid-id] "g1"]]]] (a/select-vol-ladder s "g1")))
    (is (= [[:effects/save-many [[[:vol-range :execution :selected-grid-id] nil]]]]
           (a/select-vol-ladder (assoc-in s [:vol-range :execution :selected-grid-id] "g1") "g1"))
        "selecting the open ladder closes it")))

(def ^:private resting {:placement-state :accepted :order-state :resting})
(def ^:private gone {:placement-state :accepted :order-state :terminal})
(def ^:private unanswered {:placement-state :unknown})

(def ^:private ladders
  "Four ladders of one account, the newest on top."
  {:wallet {:address "0x1111111111111111111111111111111111111111"}
   :vol-range {:execution
               {:grids (into {}
                             (map-indexed
                              (fn [idx grid-id]
                                [grid-id {:grid-id grid-id
                                          :scope {:account-address "0x1111111111111111111111111111111111111111"}
                                          :created-at-ms (- 9000 idx)
                                          :members {"m1" {:cloids ["c1"]}}
                                          :legs {"c1" (assoc resting :cloid "c1")}}]))
                             ["g1" "g2" "g3" "g4"])}}})

(defn- becomes
  "The exchange tells at `now-ms` what has become of a ladder's order."
  [state grid-id order now-ms]
  (grid-store/noting-moves
   state now-ms
   #(update-in % [:vol-range :execution :grids grid-id :legs "c1"] merge order)))

(defn- cards
  [state]
  (map :grid-id (:active-rows (dock-model/dock state))))

(defn- press-cancel
  "Presses the cancel of ladders, each given as id and moment, one after the other.
  Returns the state after it and the ladders that are being cancelled because of it."
  [state & presses]
  (reduce (fn [result [grid-id now-ms]]
            (with-redefs [platform/now-ms (constantly now-ms)]
              (reduce (fn [result [effect-id & args]]
                        (case effect-id
                          :effects/save (update result :state assoc-in (first args) (second args))
                          :effects/vol-range-execute (update result :cancelled conj
                                                             (:grid-id (second args)))))
                      result
                      (a/cancel-vol-ladder (:state result) grid-id))))
          {:state state :cancelled []}
          (partition 2 presses)))

(def ^:private cancelled (comp :cancelled press-cancel))

(deftest a-click-that-lands-on-the-next-card-cancels-nothing-test
  (let [s (becomes ladders "g1" gone 1000)]
    (is (= [["g1" "g2" "g3" "g4"] ["g2" "g3" "g4"]] (map cards [ladders s])))
    (is (= [] (cancelled s "g2" 1499)) "its card has moved up to where the closed one was")
    (is (= ["g2"] (cancelled s "g2" 1500)))
    (is (= ["g4"] (cancelled s "g3" 1100 "g4" 1300))
        "a click on yet another card is meant for it")))

(deftest a-card-that-needs-attention-pushes-the-others-down-test
  (let [s (becomes ladders "g3" unanswered 1000)]
    (is (= ["g3" "g1" "g2" "g4"] (cards s)) "its cancel got no clear answer")
    (is (= [] (cancelled s "g2" 1100)) "g2 is now where g3 was")
    (is (= ["g3"] (cancelled s "g3" 1500)))))

(deftest a-ladder-can-be-cancelled-as-soon-as-it-is-placed-test
  (let [grids-path [:vol-range :execution :grids]
        grids (get-in ladders grids-path)
        placed (fn [state grid-id now-ms]
                 (grid-store/noting-moves
                  state now-ms
                  #(assoc-in % (conj grids-path grid-id) (get grids grid-id))))
        one (placed (assoc-in ladders grids-path {}) "g2" 1000)
        two (placed one "g1" 5000)]
    (is (= ["g2"] (cancelled one "g2" 1001)) "no other card was there before")
    (is (= [["g2"] ["g1" "g2"]] (map cards [one two])))
    (is (= [] (cancelled two "g1" 5100)) "g1 is now where g2 was")
    (is (= ["g1"] (cancelled two "g1" 5500)))))

(deftest what-happens-to-the-ladders-of-another-account-moves-no-card-test
  (let [account-b "0x2222222222222222222222222222222222222222"
        account-a (get-in ladders [:wallet :address])
        found (fn [state now-ms grid-id account]
                (grid-store/noting-moves
                 state now-ms
                 #(grid-store/merge-grid-into-state
                   % (merge (get-in ladders [:vol-range :execution :grids "g1"])
                            {:grid-id grid-id
                             :created-at-ms now-ms
                             :scope {:account-address account}}))))
        on-b (assoc-in ladders [:wallet :address] account-b)
        first-one (found on-b 1000 "b1" account-b)
        late-answer (found first-one 5000 "a1" account-a)]
    (is (= [["g1" "g2" "g3" "g4"] [] ["b1"] ["b1"]]
           (map cards [ladders on-b first-one late-answer])))
    (is (= ["b1"] (cancelled first-one "b1" 1100)) "the list of this account was empty")
    (is (= ["b1"] (cancelled late-answer "b1" 5100)) "the new ladder is not in this list")))

(deftest clicking-on-until-the-card-goes-cancels-one-ladder-test
  (doseq [gap-ms [33 300 499]]
    (let [{:keys [state cancelled]} (apply press-cancel
                                           (becomes ladders "g1" gone 5000)
                                           (mapcat #(vector "g2" (+ 5000 (* % gap-ms))) (range 1 13)))]
      (is (= [] cancelled) (str "a click every " gap-ms " ms after the card has gone"))
      (is (= ["g2"] (:cancelled (press-cancel state "g2" (+ 5000 (* 12 gap-ms) 500))))
          "after a pause a click is a new decision"))))

(deftest clicks-count-while-no-card-moves-test
  (let [cancelling-g1 #(assoc-in % [:vol-range :execution :busy [:cancel "g1"]] true)]
    (is (= ["g2" "g3" "g4"]
           (cancelled (cancelling-g1 ladders) "g2" 1000 "g3" 1100 "g4" 1200)))
    (is (= ["g2"]
           (cancelled (cancelling-g1 (becomes ladders "g1" gone 1000)) "g2" 1500))
        "a cancel that is still at work holds up no other ladder")
    (is (= ["g2"]
           (cancelled (becomes ladders "g1" {:filled "0.5"} 1000) "g2" 1100))
        "a fill of a part leaves the cards where they are")))

(deftest resync-targets-the-current-monitoring-epoch-once-test
  (let [s {:vol-range {:execution {:monitoring {:epoch 4 :status :resyncing}}}}]
    (is (= [[:effects/vol-range-execute :resync {:epoch 4}]] (a/resync-vol-ladders s)))
    (is (= [] (a/resync-vol-ladders (assoc-in s [:vol-range :execution :busy [:resync]] true)))
        "one resync at a time")
    (is (= [] (a/resync-vol-ladders {})) "nothing without live monitoring")))
