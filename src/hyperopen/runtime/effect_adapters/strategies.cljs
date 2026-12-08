(ns hyperopen.runtime.effect-adapters.strategies
  "Runtime adapter for the Strategies section (HO-SPEC-015 v0.3):
  `[:effects/strategies-io op params]`. Milestone 2 ops read and write
  sleeves and imported documents through the shared IndexedDB boundary.
  Nothing here builds, signs or sends an exchange action."
  (:require [nexus.registry :as nxr]
            [hyperopen.platform :as platform]
            [hyperopen.strategies.infrastructure.persistence :as persistence]))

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

(defn strategies-io
  "Effect `[:effects/strategies-io op params]`. Ops: :load-persisted {},
  :persist-sleeves {:sleeves {id sleeve}}, :persist-documents
  {:documents {[id version] document}}."
  [_ctx store op params]
  (case op
    :load-persisted (load-persisted! store)
    :persist-sleeves (persist-sleeves! store params)
    :persist-documents (persist-documents! store params)
    (js/Promise.resolve nil)))
