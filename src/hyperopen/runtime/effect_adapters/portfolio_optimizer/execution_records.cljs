(ns hyperopen.runtime.effect-adapters.portfolio-optimizer.execution-records
  "Adds finished runs to the saved scenario that they belong to. Each save reads the
  record, adds one run and writes it back, so the saves of a store follow one another."
  (:require [hyperopen.portfolio.optimizer.application.execution-workflow :as execution-workflow]))

(defonce ^:private last-save-by-store (js/WeakMap.))

(defn- apply-persistence-result!
  [store result]
  (reset! store (:state result))
  result)

(declare interpret-ledger-persistence-result!)

(defn- fail-ledger-persistence!
  [store ledger err]
  (apply-persistence-result!
   store
   (execution-workflow/fail-ledger-persistence
    {:state @store
     :error err}))
  (js/Promise.resolve ledger))

(defn- advance-command-result
  [result]
  (update result :commands #(vec (rest %))))

(defn- merge-result-context
  [operation result]
  (merge operation
         (select-keys result [:scenario-record :scenario-index])))

(defn- interpret-ledger-persistence-command!
  [env store ledger operation result command]
  (let [{:keys [load-scenario!
                load-scenario-index!
                save-scenario!
                save-scenario-index!]} env]
    (case (:command/type command)
      :optimizer.workflow/load-scenario
      (-> (load-scenario! (:scenario-id command))
          (.then (fn [scenario-record]
                   (let [result* (execution-workflow/continue-ledger-persistence-after-record
                                  {:state @store
                                   :address (:address operation)
                                   :ledger ledger
                                   :scenario-record scenario-record})]
                     (interpret-ledger-persistence-result!
                      env
                      store
                      ledger
                      (merge-result-context operation result*)
                      result*))))
          (.catch (fn [err]
                    (fail-ledger-persistence! store ledger err))))

      :optimizer.workflow/load-scenario-index
      (-> (load-scenario-index! (:address command))
          (.then (fn [loaded-index]
                   (let [result* (execution-workflow/continue-ledger-persistence-after-index
                                  {:state @store
                                   :address (:address operation)
                                   :ledger ledger
                                   :scenario-record (:scenario-record operation)
                                   :loaded-index loaded-index})]
                     (interpret-ledger-persistence-result!
                      env
                      store
                      ledger
                      (merge-result-context operation result*)
                      result*))))
          (.catch (fn [err]
                    (fail-ledger-persistence! store ledger err))))

      :optimizer.workflow/save-scenario
      (-> (save-scenario! (:scenario-id command)
                          (:scenario-record command))
          (.then (fn [_]
                   (interpret-ledger-persistence-result!
                    env
                    store
                    ledger
                    operation
                    (advance-command-result result))))
          (.catch (fn [err]
                    (fail-ledger-persistence! store ledger err))))

      :optimizer.workflow/save-scenario-index
      (let [operation* (assoc operation
                              :scenario-index (:scenario-index command))]
        (-> (save-scenario-index! (:address command)
                                  (:scenario-index command))
            (.then (fn [_]
                     (interpret-ledger-persistence-result!
                      env
                      store
                      ledger
                      operation*
                      (execution-workflow/complete-ledger-persistence
                       {:state @store
                        :scenario-index (:scenario-index operation*)
                        :scenario-record (:scenario-record operation*)}))))
            (.catch (fn [err]
                      (fail-ledger-persistence! store ledger err)))))

      (js/Promise.resolve ledger))))

(defn- interpret-ledger-persistence-result!
  [env store ledger operation result]
  (let [result* (apply-persistence-result! store result)]
    (if-let [command (first (:commands result*))]
      (interpret-ledger-persistence-command! env
                                             store
                                             ledger
                                             operation
                                             result*
                                             command)
      (js/Promise.resolve ledger))))

(defn- persist-execution-ledger!
  [env store address ledger]
  (interpret-ledger-persistence-result!
   env
   store
   ledger
   {:address address}
   (execution-workflow/begin-ledger-persistence
    {:state @store
     :address address
     :ledger ledger})))

(defn saved!
  "Promise that settles once every run handed to `save!` for `store` so far has been
  saved, or could not be."
  [store]
  (or (.get last-save-by-store store)
      (js/Promise.resolve nil)))

(defn save!
  "Saves the run in `ledger` behind the earlier ones, whose saves may take as long as the
  browser's database lets them."
  [env store address ledger]
  (.set last-save-by-store
        store
        (-> (saved! store)
            (.then #(persist-execution-ledger! env store address ledger))
            (.catch #(fail-ledger-persistence! store ledger %))))
  nil)
