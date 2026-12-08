(ns hyperopen.utils.work-plan-test
  (:require [cljs.test :refer-macros [async deftest is]]
            [hyperopen.utils.work-plan :as work-plan]))

(def ^:private sample-stages
  [(fn [acc] (assoc acc :seen []))
   {:items (fn [_] [1 2 3])
    :step (fn [acc item] (update acc :seen conj item))}
   {:items (fn [acc] (map #(* 10 %) (:seen acc)))
    :step (fn [acc item] (update acc :total + item))}
   {:items (fn [_] [])
    :step (fn [_ _] (throw (js/Error. "empty stages run no steps")))}
   (fn [acc] (assoc acc :done? true))])

(defn- immediate-run-opts
  [yields]
  {:yield! (fn []
             (swap! yields inc)
             (js/Promise.resolve nil))
   :now-ms (let [clock (atom 0)]
             (fn [] (swap! clock + 5)))
   :budget-ms 0})

(deftest run-plan-threads-function-and-item-stages-in-order-test
  (is (= {:total 60 :seen [1 2 3] :done? true}
         (work-plan/run-plan {:total 0} sample-stages)))
  (is (= {:a 1} (work-plan/run-plan {:a 1} []))))

(deftest run-plan!-yields-between-units-and-matches-run-plan-test
  (async done
    (let [yields (atom 0)]
      (-> (work-plan/run-plan! {:total 0} sample-stages (immediate-run-opts yields))
          (.then (fn [result]
                   (is (= (work-plan/run-plan {:total 0} sample-stages) result))
                   (is (= 8 @yields) "one yield after each of the 8 units, the last before resolving")
                   (done)))
          (.catch (fn [error]
                    (is false (str "Unexpected error: " error))
                    (done)))))))

(deftest run-plan!-runs-in-one-task-while-within-budget-test
  (async done
    (let [yields (atom 0)]
      (-> (work-plan/run-plan! {:total 0}
                               sample-stages
                               {:yield! (fn []
                                          (swap! yields inc)
                                          (js/Promise.resolve nil))
                                :now-ms (constantly 0)
                                :budget-ms 8})
          (.then (fn [result]
                   (is (= {:total 60 :seen [1 2 3] :done? true} result))
                   (is (= 0 @yields))
                   (done)))
          (.catch (fn [error]
                    (is false (str "Unexpected error: " error))
                    (done)))))))

(deftest run-plan!-rejects-when-a-stage-throws-after-a-yield-test
  (async done
    (let [yields (atom 0)
          stages [(fn [acc] (assoc acc :started? true))
                  {:items (fn [_] [1 2])
                   :step (fn [acc item]
                           (if (= 2 item)
                             (throw (js/Error. "step failed"))
                             acc))}]]
      (-> (work-plan/run-plan! {} stages (immediate-run-opts yields))
          (.then (fn [_]
                   (is false "Expected run-plan! to reject")
                   (done)))
          (.catch (fn [error]
                    (is (= "step failed" (.-message error)))
                    (is (pos? @yields))
                    (done)))))))
