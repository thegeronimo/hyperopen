(ns hyperopen.runtime.effect-adapters.strategies
  "Runtime adapter for the Strategies section (HO-SPEC-015 v0.3):
  `[:effects/strategies-io op params]`. Milestone 2 ops read and write
  sleeves and imported documents through the shared IndexedDB boundary.
  Nothing here builds, signs or sends an exchange action."
  (:require [nexus.registry :as nxr]
            [hyperopen.platform :as platform]
            [hyperopen.platform.locks :as locks]
            [hyperopen.strategies.infrastructure.journal :as journal]
            [hyperopen.strategies.infrastructure.persistence :as persistence]
            [hyperopen.strategies.infrastructure.reads :as reads]
            [hyperopen.strategies.infrastructure.replay :as replay]))

(defn- error-text [e]
  (cond (instance? js/Error e) (.-message e) (some? e) (str e) :else "unknown error"))

(defn- load-persisted! [store]
  (-> (persistence/load-all!)
      (.then (fn [loaded]
               (nxr/dispatch store nil [[:actions/strategies-apply-persisted loaded]])))
      (.catch (fn [e]
                (nxr/dispatch store nil [[:actions/strategies-apply-persisted-error (error-text e)]])))))

(defn- persist-sleeves! [store params]
  (-> (persistence/persist-sleeves! (:sleeves params) (platform/now-ms))
      (.catch (fn [e]
                (swap! store assoc-in [:strategies :ui :load-error]
                       (str "Could not save sleeves: " (error-text e)))))))

(defn- persist-documents! [store params]
  (-> (persistence/persist-documents! (:documents params) (platform/now-ms))
      (.catch (fn [e]
                (swap! store assoc-in [:strategies :ui :load-error]
                       (str "Could not save strategy documents: " (error-text e)))))))

(defn- read-step! [store params]
  (let [{:keys [sleeve-id step-id]} params]
    (locks/with-exclusive-lock!
      (str "strategies:" sleeve-id)
      (fn []
        (-> (reads/read-step! params)
            (.then (fn [result]
                     (nxr/dispatch store nil
                                   [[:actions/strategies-apply-read sleeve-id step-id
                                     (assoc result :cycle-start-ms (:cycle-start-ms params))]])))
            (.catch (fn [e]
                      (nxr/dispatch store nil
                                    [[:actions/strategies-read-failed sleeve-id step-id (error-text e)]]))))))))

(defn- commit-run! [store {:keys [run step-id]}]
  (-> (journal/commit-run! run step-id (platform/now-ms))
      (.then (fn [_]
               (nxr/dispatch store nil [[:actions/strategies-run-committed run]])))
      (.catch (fn [e]
                (nxr/dispatch store nil
                              [[:actions/strategies-commit-failed (:sleeve-id run) (error-text e)]])))))

(defn- commit-runs! [store {:keys [sleeve-id runs]}]
  (-> (journal/commit-runs! runs (platform/now-ms))
      (.then (fn [committed]
               (nxr/dispatch store nil [[:actions/strategies-runs-committed sleeve-id committed]])))
      (.catch (fn [e]
                (nxr/dispatch store nil
                              [[:actions/strategies-replay-failed sleeve-id (error-text e)]])))))

(defn- replay! [store params]
  (let [sleeve-id (:sleeve-id params)]
    (-> (replay/run-replay! store params)
        (.then (fn [result]
                 (nxr/dispatch store nil [[:actions/strategies-apply-replay sleeve-id result]])))
        (.catch (fn [e]
                  (nxr/dispatch store nil
                                [[:actions/strategies-replay-failed sleeve-id (error-text e)]]))))))

(defn strategies-io
  "Effect `[:effects/strategies-io op params]`. Ops: :load-persisted {},
  :persist-sleeves {:sleeves {id sleeve}}, :persist-documents
  {:documents {[id version] document}}, :read-step, :commit-run, :commit-runs,
  :replay (run journal and read/replay ops)."
  [_ctx store op params]
  (case op
    :load-persisted (load-persisted! store)
    :persist-sleeves (persist-sleeves! store params)
    :persist-documents (persist-documents! store params)
    :read-step (read-step! store params)
    :commit-run (commit-run! store params)
    :commit-runs (commit-runs! store params)
    :replay (replay! store params)
    (js/Promise.resolve nil)))
