(ns hyperopen.views.trade.vol-range.dock-shell
  "The eager part of the Vol ladders dock and the Vol Range order-form
  surfaces: state slices, the tab entry, and renderers that delegate to the
  lazily loaded :vol_range module (`hyperopen.vol-range-modules`), showing a
  loading line until it arrives. Nothing here may require Vol Range code that
  belongs in the module."
  (:require [hyperopen.trading.vol-range-draft :as vol-range-draft]
            [hyperopen.views.account-info.tab-registry :as tab-registry]
            [hyperopen.vol-range-modules :as vol-range-modules]))

(def tab-id :vol-ladders)

(defn view-state-with
  "The slice the trade account panel needs to build the tab: the execution
  root, the open repair review, the update in progress, the tracking
  campaigns and their closures, and the ticket's scope key from
  `current-scope-key` (only computed while a ladder exists), so the dock
  repaints when any of them changes."
  [state current-scope-key]
  (let [execution (get-in state [:vol-range :execution])]
    {:vol-range {:execution execution
                 :repair (get-in state [:vol-range :repair])
                 :replace (get-in state [:vol-range :replace])
                 :campaigns (get-in state [:vol-range :campaigns])
                 :campaign-closures (get-in state [:vol-range :campaign-closures])}
     :vol-range-dock {:current-scope-key (when (seq (:grids execution))
                                           (current-scope-key state))}}))

(defn view-state
  [state]
  (view-state-with state vol-range-modules/current-scope-key))

(def ^:private background-ops
  "Busy keys of background operations; they flip on every watcher tick and
  nothing in the ticket reads them."
  #{:sync :reconcile-open :resync})

(defn- order-form-execution [execution]
  (-> execution
      (select-keys [:enabled? :max-ladder-usdc :busy :last])
      (update :busy #(into {} (remove (fn [[k _]] (contains? background-ops (first k)))) %))
      (assoc :monitoring (some-> (:monitoring execution) (dissoc :last-tick-ms)))))

(defn- with-update-grid
  "The ladder under update, which the update dialog's Current column, the
  ticket banner and the review lineage read (and `replace-state/current?`
  requires)."
  [narrowed execution grid-id]
  (if-let [g (when grid-id (get-in execution [:grids grid-id]))]
    (assoc narrowed :grids {grid-id g})
    narrowed))

(defn order-form-slice
  "The order-form panel's `:vol-range` slice: everything under `:vol-range`
  (review, frozen context, ui, repair, replace) except the execution root,
  which is narrowed to what the review's Place button reads, so stream fills,
  ladder copies and watcher ticks never repaint the ticket. Monitoring keeps
  its status but not `:last-tick-ms`. While a ladder update is in progress,
  or a review is frozen with an update's lineage, that one ladder also
  passes through (its fills then repaint the ticket; other ladders' do not)."
  [state]
  (if-let [vol-range (:vol-range state)]
    {:vol-range (cond-> vol-range
                  (contains? vol-range :execution)
                  (update :execution
                          (fn [execution]
                            (with-update-grid (order-form-execution execution) execution
                              (or (get-in vol-range [:replace :grid-id])
                                  (get-in vol-range [:frozen-context :replace :predecessor :grid-id]))))))}
    {}))

(defn ticket-input-slice
  "The order-form panel's Volatility range inputs, only in Volatility range
  mode: the active coin's daily candles, open orders, fee quote, locale, and
  the account-context roots (:account-context, :router, :hyperevm) for
  subaccount and spectate state. Otherwise nil (legacy slice)."
  [state]
  (let [coin (:active-asset state)]
    (when (and coin
               (= :volatility-range (vol-range-draft/scale-mode (:order-form state))))
      {:candles {coin {:1d (get-in state [:candles coin :1d])}}
       :orders (select-keys (:orders state)
                            [:open-orders :open-orders-snapshot
                             :open-orders-snapshot-by-dex])
       :portfolio {:user-fees (get-in state [:portfolio :user-fees])}
       :perp-dex-fee-config-by-name (:perp-dex-fee-config-by-name state)
       :ui {:theme (get-in state [:ui :theme])
            :locale (get-in state [:ui :locale])}
       :account-context (:account-context state)
       :router (:router state)
       :hyperevm (:hyperevm state)})))

(defn tab-visible?
  [state]
  (or (true? (get-in state [:vol-range :execution :enabled?]))
      (boolean (seq (get-in state [:vol-range :execution :grids])))))

(defn extra-tab-with
  "The extra-tab entry with its body from `render-panel`, or nil when
  placement is off and no grid exists."
  [state render-panel]
  (when (tab-visible? state)
    {:id tab-id
     :label "Vol ladders"
     :content (render-panel state)}))

(defn with-tab-entry
  "Adds the extra-tab entry `tab` (after the base tabs) to account-info `opts`."
  [opts tab]
  (if tab
    (-> opts
        (update :extra-tabs (fnil conj []) tab)
        (assoc :tab-order (conj (vec tab-registry/available-tabs) tab-id)))
    opts))

(defn- loading-placeholder
  [data-role text]
  [:div {:class ["flex" "items-center" "gap-2" "p-3" "text-xs" "text-ho-text-muted"]
         :role "status"
         :data-role data-role}
   text])

(defn render-dock-panel
  "The Vol ladders tab body for `view-state`, or a loading line until the
  module arrives."
  [view-state]
  (if-let [f (vol-range-modules/export-fn :render-dock-panel)]
    (f view-state)
    (loading-placeholder "vol-ladder-dock-loading" "Loading Vol ladders…")))

(defn with-tab
  "Adds the Vol ladders tab to account-info `opts`; its body renders through
  the lazily loaded module."
  [opts state]
  (with-tab-entry opts (extra-tab-with state render-dock-panel)))

(defn render-ticket
  "The Vol Range ticket for `ticket`, or a loading line until the module
  arrives."
  [ticket banner]
  (if-let [f (vol-range-modules/export-fn :render-ticket)]
    (f ticket banner)
    (loading-placeholder "vol-range-ticket-loading" "Loading Volatility range…")))

(defn render-review-dialog
  [review]
  (when-let [f (vol-range-modules/export-fn :render-review-dialog)]
    (f review)))

(defn render-replace-dialog
  [update-dialog]
  (when-let [f (vol-range-modules/export-fn :render-replace-dialog)]
    (f update-dialog)))
