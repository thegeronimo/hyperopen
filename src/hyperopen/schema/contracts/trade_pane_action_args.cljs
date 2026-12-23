(ns hyperopen.schema.contracts.trade-pane-action-args
  (:require [cljs.spec.alpha :as s]
            [hyperopen.schema.contracts.common :as common]))

(s/def ::share (s/and number? #(< 0 % 1)))
(s/def ::book-width (s/nilable (s/and number? pos?)))
(s/def ::account-share (s/nilable ::share))
(s/def ::account-hidden? boolean?)
(s/def ::volume-share (s/nilable ::share))
(s/def ::panes-patch
  (s/and (s/map-of #{:book-width :account-share :account-hidden? :volume-share} any?)
         (s/keys :opt-un [::book-width ::account-share ::account-hidden? ::volume-share])))
(s/def ::panes-patch-args (s/tuple ::panes-patch))

(s/def ::line-args (s/tuple #{:book :account}))
(s/def ::preview-args
  (s/tuple (s/nilable (s/map-of #{:trades-beside-book? :account-hidden?} boolean?))))

(s/def ::geometry
  (s/map-of #{:width :height :viewport-width :viewport-height :text-scale}
            (s/and number? (complement neg?))))
(s/def ::geometry-args (s/tuple ::geometry))

(def trade-pane-action-args-spec-by-id
  {:actions/set-trade-panes ::panes-patch-args
   :actions/reset-trade-panes ::common/no-args
   :actions/toggle-trade-account-panel ::common/no-args
   :actions/show-trade-account-panel ::common/no-args
   :actions/open-trade-pane-menu ::line-args
   :actions/close-trade-pane-menu ::common/no-args
   :actions/preview-trade-panes ::preview-args
   :actions/measure-trade-panes ::geometry-args})
