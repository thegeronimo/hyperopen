(ns hyperopen.trade.layout-actions
  (:require [clojure.string :as str]
            [hyperopen.trade.pane-layout :as pane-layout]))

(def default-mobile-surface
  :chart)

(def market-mobile-surfaces
  #{:chart :orderbook :trades})

(def ^:private mobile-surface-options
  (into market-mobile-surfaces
        #{:ticket :account}))

(defn normalize-trade-mobile-surface
  [value]
  (let [token (cond
                (keyword? value) value
                (string? value) (some-> value str/trim str/lower-case keyword)
                :else nil)]
    (if (contains? mobile-surface-options token)
      token
      default-mobile-surface)))

(defn select-trade-mobile-surface
  [_state surface]
  [[:effects/save [:trade-ui :mobile-surface]
    (normalize-trade-mobile-surface surface)]])

(defn toggle-market-info-panel
  [state]
  [[:effects/save [:trade-ui :market-info-open?]
    (not (true? (get-in state [:trade-ui :market-info-open?])))]])

(defn close-market-info-panel
  [_state]
  [[:effects/save [:trade-ui :market-info-open?] false]])

(defn toggle-trade-mobile-asset-details
  [state]
  [[:effects/save [:trade-ui :mobile-asset-details-open?]
    (not (true? (get-in state [:trade-ui :mobile-asset-details-open?])))]])

(defn- save-trade-panes
  [panes]
  [[:effects/save-many [[[:trade-ui :panes] panes]
                        [[:trade-ui :pane-menu] nil]
                        [[:trade-ui :pane-preview] nil]]]
   [:effects/local-storage-set-json pane-layout/storage-key panes]])

(defn set-trade-panes
  "Save the sizes in `patch` on this device; a nil one goes back to its
  default, and sizes the patch leaves out stay as they were."
  [state patch]
  (save-trade-panes
   (pane-layout/normalize (merge (get-in state [:trade-ui :panes]) patch))))

(defn reset-trade-panes
  [_state]
  (save-trade-panes {}))

(defn toggle-trade-account-panel
  [state]
  (set-trade-panes state {:account-hidden?
                          (not (true? (get-in state [:trade-ui :panes :account-hidden?])))}))

(defn show-trade-account-panel
  "Bring the account panel back if only its tabs are on screen."
  [{:keys [trade-ui] :as state}]
  (if (pane-layout/account-hidden? (:pane-geometry trade-ui) (:panes trade-ui))
    (set-trade-panes state {:account-hidden? false})
    []))

(defn open-trade-pane-menu
  [_state line]
  [[:effects/save [:trade-ui :pane-menu] line]])

(defn close-trade-pane-menu
  [_state]
  [[:effects/save [:trade-ui :pane-menu] nil]])

(defn preview-trade-panes
  "Show the panes in the forms of `pane-layout/modes` while a line is dragged,
  before any size is saved; nil goes back to the saved ones."
  [_state modes]
  [[:effects/save [:trade-ui :pane-preview] modes]])

(defn measure-trade-panes
  "Keep the page's measured size. A menu left open from before closes."
  [{:keys [trade-ui]} geometry]
  (cond-> []
    (and (pane-layout/measured? geometry)
         (not= geometry (:pane-geometry trade-ui)))
    (conj [:effects/save [:trade-ui :pane-geometry] geometry])

    (:pane-menu trade-ui)
    (conj [:effects/save [:trade-ui :pane-menu] nil])))
