(ns hyperopen.portfolio.optimizer.actions.route
  "Route-entry effects for the /portfolio/optimize family. Navigation and the
  startup route refresh call this eagerly, before the optimizer code in the
  portfolio route module has loaded, so it stays a small namespace whose
  requires do not pull the optimizer workflow into the main bundle."
  (:require [hyperopen.portfolio.optimizer.actions.common :as action-common]
            [hyperopen.portfolio.optimizer.application.tear-sheet.model :as tear-sheet-model]
            [hyperopen.portfolio.optimizer.application.tear-sheet.sources :as tear-sheet-sources]
            [hyperopen.portfolio.routes :as portfolio-routes]))

(defn- asset-selector-market-fetch-effects
  [state]
  (if (= :full (get-in state [:asset-selector :phase]))
    []
    [[:effects/fetch-asset-selector-markets {:phase :full}]]))

(defn- history-discovery-effects
  [route]
  (if (contains? #{:optimize-new :optimize-scenario}
                 (:kind route))
    [[:effects/load-portfolio-optimizer-history-discovery]]
    []))

(defn load-portfolio-optimizer-route
  [state path]
  (let [route (portfolio-routes/parse-portfolio-route path)
        optimizer-route? (contains? #{:optimize-new :optimize-scenario}
                                    (:kind route))]
    (cond-> (into
             (case (:kind route)
               :optimize-new [[:effects/load-portfolio-optimizer-scenario-index]]
               :optimize-scenario [[:effects/load-portfolio-optimizer-scenario
                                    (:scenario-id route)]]
               [])
             (if optimizer-route?
               (into (history-discovery-effects route)
                     (into (asset-selector-market-fetch-effects state)
                           (action-common/vault-list-metadata-fetch-effects state)))
               []))
      optimizer-route?
      (conj [:effects/load-portfolio-optimizer-constraint-profiles]
            [:effects/load-portfolio-optimizer-view-library]
            [:effects/load-portfolio-optimizer-assumption-library])

      (= :optimize-scenario (:kind route))
      (into (tear-sheet-sources/benchmark-fetch-effects
             state
             (if (= :tear-sheet (:view route))
               (:compare (tear-sheet-model/options state))
               [(tear-sheet-sources/hlp-value)]))))))
