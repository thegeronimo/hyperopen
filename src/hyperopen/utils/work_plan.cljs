(ns hyperopen.utils.work-plan
  "A pure computation written as a vector of stages, run either at once
   (`run-plan`) or across several main-thread tasks (`run-plan!`).

   A stage is a function `acc -> acc`, or a map
   `{:items (fn [acc] items) :step (fn [acc item] acc)}` that folds its items
   one at a time. Both runners apply the same functions to the same values in
   the same order, so their results are equal; `run-plan!` only decides where
   the main thread may run other work in between.")

(defn- item-stage?
  [stage]
  (map? stage))

(defn- stage-items
  [stage acc]
  (vec ((:items stage) acc)))

(defn run-plan
  "Thread `init` through every stage of `stages` and return the result."
  [init stages]
  (reduce (fn [acc stage]
            (if (item-stage? stage)
              (reduce (:step stage) acc (stage-items stage acc))
              (stage acc)))
          init
          stages))

(defn run-plan!
  "Run `stages` like `run-plan`, but after any unit of work (a function stage
   or one item of an item stage) that ends `budget-ms` or more after the
   current task began, wait for `(yield!)` — a promise that resolves in a
   later task — before continuing, or before resolving when it was the last
   unit, so the caller's continuation also starts with a fresh budget. `now-ms`
   reads a clock. Returns a promise of the result; it rejects with any error a
   stage throws."
  [init stages {:keys [yield! now-ms budget-ms]}]
  (let [stages (vec stages)
        stage-count (count stages)]
    (js/Promise.
     (fn [resolve reject]
       (letfn [(run-slice [acc stage-idx items item-idx]
                 (let [started-ms (now-ms)
                       spent? #(>= (- (now-ms) started-ms) budget-ms)]
                   (try
                     (loop [acc acc
                            stage-idx stage-idx
                            items items
                            item-idx item-idx]
                       (cond
                         (and items (< item-idx (count items)))
                         (let [acc* ((:step (nth stages stage-idx)) acc (nth items item-idx))]
                           (if (spent?)
                             (pause acc* stage-idx items (inc item-idx))
                             (recur acc* stage-idx items (inc item-idx))))

                         items
                         (recur acc (inc stage-idx) nil 0)

                         (>= stage-idx stage-count)
                         (resolve acc)

                         (item-stage? (nth stages stage-idx))
                         (recur acc stage-idx (stage-items (nth stages stage-idx) acc) 0)

                         :else
                         (let [acc* ((nth stages stage-idx) acc)]
                           (if (spent?)
                             (pause acc* (inc stage-idx) nil 0)
                             (recur acc* (inc stage-idx) nil 0)))))
                     (catch :default error
                       (reject error)))))
               (pause [acc stage-idx items item-idx]
                 (-> (yield!)
                     (.then (fn [_]
                              (run-slice acc stage-idx items item-idx)))
                     (.catch reject)))]
         (run-slice init 0 nil 0))))))
