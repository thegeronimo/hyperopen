(ns hyperopen.portfolio.route-runtime-module
  (:require [hyperopen.portfolio.optimizer.infrastructure.deferred-watchers :as deferred-watchers]
            [hyperopen.portfolio.optimizer.infrastructure.draft-autosave :as draft-autosave]
            [hyperopen.portfolio.optimizer.infrastructure.working-order-refresh :as working-order-refresh]
            [hyperopen.portfolio.optimizer.runtime-catalog :as optimizer-runtime-catalog]))

(def ^:private eager-action-keys
  #{:load-portfolio-optimizer-route
    :restore-or-preseed-portfolio-optimizer-draft})

(defn ^:export action-deps
  []
  {:portfolio-optimizer
   (apply dissoc
          (:portfolio-optimizer
           (optimizer-runtime-catalog/action-deps))
          eager-action-keys)})

(defn ^:export effect-deps
  [runtime]
  (optimizer-runtime-catalog/effect-deps runtime))

(def module-installers
  "The optimizer store watchers this module carries, by the key the eager
  bootstrap installer records them under."
  {:working-order-refresh working-order-refresh/install-working-order-refresh!
   :optimizer-draft-watchers draft-autosave/install-optimizer-draft-watchers!})

(goog/exportSymbol "hyperopen.portfolio.route_runtime_module.action_deps" action-deps)
(goog/exportSymbol "hyperopen.portfolio.route_runtime_module.effect_deps" effect-deps)

(deferred-watchers/register-module-installers! module-installers)
