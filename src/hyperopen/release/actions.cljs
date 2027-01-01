(ns hyperopen.release.actions)

(defn- popover
  [open?]
  [:effects/save-many [[[:release :popover-open?] open?]
                       [[:release :copy-status] nil]]])

(defn close-release-popover
  [_state]
  [(popover false)
   [:effects/restore-dialog-focus]])

(defn toggle-release-popover
  [state]
  (if (true? (get-in state [:release :popover-open?]))
    (close-release-popover state)
    [(popover true)
     [:effects/check-release]]))

(defn handle-release-popover-keydown
  [state key]
  (if (= "Escape" key)
    (close-release-popover state)
    []))

(defn copy-build-info
  [_state text]
  [[:effects/copy-build-info text]])

(defn refresh-to-latest-release
  [_state]
  [[:effects/reload-page]])
