(ns hyperopen.schema.contracts.optimizer-pane-action-args
  (:require [cljs.spec.alpha :as s]))

(s/def ::table-width (s/nilable (s/and number? pos?)))
(s/def ::panes-patch
  (s/and (s/map-of #{:table-width} any?)
         (s/keys :opt-un [::table-width])))
(s/def ::panes-patch-args (s/tuple ::panes-patch))
(s/def ::menu-args (s/tuple (s/nilable #{:table})))
(s/def ::geometry-args
  (s/tuple (s/map-of #{:width :viewport-width}
                     (s/and number? (complement neg?)))))

(def optimizer-pane-action-args-spec-by-id
  {:actions/set-portfolio-optimizer-results-panes ::panes-patch-args
   :actions/set-portfolio-optimizer-results-pane-menu ::menu-args
   :actions/measure-portfolio-optimizer-results-panes ::geometry-args})
