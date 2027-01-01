(ns hyperopen.schema.runtime-registration.release)

(def effect-binding-rows
  [[:effects/check-release :check-release]
   [:effects/copy-build-info :copy-build-info]
   [:effects/reload-page :reload-page]])

(def action-binding-rows
  [[:actions/toggle-release-popover :toggle-release-popover]
   [:actions/close-release-popover :close-release-popover]
   [:actions/handle-release-popover-keydown :handle-release-popover-keydown]
   [:actions/copy-build-info :copy-build-info]
   [:actions/refresh-to-latest-release :refresh-to-latest-release]])
