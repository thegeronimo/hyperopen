(ns hyperopen.runtime.action-adapters.portfolio-optimizer
  "Portfolio optimizer action adapters. Kept out of `hyperopen.runtime.action-adapters`
  so the eager runtime does not require the optimizer action tree, which ships in the
  lazily loaded portfolio route module."
  (:require [hyperopen.portfolio.optimizer.actions :as portfolio-optimizer-actions]
            [hyperopen.portfolio.optimizer.frontier-actions :as portfolio-optimizer-frontier-actions]))

(def run-portfolio-optimizer-action
  portfolio-optimizer-actions/run-portfolio-optimizer)

(def set-portfolio-optimizer-objective-kind-action
  portfolio-optimizer-actions/set-portfolio-optimizer-objective-kind)

(def set-portfolio-optimizer-return-model-kind-action
  portfolio-optimizer-actions/set-portfolio-optimizer-return-model-kind)

(def set-portfolio-optimizer-risk-model-kind-action
  portfolio-optimizer-actions/set-portfolio-optimizer-risk-model-kind)

(def set-portfolio-optimizer-constraint-action
  portfolio-optimizer-actions/set-portfolio-optimizer-constraint)

(def set-portfolio-optimizer-objective-parameter-action
  portfolio-optimizer-actions/set-portfolio-optimizer-objective-parameter)

(def set-portfolio-optimizer-objective-parameter-percent-action
  portfolio-optimizer-actions/set-portfolio-optimizer-objective-parameter-percent)

(def set-portfolio-optimizer-target-sigma-draft-action
  portfolio-optimizer-actions/set-portfolio-optimizer-target-sigma-draft)

(def set-portfolio-optimizer-objective-menu-target-sigma-action
  portfolio-optimizer-actions/set-portfolio-optimizer-objective-menu-target-sigma)

(def reset-portfolio-optimizer-target-sigma-draft-action
  portfolio-optimizer-actions/reset-portfolio-optimizer-target-sigma-draft)

(def rerun-portfolio-optimizer-at-target-sigma-action
  portfolio-optimizer-actions/rerun-portfolio-optimizer-at-target-sigma)

(def set-portfolio-optimizer-execution-assumption-action
  portfolio-optimizer-actions/set-portfolio-optimizer-execution-assumption)

(def set-portfolio-optimizer-instrument-filter-action
  portfolio-optimizer-actions/set-portfolio-optimizer-instrument-filter)

(def set-portfolio-optimizer-asset-override-action
  portfolio-optimizer-actions/set-portfolio-optimizer-asset-override)

(def set-portfolio-optimizer-universe-search-query-action
  portfolio-optimizer-actions/set-portfolio-optimizer-universe-search-query)

(def set-portfolio-optimizer-draft-add-asset-open-action
  portfolio-optimizer-actions/set-portfolio-optimizer-draft-add-asset-open)

(def handle-portfolio-optimizer-universe-search-keydown-action
  portfolio-optimizer-actions/handle-portfolio-optimizer-universe-search-keydown)

(def handle-portfolio-optimizer-draft-add-asset-keydown-action
  portfolio-optimizer-actions/handle-portfolio-optimizer-draft-add-asset-keydown)

(def set-portfolio-optimizer-frontier-overlay-mode-action
  portfolio-optimizer-frontier-actions/set-portfolio-optimizer-frontier-overlay-mode)

(def set-portfolio-optimizer-constrain-frontier-action
  portfolio-optimizer-frontier-actions/set-portfolio-optimizer-constrain-frontier)

(def add-portfolio-optimizer-universe-instrument-action
  portfolio-optimizer-actions/add-portfolio-optimizer-universe-instrument)

(def add-portfolio-optimizer-universe-instrument-and-run-action
  portfolio-optimizer-actions/add-portfolio-optimizer-universe-instrument-and-run)

(def toggle-portfolio-optimizer-universe-instrument-exclusion-and-run-action
  portfolio-optimizer-actions/toggle-portfolio-optimizer-universe-instrument-exclusion-and-run)

(def remove-portfolio-optimizer-universe-instrument-action
  portfolio-optimizer-actions/remove-portfolio-optimizer-universe-instrument)

(def set-portfolio-optimizer-universe-from-current-action
  portfolio-optimizer-actions/set-portfolio-optimizer-universe-from-current)

(def load-portfolio-optimizer-history-from-draft-action
  portfolio-optimizer-actions/load-portfolio-optimizer-history-from-draft)

(def save-portfolio-optimizer-scenario-from-current-action
  portfolio-optimizer-actions/save-portfolio-optimizer-scenario-from-current)

(def open-portfolio-optimizer-scenario-save-modal-action
  portfolio-optimizer-actions/open-portfolio-optimizer-scenario-save-modal)

(def close-portfolio-optimizer-scenario-save-modal-action
  portfolio-optimizer-actions/close-portfolio-optimizer-scenario-save-modal)

(def set-portfolio-optimizer-scenario-save-name-action
  portfolio-optimizer-actions/set-portfolio-optimizer-scenario-save-name)

(def confirm-portfolio-optimizer-scenario-save-action
  portfolio-optimizer-actions/confirm-portfolio-optimizer-scenario-save)

(def load-portfolio-optimizer-route-action
  portfolio-optimizer-actions/load-portfolio-optimizer-route)

(def archive-portfolio-optimizer-scenario-action
  portfolio-optimizer-actions/archive-portfolio-optimizer-scenario)

(def duplicate-portfolio-optimizer-scenario-action
  portfolio-optimizer-actions/duplicate-portfolio-optimizer-scenario)

(def open-portfolio-optimizer-execution-action
  portfolio-optimizer-actions/open-portfolio-optimizer-execution)

(def set-portfolio-optimizer-execution-phase-action
  portfolio-optimizer-actions/set-portfolio-optimizer-execution-phase)

(def set-portfolio-optimizer-execution-default-order-type-action
  portfolio-optimizer-actions/set-portfolio-optimizer-execution-default-order-type)

(def set-portfolio-optimizer-execution-row-order-type-action
  portfolio-optimizer-actions/set-portfolio-optimizer-execution-row-order-type)

(def toggle-portfolio-optimizer-execution-row-action
  portfolio-optimizer-actions/toggle-portfolio-optimizer-execution-row)

(def set-portfolio-optimizer-execution-row-param-action
  portfolio-optimizer-actions/set-portfolio-optimizer-execution-row-param)

(def confirm-portfolio-optimizer-execution-action
  portfolio-optimizer-actions/confirm-portfolio-optimizer-execution)

(def refresh-portfolio-optimizer-tracking-action
  portfolio-optimizer-actions/refresh-portfolio-optimizer-tracking)

(def enable-portfolio-optimizer-manual-tracking-action
  portfolio-optimizer-actions/enable-portfolio-optimizer-manual-tracking)

(def auto-recompute-stale-portfolio-optimizer-scenario-action
  portfolio-optimizer-actions/auto-recompute-stale-portfolio-optimizer-scenario)

(def run-portfolio-optimizer-from-draft-action
  portfolio-optimizer-actions/run-portfolio-optimizer-from-draft)
