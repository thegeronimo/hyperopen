(ns hyperopen.views.account-info.tabs.trade-history
  (:require [clojure.string :as str]
            [hyperopen.views.account-info.history-pagination :as history-pagination]
            [hyperopen.views.account-info.mobile-cards :as mobile-cards]
            [hyperopen.views.account-info.projections :as projections]
            [hyperopen.views.account-info.shared :as shared]
            [hyperopen.views.account-info.table :as table]
            [hyperopen.views.account-info.tabs.trade-history.pnl-share :as pnl-share]
            [hyperopen.views.account-info.tabs.trade-history.shared :as trade-shared]
            [hyperopen.utils.formatting :as fmt]))

(def trade-history-direction-filter-key trade-shared/trade-history-direction-filter-key)
(def trade-history-sort-state trade-shared/trade-history-sort-state)

(defn- empty-state [message]
  [:div.flex.flex-col.items-center.justify-center.py-12.text-base-content
   [:div.text-lg.font-medium message]
   [:div {:class ["mt-2" "text-sm" "text-trading-text-secondary"]} "No data available"]])

(def ^:private trade-history-explorer-tx-base-url
  "https://app.hyperliquid.xyz/explorer/tx/")

(def ^:private trade-history-tx-hash-pattern
  #"^0x[0-9a-fA-F]{64}$")

(defn- trade-history-tx-hash [row]
  (shared/non-blank-text (or (:hash row)
                              (:txHash row)
                              (:tx-hash row))))

(defn- valid-trade-history-tx-hash? [hash-value]
  (boolean (and hash-value
                (re-matches trade-history-tx-hash-pattern hash-value))))

(defn- trade-history-explorer-tx-url [row]
  (let [hash-value (trade-history-tx-hash row)]
    (when (valid-trade-history-tx-hash? hash-value)
      (str trade-history-explorer-tx-base-url hash-value))))

(defn- trade-history-time-node [row]
  (let [formatted-time (shared/format-open-orders-time (trade-shared/trade-history-time-ms row))]
    (if-let [explorer-url (trade-history-explorer-tx-url row)]
      [:a {:href explorer-url
           :target "_blank"
           :rel "noopener noreferrer"
           :class ["inline-flex"
                   "min-h-6"
                   "items-center"
                   "gap-0.5"
                   "whitespace-nowrap"
                   "rounded"
                   "text-trading-green"
                   "hover:text-trading-green/80"
                   "focus-visible:outline-none"
                   "focus-visible:ring-2"
                   "focus-visible:ring-trading-green/70"
                   "focus-visible:ring-offset-1"
                   "focus-visible:ring-offset-base-100"]}
       [:span formatted-time]
       (shared/external-link-icon ["h-3" "w-3" "shrink-0"] {:stroke-width 2})]
      formatted-time)))

(defn- format-usdc-amount [value]
  (if-let [num (shared/parse-optional-num value)]
    (str (or (fmt/format-fixed-number num 2)
             "0.00")
         " USDC")
    "--"))

(defn- counterparty-liquidation-tooltip-content [{:keys [summary]}]
  [:div {:class ["flex" "flex-col" "gap-1"]}
   [:span {:class ["font-semibold" "text-ho-warn"]} "Filled against a liquidation"]
   [:span summary]])

(def ^:private tooltip-below-row-count 3)

(defn- trade-history-direction-tooltip [direction-label leading tooltip-content tooltip-below?]
  [:div {:class ["group" "relative" "inline-flex" "min-h-6" "items-center" "gap-1.5"]}
   leading
   [:span {:class ["cursor-help"
                   "rounded"
                   "underline"
                   "decoration-dotted"
                   "underline-offset-2"
                   "focus-visible:outline-none"
                   "focus-visible:ring-2"
                   "focus-visible:ring-trading-green/70"
                   "focus-visible:ring-offset-1"
                   "focus-visible:ring-offset-base-100"]
           :tabindex 0}
    direction-label]
   [:div {:class ["pointer-events-none"
                  "absolute"
                  "left-0"
                  (if tooltip-below? "top-full" "bottom-full")
                  "z-50"
                  (if tooltip-below? "mt-2" "mb-2")
                  "opacity-0"
                  "transition-opacity"
                  "duration-200"
                  "group-hover:opacity-100"
                  "group-focus-within:opacity-100"]}
    [:div {:class ["relative"
                   "w-[520px]"
                   "max-w-[calc(100vw-2rem)]"
                   "min-w-[380px]"
                   "rounded-md"
                   "bg-gray-800"
                   "px-3"
                   "py-1.5"
                   "text-xs"
                   "leading-tight"
                   "text-gray-100"
                   "spectate-lg"
                   "whitespace-normal"]}
     tooltip-content
     [:div {:class ["absolute"
                    (if tooltip-below? "bottom-full" "top-full")
                    "left-3"
                    "h-0"
                    "w-0"
                    "border-4"
                    "border-transparent"
                    (if tooltip-below? "border-b-gray-800" "border-t-gray-800")]}]]]])

(defn- trade-history-direction-node [row {:keys [account-address tooltip-below?]}]
  (let [direction-label (trade-shared/trade-history-direction-label row account-address)
        direction-class (trade-shared/trade-history-action-class row direction-label)
        counterparty-liquidation (trade-shared/trade-history-counterparty-liquidation row account-address)]
    [:div {:class ["text-left" direction-class]}
     (cond
       counterparty-liquidation
       (trade-history-direction-tooltip
        direction-label
        [:span {:class ["inline-block" "h-2" "w-2" "shrink-0" "rounded-full" "bg-ho-warn"]
                :data-role "trade-history-liquidation-fill-pip"
                :aria-hidden true}]
        (counterparty-liquidation-tooltip-content counterparty-liquidation)
        tooltip-below?)

       (trade-shared/trade-history-price-improved? row direction-label)
       (trade-history-direction-tooltip
        direction-label
        nil
        trade-shared/trade-history-price-improved-tooltip-text
        tooltip-below?)

       :else
       direction-label)]))

(defn- trade-history-coin-node [row market-by-key]
  (let [{:keys [base-label prefix-label]} (shared/resolve-coin-display (trade-shared/trade-history-coin row)
                                                                        market-by-key)
        direction-label (trade-shared/trade-history-direction-label row)
        direction-class (trade-shared/trade-history-action-class row direction-label)]
    (shared/coin-select-control
     (trade-shared/trade-history-coin row)
     [:span {:class ["flex" "items-center" "gap-1.5" "min-w-0"]}
      [:span {:class (cond-> ["whitespace-nowrap"]
                       direction-class
                       (conj direction-class))}
       base-label]
      (when prefix-label
        [:span {:class shared/position-chip-classes} prefix-label])]
     {:extra-classes ["w-full" "justify-start" "text-left"]})))

(def ^:private trade-history-grid-template-class
  "grid-cols-[minmax(180px,1.45fr)_minmax(90px,1.05fr)_minmax(160px,1.2fr)_minmax(90px,0.8fr)_minmax(130px,1.1fr)_minmax(130px,1.05fr)_minmax(110px,0.9fr)_minmax(120px,1fr)]")

(defn- format-trade-history-price [row]
  (let [price (or (:px row) (:price row) (:p row))]
    (if-let [num (shared/parse-optional-num price)]
      (if (shared/outcome-coin? (trade-shared/trade-history-coin row))
        (shared/format-outcome-price price)
        (or (fmt/format-trade-price-plain num price) "--"))
      "--")))

(defn- format-order-history-size [value]
  (if-let [num (shared/parse-optional-num value)]
    (or (fmt/format-intl-number num
                                {:minimumFractionDigits 0
                                 :maximumFractionDigits 6})
        "--")
    "--"))

(defn- format-trade-history-size [row market-by-key]
  (let [size-raw (or (:sz row) (:size row) (:s row))
        size-text (if-let [size-string (shared/non-blank-text size-raw)]
                    size-string
                    (format-order-history-size size-raw))
        {:keys [base-label]} (shared/resolve-coin-display (trade-shared/trade-history-coin row) market-by-key)]
    (cond
      (= size-text "--") "--"
      (shared/outcome-coin? (trade-shared/trade-history-coin row)) (shared/format-outcome-shares size-raw)
      :else (str size-text " " base-label))))

(defn- format-trade-history-value [row]
  (format-usdc-amount (trade-shared/trade-history-value-number row)))

(defn- format-trade-history-fee [row]
  (format-usdc-amount (projections/trade-history-fee-number row)))

(defn- format-trade-history-closed-pnl [row]
  (format-usdc-amount (projections/trade-history-closed-pnl-number row)))

(defn sortable-trade-history-header [column-name sort-state]
  (table/sortable-header-button column-name sort-state :actions/sort-trade-history))

(defn- trade-history-table-header
  ([sort-state]
   (trade-history-table-header sort-state []))
  ([sort-state extra-classes]
   [:div {:class (into ["grid"
                        "gap-2"
                        "py-1"
                        "px-3"
                        "bg-base-200"
                        "text-sm"
                        "font-medium"
                        "text-trading-text-secondary"
                        trade-history-grid-template-class]
                       extra-classes)}
    [:div {:class ["text-left"]} (sortable-trade-history-header "Time" sort-state)]
    [:div {:class ["text-left"]} (sortable-trade-history-header "Coin" sort-state)]
    [:div {:class ["text-left"]} (sortable-trade-history-header "Direction" sort-state)]
    [:div {:class ["text-left"]} (sortable-trade-history-header "Price" sort-state)]
    [:div {:class ["text-left"]} (sortable-trade-history-header "Size" sort-state)]
    [:div {:class ["text-left"]} (sortable-trade-history-header "Trade Value" sort-state)]
    [:div {:class ["text-left"]} (sortable-trade-history-header "Fee" sort-state)]
    [:div {:class ["text-left"]} (sortable-trade-history-header "Closed PNL" sort-state)]]))

(defn- trade-history-table-row [row market-by-key direction-opts]
  [:div {:class ["account-table-row"
                 "grid"
                 "gap-2"
                 "py-px"
                 "px-3"
                 "hover:bg-base-300"
                 "text-sm"
                 trade-history-grid-template-class]}
   [:div {:class ["text-left" "text-xs" "whitespace-nowrap"]}
    (trade-history-time-node row)]
   [:div {:class ["text-left"]}
    (trade-history-coin-node row market-by-key)]
   (trade-history-direction-node row direction-opts)
   [:div {:class ["text-left" "num" "whitespace-nowrap"]}
    (format-trade-history-price row)]
   [:div {:class ["text-left" "num" "whitespace-nowrap"]}
    (format-trade-history-size row market-by-key)]
   [:div {:class ["text-left" "num" "whitespace-nowrap"]}
    (format-trade-history-value row)]
   [:div {:class ["text-left" "num" "whitespace-nowrap"]}
    (format-trade-history-fee row)]
   (pnl-share/closed-pnl-cell (format-trade-history-closed-pnl row)
                              (trade-shared/trade-history-closed-pnl-class row)
                              (pnl-share/share-snapshot (:share-lookup direction-opts)
                                                        row
                                                        market-by-key))])

(defn- mobile-trade-history-coin-node [row market-by-key]
  (let [{:keys [base-label prefix-label]}
        (shared/resolve-coin-display (trade-shared/trade-history-coin row) market-by-key)]
    [:span {:class ["flex" "min-w-0" "items-center" "gap-1"]}
     [:span {:class ["truncate" "font-medium" "leading-4" "text-trading-text"]} base-label]
     (when prefix-label
       [:span {:class shared/position-chip-classes}
        prefix-label])]))

(defn- mobile-trade-history-time-node [row]
  (let [formatted-time (shared/format-open-orders-time (trade-shared/trade-history-time-ms row))
        explorer-url (trade-history-explorer-tx-url row)
        [date-part time-part] (str/split formatted-time #" - " 2)
        container-children (if time-part
                             [[:span (str date-part " -")]
                              [:span {:class ["inline-flex" "items-center" "gap-1"]}
                               time-part
                               (when explorer-url
                                 (shared/external-link-icon ["h-3" "w-3" "shrink-0" "text-trading-green"]
                                                            {:stroke-width 2}))]]
                             [[:span {:class ["inline-flex" "items-center" "gap-1"]}
                               formatted-time
                               (when explorer-url
                                 (shared/external-link-icon ["h-3" "w-3" "shrink-0" "text-trading-green"]
                                                            {:stroke-width 2}))]])]
    (into [(if explorer-url :a :div)
           (cond-> {:class ["inline-flex"
                            "min-w-0"
                            "flex-col"
                            "items-start"
                            "gap-0.5"
                            "rounded"
                            "text-trading-text"
                            "focus-visible:outline-none"
                            "focus-visible:ring-2"
                            "focus-visible:ring-trading-green/70"
                            "focus-visible:ring-offset-1"
                            "focus-visible:ring-offset-base-100"]}
             explorer-url
             (assoc :href explorer-url
                    :target "_blank"
                    :rel "noopener noreferrer"))]
          container-children)))

(defn- mobile-trade-history-closed-pnl-link [row]
  (let [formatted-pnl (format-trade-history-closed-pnl row)
        pnl-class (trade-shared/trade-history-closed-pnl-class row)]
    (if-let [explorer-url (trade-history-explorer-tx-url row)]
      [:a {:href explorer-url
           :target "_blank"
           :rel "noopener noreferrer"
           :class ["inline-flex"
                   "min-h-6"
                   "items-center"
                   "gap-1"
                   "rounded"
                   pnl-class
                   "focus-visible:outline-none"
                   "focus-visible:ring-2"
                   "focus-visible:ring-trading-green/70"
                   "focus-visible:ring-offset-1"
                   "focus-visible:ring-offset-base-100"]}
       [:span {:class ["num"]} formatted-pnl]
       (shared/external-link-icon ["h-3" "w-3" "shrink-0" "text-trading-green"]
                                  {:stroke-width 2})]
      [:span {:class ["num" pnl-class]} formatted-pnl])))

(defn- mobile-trade-history-closed-pnl-node [row market-by-key share-lookup]
  (let [link (mobile-trade-history-closed-pnl-link row)]
    (if-let [share-button (pnl-share/mobile-share-button
                           (pnl-share/share-snapshot share-lookup row market-by-key))]
      [:span {:class ["inline-flex" "flex-wrap" "items-center" "gap-1"]}
       link
       share-button]
      link)))

(defn- mobile-trade-history-card [expanded-row-id row market-by-key direction-opts]
  (let [row-id (some-> (trade-shared/trade-history-row-id row) str str/trim)
        expanded? (= expanded-row-id row-id)]
    (mobile-cards/expandable-card
     {:data-role (str "mobile-trade-history-card-" row-id)
      :expanded? expanded?
      :toggle-actions [[:actions/toggle-account-info-mobile-card :trade-history row-id]]
      :summary-grid-classes ["grid"
                             "grid-cols-[minmax(0,1fr)_minmax(0,0.95fr)_minmax(0,0.72fr)_auto]"
                             "items-start"
                             "gap-x-3"
                             "gap-y-2"]
      :summary-items [(mobile-cards/summary-item "Coin"
                                                 (mobile-trade-history-coin-node row market-by-key)
                                                 {:value-classes ["font-medium"
                                                                  "leading-4"
                                                                  "text-trading-text"]})
                      (mobile-cards/summary-item "Direction"
                                                 (trade-history-direction-node row direction-opts)
                                                 {:value-classes ["font-medium"
                                                                  "leading-4"
                                                                  "text-trading-text"]})
                      (mobile-cards/summary-item "Price"
                                                 (format-trade-history-price row)
                                                 {:value-classes ["num"
                                                                  "font-medium"
                                                                  "leading-4"
                                                                  "whitespace-nowrap"]})]
      :detail-content (mobile-cards/detail-grid
                       "grid-cols-3"
                       [(mobile-cards/detail-item "Time"
                                                  (mobile-trade-history-time-node row)
                                                  {:value-classes ["font-medium" "text-trading-text"]})
                        (mobile-cards/detail-item "Size"
                                                  (format-trade-history-size row market-by-key)
                                                  {:value-classes ["num" "font-medium" "whitespace-nowrap"]})
                        (mobile-cards/detail-item "Trade Value"
                                                  (format-trade-history-value row)
                                                  {:value-classes ["num" "font-medium" "whitespace-nowrap"]})
                        (mobile-cards/detail-item "Closed PNL"
                                                  (mobile-trade-history-closed-pnl-node row
                                                                                        market-by-key
                                                                                        (:share-lookup direction-opts))
                                                  {:value-classes ["font-medium"]})
                        (mobile-cards/detail-item "Fee"
                                                  (format-trade-history-fee row)
                                                  {:value-classes ["num" "font-medium" "whitespace-nowrap"]})])})))

(defn trade-history-table [fills trade-history-state]
  (let [all-rows (cond
                   (vector? fills) fills
                   (seq fills) (vec fills)
                   :else [])
        market-by-key (or (:market-by-key trade-history-state) {})
        direction-filter (trade-history-direction-filter-key trade-history-state)
        coin-search (:coin-search trade-history-state "")
        sort-state (trade-history-sort-state trade-history-state)
        mobile-expanded-card-id (get-in trade-history-state [:mobile-expanded-card :trade-history])
        account-address (:account-address trade-history-state)
        sorted-rows (trade-shared/memoized-sorted-trade-history all-rows
                                                                direction-filter
                                                                sort-state
                                                                market-by-key
                                                                coin-search
                                                                account-address)
        {:keys [rows] :as pagination} (history-pagination/paginate-history-rows sorted-rows trade-history-state)
        share-lookup (pnl-share/share-lookup all-rows trade-history-state)
        direction-opts (fn [index]
                         {:account-address account-address
                          :tooltip-below? (< index tooltip-below-row-count)
                          :share-lookup share-lookup})]
    (if (seq sorted-rows)
      [:div {:class ["flex" "h-full" "min-h-0" "flex-col"]}
       (trade-history-table-header sort-state ["hidden" "lg:grid"])
       (into [:div {:class ["hidden"
                            "lg:block"
                            "flex-1"
                            "min-h-0"
                            "min-w-0"
                            "overflow-auto"
                            "scrollbar-hide"]
                   :data-role "account-tab-rows-viewport"}]
             (map-indexed (fn [index row]
                            ^{:key (trade-shared/trade-history-row-id row)}
                            (trade-history-table-row row market-by-key (direction-opts index)))
                          rows))
       [:div {:class ["hidden" "lg:block"]}
        (history-pagination/trade-history-pagination-controls pagination)]
       (into [:div {:class ["lg:hidden"
                            "flex-1"
                            "min-h-0"
                            "overflow-y-auto"
                            "scrollbar-hide"
                            "space-y-2.5"
                            "px-2.5"
                            "py-2"]
                   :data-role "trade-history-mobile-cards-viewport"}]
             (concat
              (map-indexed (fn [index row]
                             ^{:key (str "mobile-" (trade-shared/trade-history-row-id row))}
                             (mobile-trade-history-card mobile-expanded-card-id row market-by-key (direction-opts index)))
                           rows)
              [[:div {:class ["px-1" "pt-1"]}
                (history-pagination/trade-history-pagination-controls pagination)]]))]
      (empty-state "No fills"))))

(defn trade-history-tab-content
  ([fills]
   (trade-history-table fills {}))
  ([fills trade-history-state]
   (trade-history-table fills trade-history-state)))
