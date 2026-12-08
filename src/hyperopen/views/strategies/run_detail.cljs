(ns hyperopen.views.strategies.run-detail
  "A single run's page: header, result decomposition, one row per order and
  the provenance of both snapshots."
  (:require [hyperopen.views.strategies.shared :as shared]))

(defn- result-summary
  [{:keys [net-bps gross-bps cost-bps result-usd]}]
  [:div {:class ["flex" "flex-wrap" "gap-4" "text-sm" "text-ho-text" "num"]
         :data-role "strategies-run-detail-result"}
   [:span (str "Net " (shared/format-bps net-bps) " bps")]
   [:span (str "Gross " (shared/format-bps gross-bps) " bps")]
   [:span (str "Cost " (shared/format-bps cost-bps) " bps")]
   [:span (str "Result " (shared/format-signed-usd result-usd))]])

(defn- header-block
  [{:keys [strategy-name cycle-id provenance-label state result back-href]}]
  [:div {:class ["space-y-2"]}
   [:div {:class ["flex" "flex-wrap" "items-center" "gap-2"]}
    [:h1 {:class ["text-xl" "text-ho-text"] :data-role "strategies-run-detail-title"} (or strategy-name "Run")]
    [:span {:class ["text-xs" "text-ho-text-secondary" "num"] :data-role "strategies-run-detail-cycle"} (or cycle-id "")]
    (shared/chip {:label provenance-label :tone :neutral :data-role "strategies-run-detail-provenance"})
    (shared/run-state-chip state "strategies-run-detail-state")
    (if back-href
      [:div {:class ["ml-auto"]}
       (shared/button {:label "Back to This weekend"
                       :data-role "strategies-run-detail-back"
                       :action [[:actions/navigate back-href]]})]
      [:span {:class ["hidden"]}])]
   (if result (result-summary result) [:div {:class ["hidden"]}])])

(defn- decomposition-row
  [{:keys [key label usd]}]
  [:tr {:class ["border-t" "border-ho-surface"] :replicant/key (name key) :data-role "strategies-run-decomposition-row"}
   [:td {:class ["px-3" "py-2" "text-left"]} label]
   [:td {:class ["px-3" "py-2" "text-right" "num"]} (shared/format-signed-usd usd)]])

(defn- decomposition-table
  [rows]
  [:section {:class ["space-y-2"]}
   (shared/section-header "Result decomposition")
   [:div {:class ["overflow-x-auto" "rounded-lg" "border" "border-ho-surface" "bg-ho-bg"]}
    (into [:table {:class ["w-full" "text-sm" "text-ho-text"] :data-role "strategies-run-decomposition"}]
          (map decomposition-row)
          rows)]])

(def ^:private order-columns
  ["Market" "Kind" "Side" "Size" "Limit px" "Filled" "Avg px" "Slippage (bps)" "Fee"
   "Fill time" "Oracle session" "Unfilled" "Status"])

(defn- cell
  [content & [extra]]
  [:td {:class (into ["px-3" "py-2" "text-right" "num"] extra)} content])

(defn- order-row
  [{:keys [cloid ticker kind side size limit-px filled avg-px cost-bps fee fill-clock
           oracle-session unfilled status error]}]
  [:tr {:class ["border-t" "border-ho-surface"]
        :replicant/key (str cloid)
        :data-role "strategies-run-order-row"}
   [:td {:class ["px-3" "py-2" "text-left"]} ticker]
   [:td {:class ["px-3" "py-2" "text-left"]} kind]
   [:td {:class ["px-3" "py-2" "text-left"]} (if side (name side) "-")]
   (cell (shared/format-size size))
   (cell (shared/format-mid limit-px))
   (cell (shared/format-size filled))
   (cell (shared/format-mid avg-px))
   (cell (shared/format-bps cost-bps))
   (cell (shared/format-usd-cents fee))
   [:td {:class ["px-3" "py-2" "text-left" "text-xs"]} (or fill-clock "-")]
   [:td {:class ["px-3" "py-2" "text-left" "text-xs"]} (or oracle-session "-")]
   (cell (shared/format-size unfilled))
   [:td {:class ["px-3" "py-2" "text-left" "text-xs"]}
    (if error (str status ": " error) status)]])

(defn- orders-table
  [rows]
  [:section {:class ["space-y-2"]}
   (shared/section-header "Orders")
   [:div {:class ["overflow-x-auto" "rounded-lg" "border" "border-ho-surface" "bg-ho-bg"]}
    [:table {:class ["w-full" "min-w-[1100px]" "text-sm" "text-ho-text"] :data-role "strategies-run-orders"}
     [:thead
      (into [:tr {:class ["text-xs" "uppercase" "tracking-[0.08em]" "text-ho-text-secondary"]}]
            (map-indexed (fn [i label]
                           [:th {:class ["px-3" "py-2" (if (< i 3) "text-left" "text-right")]
                                 :scope "col"
                                 :replicant/key label}
                            label]))
            order-columns)]
     (into [:tbody]
           (if (seq rows)
             (map order-row rows)
             [[:tr {:replicant/key "none"}
               [:td {:class ["px-3" "py-6" "text-center" "text-sm" "text-ho-text-secondary"]
                     :colspan (count order-columns)}
                "No orders in this run"]]]))]]])

(defn- snapshot-row
  [{:keys [step-id label provenance zone-clock local-clock]}]
  [:li {:class ["flex" "flex-wrap" "gap-x-3" "text-xs" "text-ho-text-secondary"]
        :replicant/key (name step-id)}
   [:span {:class ["text-ho-text"]} label]
   [:span provenance]
   [:span {:class ["num"]} (or zone-clock "")]
   [:span {:class ["num"]} (or local-clock "")]])

(defn- snapshots-list
  [rows]
  [:section {:class ["space-y-2"]}
   (shared/section-header "Snapshots")
   (into [:ul {:class ["space-y-1" "rounded-lg" "border" "border-ho-surface" "bg-ho-bg" "p-3"]
               :data-role "strategies-run-snapshots"}]
         (if (seq rows)
           (map snapshot-row rows)
           [[:li {:class ["text-xs" "text-ho-text-secondary"] :replicant/key "none"} "No snapshots recorded"]]))])

(defn run-not-found-view
  []
  [:div {:class ["mx-auto" "w-full" "max-w-[1100px]" "p-4"] :data-role "strategies-run-detail-missing"}
   (shared/banner {:tone :info :data-role "strategies-run-detail-missing-note" :text "This run is not held in this browser."})])

(defn run-detail-view
  [model]
  (if model
    [:div {:class ["mx-auto" "w-full" "max-w-[1400px]" "space-y-4" "p-4"] :data-role "strategies-run-detail"}
     (header-block model)
     (decomposition-table (:decomposition model))
     (orders-table (:orders model))
     (snapshots-list (:snapshots model))]
    (run-not-found-view)))
