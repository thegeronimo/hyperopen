(ns hyperopen.views.vol-range-module
  "Lazy-module entry for the Vol Range views and projections (the :vol_range
  shadow module, with `hyperopen.runtime.vol-range-module`). Loaded on demand
  through hyperopen.vol-range-modules; nothing in here may be required from
  :main."
  (:require [hyperopen.vol-range.application.dock-model :as dock-model]
            [hyperopen.vol-range.application.draft-scope :as draft-scope]
            [hyperopen.vol-range.application.projections :as vol-range-projections]
            [hyperopen.vol-range.application.replace-model :as replace-model]
            [hyperopen.views.trade.vol-range.dock :as vol-dock]
            [hyperopen.views.trade.vol-range.replace-dialog :as replace-dialog]
            [hyperopen.views.trade.vol-range.review :as review]
            [hyperopen.views.trade.vol-range.ticket :as ticket]))

(defn ^:export order-form-ui
  "Vol Range inputs read at the order-form view boundary: eligibility for the
  mode control, the review model while the review dialog is open (with its
  commit control and, for a replacement, its lineage section), and while a
  ladder update is in progress the ticket banner and the update dialog (whose
  Proposed column is the ticket's live plan)."
  [state vm now-ms]
  (when (= :scale (:type vm))
    (let [update? (and (some? (get-in state [:vol-range :replace]))
                       (vol-range-projections/ticket-visible? state))]
      (cond-> {:vol-range-eligibility (vol-range-projections/eligibility-for-state state now-ms)}
        (get-in vm [:vol-range :ui :review-open?])
        (assoc :vol-range-review (assoc (vol-range-projections/review-model state now-ms)
                                        :commit (dock-model/review-commit state)
                                        :replacement (replace-model/review-replacement state)))

        update?
        (assoc :vol-range-replace-banner (replace-model/banner-model state))

        (and update? (get-in state [:vol-range :replace :dialog-open?]))
        (assoc :vol-range-replace (replace-model/replace-dialog-model
                                   state (vol-range-projections/plan-for-state state now-ms)))))))

(defn ^:export ticket-model
  [state now-ms]
  (vol-range-projections/ticket-model state now-ms))

(defn ^:export stable-chart-model
  [state now-ms]
  (vol-range-projections/stable-chart-model state now-ms))

(defn ^:export current-scope-key
  [state]
  (draft-scope/current-scope-key state))

(defn ^:export render-ticket
  [ticket-model* banner]
  (ticket/vol-range-ticket ticket-model* banner))

(defn ^:export render-review-dialog
  [review-model]
  (review/review-dialog review-model))

(defn ^:export render-replace-dialog
  [update-dialog]
  (replace-dialog/replace-dialog update-dialog))

(defn ^:export render-dock-panel
  [view-state]
  (vol-dock/dock-panel (dock-model/dock view-state)))

(goog/exportSymbol "hyperopen.views.vol_range_module.order_form_ui" order-form-ui)
(goog/exportSymbol "hyperopen.views.vol_range_module.ticket_model" ticket-model)
(goog/exportSymbol "hyperopen.views.vol_range_module.stable_chart_model" stable-chart-model)
(goog/exportSymbol "hyperopen.views.vol_range_module.current_scope_key" current-scope-key)
(goog/exportSymbol "hyperopen.views.vol_range_module.render_ticket" render-ticket)
(goog/exportSymbol "hyperopen.views.vol_range_module.render_review_dialog" render-review-dialog)
(goog/exportSymbol "hyperopen.views.vol_range_module.render_replace_dialog" render-replace-dialog)
(goog/exportSymbol "hyperopen.views.vol_range_module.render_dock_panel" render-dock-panel)
