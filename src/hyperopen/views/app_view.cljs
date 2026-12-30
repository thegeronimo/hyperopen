(ns hyperopen.views.app-view
  (:require [hyperopen.account.context :as account-context]
            [hyperopen.route-modules :as route-modules]
            [hyperopen.router :as router]
            [hyperopen.surface-modules :as surface-modules]
            [hyperopen.trade.layout-actions :as trade-layout-actions]
            [hyperopen.ui.held-key :as held-key]
            [hyperopen.vaults.infrastructure.routes :as vault-routes]
            [hyperopen.views.agent-trading-recovery-modal :as agent-trading-recovery-modal]
            [hyperopen.views.footer-view :as footer-view]
            [hyperopen.views.header-view :as header-view]
            [hyperopen.views.notifications-view :as notifications-view]
            [hyperopen.views.order-submit-confirmation-modal :as order-submit-confirmation-modal]
            [hyperopen.views.trade-view :as trade-view]
            [hyperopen.views.vaults.route-shell :as vaults-route-shell]
            [hyperopen.wallet.core :as wallet]))

(defn- spectate-mode-banner
  [state]
  (let [spectate-active? (account-context/spectate-mode-active? state)
        trader-portfolio-route? (account-context/trader-portfolio-route-active? state)
        spectate-address (account-context/spectate-address state)
        spectate-label (account-context/spectate-label state)]
    (when (and spectate-active?
               (not trader-portfolio-route?)
               (seq spectate-address))
      [:div {:class ["border-b"
                     "border-[#1f4746]"
                     "bg-[#072426]"
                     "text-[#d3f5ef]"]
             :data-role "spectate-mode-active-banner"}
       [:div {:class ["app-shell-gutter"
                      "flex"
                      "flex-wrap"
                      "items-center"
                      "justify-between"
                      "gap-2"
                      "py-2.5"]}
        [:div {:class ["min-w-0" "flex" "items-center" "gap-2"]}
         [:span {:class ["rounded-md"
                         "border"
                         "border-[#2a6863]"
                         "bg-[#0c3a35]"
                         "px-2"
                         "py-0.5"
                         "text-xs"
                         "font-semibold"
                         "uppercase"
                         "tracking-[0.08em]"]}
          "Spectate Mode"]
         [:span {:class ["text-sm" "text-[#b4d9d4]"]}
          "Currently spectating"]
         (when spectate-label
           [:span {:class ["min-w-0" "truncate" "text-sm" "font-semibold"]
                   :title spectate-address
                   :data-role "spectate-mode-active-banner-label"}
            spectate-label])
         [:span {:class (cond-> ["num" "shrink-0" "text-sm"]
                          spectate-label (conj "opacity-70")
                          (not spectate-label) (conj "font-semibold"))
                 :data-role "spectate-mode-active-banner-address"}
          (or (wallet/short-addr spectate-address) spectate-address)]]
        [:div {:class ["flex" "items-center" "gap-2"]}
         [:button {:type "button"
                   :class ["rounded-lg"
                           "border"
                           "border-[#2d585a]"
                           "bg-transparent"
                           "px-3"
                           "py-1.5"
                           "text-xs"
                           "font-medium"
                           "text-[#b7d3d0]"
                           "transition-colors"
                           "hover:border-[#3e7478]"
                           "hover:text-[#e2f4f2]"]
                   :on {:click [[:actions/open-spectate-mode-modal :event.currentTarget/bounds]]}
                   :data-spectate-mode-trigger "true"
                   :data-role "spectate-mode-banner-manage"}
          "Manage"]
         [:button {:type "button"
                   :class ["rounded-lg"
                           "border"
                           "border-[#2f7067]"
                           "bg-[#0f433d]"
                           "px-3"
                           "py-1.5"
                           "text-xs"
                           "font-semibold"
                           "text-[#dbf7f2]"
                           "transition-colors"
                           "hover:bg-[#14544c]"]
                   :on {:click [[:actions/stop-spectate-mode]]}
                   :data-role "spectate-mode-banner-stop"}
          "Stop Spectate Mode"]]]])))

(defn- reminder-notices
  "Position reminders that came due, shown on every page."
  [{:keys [risk-notices]}]
  (when (seq risk-notices)
    [:div {:role "alert"
           :class ["fixed" "z-[260]" "top-16" "right-3" "p-4" "shadow-lg" "rounded-lg"
                   "border" "border-base-300" "bg-base-200" "text-sm" "max-w-[90vw]" "space-y-2"]}
     (for [{:keys [coin label revision]} risk-notices]
       [:div {:replicant/key revision}
        [:strong "Review " (or label coin) " · " (if label "Spot holding" "Your position stays open.")]
        [:button {:type "button"
                  :class ["text-ho-accent" "ml-3"]
                  :aria-label (str "Dismiss " (or label coin))
                  :on {:click [[:actions/position-risk :dismiss revision]]}}
         "Dismiss"]])]))

(defn- deferred-route-loading-shell
  [state route]
  (let [error-message (route-modules/route-error state route)]
    [:div {:class ["flex-1"
                   "flex"
                   "items-center"
                   "justify-center"
                   "bg-base-100"
                   "px-6"
                   "py-10"]
           :data-parity-id "app-route-module-shell"}
     [:div {:class ["flex"
                    "max-w-md"
                    "flex-col"
                    "items-center"
                    "gap-3"
                    "text-center"]}
      [:div {:class ["text-sm"
                     "font-semibold"
                     "uppercase"
                     "tracking-[0.12em]"
                     "text-trading-text-secondary"]}
       (if error-message
         "Route Load Failed"
         "Loading Route")]
      [:p {:class ["text-sm" "text-trading-text-secondary"]}
       (or error-message
           "Loading this screen on demand to keep the trade landing route smaller.")]
      (when error-message
        [:button {:type "button"
                  :class ["rounded-lg"
                          "border"
                          "border-base-300"
                          "px-3"
                          "py-2"
                          "text-sm"
                          "font-medium"
                          "text-trading-text"
                          "transition-colors"
                          "hover:border-primary"
                          "hover:text-primary"]
                  :on {:click [[:actions/navigate route {:replace? true}]]}}
         "Retry"])]]))

(defn app-view [state]
  (let [route (get-in state [:router :path] "/trade")
        trade-route? (router/trade-route? route)
        deferred-route? (some? (route-modules/route-module-id route))
        route-error (route-modules/route-error state route)
        route-ready? (if deferred-route?
                       (route-modules/route-ready? state route)
                       true)
        unresolved-vault-list-route? (and deferred-route?
                                           (not route-error)
                                           (not route-ready?)
                                           (= :list (:kind (vault-routes/parse-vault-route route))))
        mobile-surface (trade-layout-actions/normalize-trade-mobile-surface
                        (get-in state [:trade-ui :mobile-surface]))
        mobile-account-surface? (and trade-route? (= mobile-surface :account))
        app-main-classes (into ["flex-1"
                                "min-h-0"
                                "lg:pb-12"
                                "flex"
                                "flex-col"]
                               (if mobile-account-surface?
                                 ["pb-[calc(3rem+env(safe-area-inset-bottom))]"]
                                 ["pb-[5rem]"]))
        root-classes (into ["h-screen" "bg-base-100" "flex" "flex-col" "overflow-y-auto" "scrollbar-hide"]
                           (when trade-route?
                             ["xl:overflow-y-hidden"]))]
    [:div {:class root-classes
           :data-parity-id "app-root"
           :on {:keydown {:replicant.event/handler held-key/press-once!
                          :replicant.event/capture true}}}
     (header-view/header-view state)
     (spectate-mode-banner state)
     [:main {:class app-main-classes
             :id "main-content"
             :data-parity-id "app-main"}
      (cond
        trade-route? (trade-view/trade-view state)
        unresolved-vault-list-route? (vaults-route-shell/vaults-route-loading-shell state)
        (and deferred-route?
             route-error)
        (deferred-route-loading-shell state route)
        (and deferred-route?
             route-ready?)
        (or (route-modules/render-route-view state route)
            (deferred-route-loading-shell state route))
        deferred-route? (deferred-route-loading-shell state route)
        :else (trade-view/trade-view state))]
     (reminder-notices state)
     (surface-modules/render-surface-view state :funding-modal)
     (surface-modules/render-surface-view state :spectate-mode-modal)
     (surface-modules/render-surface-view state :pnl-share-modal)
     (agent-trading-recovery-modal/agent-trading-recovery-modal-view state)
     (order-submit-confirmation-modal/order-submit-confirmation-modal-view state)
     (notifications-view/notifications-view state)
     (footer-view/footer-view state)]))
