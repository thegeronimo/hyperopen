(ns hyperopen.websocket.diagnostics.view-model
  (:require [clojure.string :as str]
            [hyperopen.trade.layout-actions :as trade-layout-actions]
            [hyperopen.trading-settings :as trading-settings]
            [hyperopen.websocket.diagnostics.panel-model :as panel-model]
            [hyperopen.websocket.diagnostics.policy :as policy]))

(def footer-links
  [])

(defn- diagnostics-model
  [state health meter {:keys [diagnostics-timeline-limit
                              display-now-ms
                              effective-now-ms]}]
  (let [websocket-ui (:websocket-ui state)
        copy-status (:copy-status websocket-ui)]
    (assoc (panel-model/panel {:health health
                               :now-ms display-now-ms
                               :order-safety? (not= :off (trading-settings/open-order-safety-mode state))
                               :status (:status meter)
                               :timeline-limit diagnostics-timeline-limit
                               :websocket-ui websocket-ui})
           :rate-limit (policy/info-rate-limit-model state effective-now-ms)
           :reconnect-control (policy/reconnect-availability state health effective-now-ms)
           :copy-status (when copy-status
                          (select-keys copy-status [:kind :message :fallback-json])))))

(defn- mobile-nav-model
  [state]
  (let [route (get-in state [:router :path] "/trade")
        trade-route? (str/starts-with? route "/trade")
        portfolio-route? (str/starts-with? route "/portfolio")
        mobile-surface (trade-layout-actions/normalize-trade-mobile-surface
                        (get-in state [:trade-ui :mobile-surface]))
        markets-active? (and trade-route?
                             (contains? trade-layout-actions/market-mobile-surfaces
                                        mobile-surface))
        account-active? (or portfolio-route?
                            (and trade-route? (= mobile-surface :account)))
        trade-active? (and trade-route? (= mobile-surface :ticket))]
    {:items [{:label "Markets"
              :active? markets-active?
              :click-action (if trade-route?
                              [[:actions/select-trade-mobile-surface :chart]]
                              [[:actions/navigate "/trade"]])
              :icon-kind :markets
              :data-role "mobile-bottom-nav-markets"}
             {:label "Trade"
              :active? trade-active?
              :click-action (if trade-route?
                              [[:actions/select-trade-mobile-surface :ticket]]
                              [[:actions/navigate "/trade"]])
              :icon-kind :trade
              :data-role "mobile-bottom-nav-trade"}
             {:label "Account"
              :active? account-active?
              :click-action (if trade-route?
                              [[:actions/select-trade-mobile-surface :account]]
                              [[:actions/navigate "/portfolio"]])
              :icon-kind :account
              :data-role "mobile-bottom-nav-account"}]}))

(defn footer-view-model
  ([state]
   (footer-view-model state {}))
  ([state {:keys [wall-now-ms
                  diagnostics-timeline-limit
                  network-hint]
           :or {wall-now-ms nil
                diagnostics-timeline-limit 25
                network-hint nil}}]
   (let [health (get-in state [:websocket :health] {})
         generated-at-ms (:generated-at-ms health)
         display-now-ms (policy/display-now-ms generated-at-ms wall-now-ms)
         effective-now-ms (policy/effective-now-ms generated-at-ms wall-now-ms)
         meter (policy/connection-meter-model health
                                              {:wall-now-ms display-now-ms
                                               :network-hint network-hint})
         diagnostics-open? (boolean (get-in state [:websocket-ui :diagnostics-open?] false))
         banner (policy/banner-model state health)
         diagnostics (when diagnostics-open?
                       (diagnostics-model state
                                          health
                                          meter
                                          {:diagnostics-timeline-limit diagnostics-timeline-limit
                                           :display-now-ms display-now-ms
                                           :effective-now-ms effective-now-ms}))]
     (cond-> {:diagnostics-open? diagnostics-open?
              :connection-meter
              (assoc meter
                     :diagnostics-open? diagnostics-open?
                     :show-surface-freshness-cues?
                     (boolean (get-in state
                                      [:websocket-ui :show-surface-freshness-cues?]
                                      false)))
              :mobile-nav (mobile-nav-model state)
              :footer-links footer-links}
       banner
       (assoc :banner banner)

       diagnostics
       (assoc :diagnostics diagnostics)))))
