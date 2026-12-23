(ns hyperopen.views.asset-selector.runtime
  (:require [hyperopen.asset-selector.query :as query]
            [hyperopen.platform :as platform]
            [hyperopen.system :as app-system]
            [hyperopen.views.asset-selector.detachment :as detachment]
            [hyperopen.views.asset-selector.list-window :as list-window]
            [hyperopen.views.asset-selector.rows :as rows]
            [nexus.registry :as nxr]
            [replicant.dom :as r]))

(def asset-list-window-state list-window/asset-list-window-state)
(def asset-list-viewport-covered? list-window/asset-list-viewport-covered?)
(def asset-list-window-covered? list-window/asset-list-window-covered?)

(def asset-list-fill-step-timeout-ms
  100)

(def asset-list-scroll-settle-delay-ms
  120)

(def asset-list-live-subscription-resume-delay-ms
  180)

(defonce asset-list-scroll-active* (atom false))

(defonce asset-list-freeze-active* (atom false))

(defn asset-list-scroll-active? []
  (true? @asset-list-scroll-active*))

(defn asset-list-freeze-active? []
  (true? @asset-list-freeze-active*))

(defn set-asset-list-scroll-active!
  [active?]
  (reset! asset-list-scroll-active* (boolean active?)))

(defn set-asset-list-freeze-active!
  [active?]
  (reset! asset-list-freeze-active* (boolean active?)))

(defn asset-list-body
  ([assets selected-market-key highlighted-market-key favorites missing-icons loaded-icons render-limit scroll-top suppress-empty-state?]
   (asset-list-body assets
                    selected-market-key
                    highlighted-market-key
                    favorites
                    missing-icons
                    loaded-icons
                    render-limit
                    scroll-top
                    suppress-empty-state?
                    nil
                    (rows/row-store)))
  ([assets selected-market-key highlighted-market-key favorites missing-icons loaded-icons _render-limit scroll-top suppress-empty-state? overscan-rows row-store]
   (let [assets* (if (vector? assets) assets (vec assets))
         total (count assets*)
         full-render? (list-window/asset-list-full-render? assets*)]
     (if (zero? total)
       (if suppress-empty-state?
         [:div.py-8]
         [:div.text-center.py-8.text-gray-400
          [:div "No assets found"]
          [:div.text-xs "Try adjusting your search"]])
       (let [limit total
             scroll-top* (query/normalize-scroll-top scroll-top)
             {:keys [start-index end-index top-spacer-px bottom-spacer-px]}
             (list-window/asset-list-window limit scroll-top* full-render? overscan-rows)
             visible-assets (subvec assets* start-index end-index)
             rows* (mapv (fn [asset]
                           (rows/reusable-asset-list-item row-store
                                                          asset
                                                          (= selected-market-key (:key asset))
                                                          (= highlighted-market-key (:key asset))
                                                          favorites
                                                          missing-icons
                                                          loaded-icons))
                         visible-assets)]
         (into
           [:div {:style {:overflow-anchor "none"}}]
           (concat
             (when (pos? top-spacer-px)
               [[:div {:style {:height (str top-spacer-px "px")}}]])
             rows*
             (when (pos? bottom-spacer-px)
               [[:div {:style {:height (str bottom-spacer-px "px")}}]]))))))))

(defn- render-asset-list-body!
  [host-node
   {:keys [assets selected-market-key highlighted-market-key favorites missing-icons loaded-icons
           render-limit suppress-empty-state?]}
   scroll-top
   overscan-rows
   row-store]
  (when host-node
    (r/render host-node
              (asset-list-body assets
                               selected-market-key
                               highlighted-market-key
                               favorites
                               missing-icons
                               loaded-icons
                               render-limit
                               scroll-top
                               suppress-empty-state?
                               overscan-rows
                               row-store))))

(defn asset-list-now-ms []
  (if (exists? js/performance)
    (.now js/performance)
    (.now js/Date)))

(defn asset-list-set-timeout!
  [f delay-ms]
  (js/setTimeout f delay-ms))

(defn asset-list-clear-timeout!
  [timeout-handle]
  (js/clearTimeout timeout-handle))

(defn asset-list-render-limit-sync-required?
  [{:keys [assets render-limit]}]
  (let [assets* (if (vector? assets) assets (vec assets))
        total (count assets*)]
    (and (pos? total)
         (< (query/normalize-render-limit render-limit total)
            total))))

(defn schedule-asset-list-render-limit-sync!
  [props render-limit-sync-timeout*]
  (when (and (asset-list-render-limit-sync-required? props)
             (nil? @render-limit-sync-timeout*)
             app-system/store)
    (reset! render-limit-sync-timeout*
            (asset-list-set-timeout!
              (fn []
                (reset! render-limit-sync-timeout* nil)
                (when (asset-list-render-limit-sync-required? props)
                  (nxr/dispatch app-system/store
                                nil
                                [[:actions/show-all-asset-selector-markets]])))
              0))))

(defn persist-asset-list-scroll-top!
  [scroll-top]
  (when app-system/store
    (nxr/dispatch app-system/store
                  nil
                  [[:actions/set-asset-selector-scroll-top
                    scroll-top]])))

(defn set-asset-list-live-market-subscriptions-paused!
  [paused?]
  (when app-system/store
    (nxr/dispatch app-system/store
                  nil
                  [[:actions/set-asset-selector-live-market-subscriptions-paused
                    paused?]])))

(defn- draw-asset-list!
  [{:keys [host-node* props* scroll-top* last-window-state* overscan-rows* row-store]}]
  (render-asset-list-body! @host-node* @props* @scroll-top* @overscan-rows* row-store)
  (reset! last-window-state*
          (asset-list-window-state @props* @scroll-top* @overscan-rows*)))

(defn asset-list-schedule-fill-step!
  [f]
  (platform/schedule-idle-or-timeout! f asset-list-fill-step-timeout-ms))

(defn- schedule-asset-list-fill!
  "Mounts the rest of the list in steps, while the main thread is idle."
  [{:keys [props* overscan-rows* fill-scheduled?* disposed?*] :as runtime-state}]
  (when (and (some? @overscan-rows*) (not @fill-scheduled?*))
    (reset! fill-scheduled?* true)
    (asset-list-schedule-fill-step!
     (fn [& _]
       (reset! fill-scheduled?* false)
       (when (and (some? @overscan-rows*) (not @disposed?*))
         (swap! overscan-rows* #(list-window/next-overscan-rows (:assets @props*) %))
         (draw-asset-list! runtime-state)
         (schedule-asset-list-fill! runtime-state))))))

(defn- finish-asset-list-fill!
  "Mounts every remaining row before a scroll can reach one that is missing."
  [{:keys [overscan-rows*] :as runtime-state}]
  (when (some? @overscan-rows*)
    (reset! overscan-rows* nil)
    (draw-asset-list! runtime-state)))

(defn- sync-asset-list-props!
  [{:keys [props* pending-props* overscan-rows*] :as runtime-state} next-props]
  (swap! overscan-rows* list-window/overscan-rows-after-update
         (:assets @props*)
         (:assets next-props))
  (reset! props* next-props)
  (reset! pending-props* nil)
  (draw-asset-list! runtime-state)
  (schedule-asset-list-fill! runtime-state))

(defn clear-asset-list-timeout-atom!
  [timeout*]
  (when-let [timeout-handle @timeout*]
    (asset-list-clear-timeout! timeout-handle)
    (reset! timeout* nil)))

(defn cancel-asset-list-live-subscription-resume!
  [live-subscription-resume-timeout*]
  (clear-asset-list-timeout-atom! live-subscription-resume-timeout*))

(defn schedule-asset-list-live-subscription-resume!
  [{:keys [live-subscription-resume-timeout* scrolling?*]}]
  (when (nil? @live-subscription-resume-timeout*)
    (reset! live-subscription-resume-timeout*
            (asset-list-set-timeout!
              (fn []
                (reset! live-subscription-resume-timeout* nil)
                (when-not @scrolling?*
                  (set-asset-list-freeze-active! false)
                  (set-asset-list-live-market-subscriptions-paused! false)))
              asset-list-live-subscription-resume-delay-ms))))

(declare finalize-asset-list-scroll!)

(defn ensure-asset-list-scroll-settle!
  [{:keys [last-scroll-activity-ms* scroll-settle-timeout*] :as runtime-state}]
  (reset! last-scroll-activity-ms* (asset-list-now-ms))
  (when-not @scroll-settle-timeout*
    (letfn [(tick []
              (let [elapsed-ms (- (asset-list-now-ms)
                                  (or @last-scroll-activity-ms* 0))
                    remaining-ms (- asset-list-scroll-settle-delay-ms elapsed-ms)]
                (if (pos? remaining-ms)
                  (reset! scroll-settle-timeout*
                          (asset-list-set-timeout! tick remaining-ms))
                  (finalize-asset-list-scroll! runtime-state))))]
      (reset! scroll-settle-timeout*
              (asset-list-set-timeout! tick asset-list-scroll-settle-delay-ms)))))

(defn finalize-asset-list-scroll!
  [{:keys [host-node* pending-props* scroll-top* scroll-settle-timeout* scrolling?*
           render-limit-sync-timeout*] :as runtime-state}]
  (clear-asset-list-timeout-atom! scroll-settle-timeout*)
  (reset! scrolling?* false)
  (set-asset-list-scroll-active! false)
  (persist-asset-list-scroll-top! @scroll-top*)
  (when-let [pending-props @pending-props*]
    (when @host-node*
      (sync-asset-list-props! runtime-state pending-props)
      (schedule-asset-list-render-limit-sync! pending-props render-limit-sync-timeout*)))
  (schedule-asset-list-live-subscription-resume! runtime-state))

(defn asset-list-host-node
  [node]
  (or (.querySelector node "[data-role='asset-selector-list-body-host']")
      (.-firstElementChild node)))

(def ^:private asset-list-runtime-memory-keys
  [:on-wheel
   :on-touch-start
   :on-scroll
   :props*
   :pending-props*
   :scroll-top*
   :host-node*
   :last-window-state*
   :overscan-rows*
   :fill-scheduled?*
   :row-store
   :last-scroll-activity-ms*
   :scrolling?*
   :scroll-settle-timeout*
   :render-limit-sync-timeout*
   :live-subscription-resume-timeout*
   :disposed?*
   :detachment-observer*])

(defn- build-asset-list-runtime-state
  [props node]
  {:props* (atom props)
   :pending-props* (atom nil)
   :scroll-top* (atom (query/normalize-scroll-top (:scroll-top props)))
   :host-node* (atom (asset-list-host-node node))
   :last-window-state* (atom nil)
   :overscan-rows* (atom (list-window/first-overscan-rows (:assets props) (:scroll-top props)))
   :fill-scheduled?* (atom false)
   :row-store (rows/row-store)
   :last-scroll-activity-ms* (atom nil)
   :scrolling?* (atom false)
   :scroll-settle-timeout* (atom nil)
   :render-limit-sync-timeout* (atom nil)
   :live-subscription-resume-timeout* (atom nil)
   :disposed?* (atom false)
   :detachment-observer* (atom nil)})

(defn- hydrate-asset-list-runtime-state
  [props node memory]
  (let [defaults (build-asset-list-runtime-state props node)]
    (reduce-kv (fn [acc key default-value]
                 (assoc acc key (or (get memory key)
                                    default-value)))
               {}
               defaults)))

(defn- asset-list-runtime-memory
  [memory]
  (select-keys memory asset-list-runtime-memory-keys))

(defn- remember-asset-list-runtime!
  [remember memory]
  (remember (asset-list-runtime-memory memory)))

(defn- begin-asset-list-active-scroll!
  [{:keys [scrolling?* live-subscription-resume-timeout*] :as runtime-state}]
  (when-not @scrolling?*
    (reset! scrolling?* true)
    (set-asset-list-scroll-active! true)
    (set-asset-list-freeze-active! true)
    (cancel-asset-list-live-subscription-resume! live-subscription-resume-timeout*)
    (finish-asset-list-fill! runtime-state)
    (set-asset-list-live-market-subscriptions-paused! true)))

(defn- asset-list-wheel-handler
  [runtime-state]
  (fn [event]
    (when-not (zero? (or (.-deltaY event) 0))
      (begin-asset-list-active-scroll! runtime-state)
      (ensure-asset-list-scroll-settle! runtime-state))))

(defn- asset-list-touch-handler
  [runtime-state]
  (fn [_event]
    (finish-asset-list-fill! runtime-state)))

(defn- sync-asset-list-live-node!
  [node {:keys [host-node* scroll-top*]}]
  (let [next-scroll-top (.-scrollTop node)
        host-node (or @host-node* (asset-list-host-node node))]
    (reset! scroll-top* next-scroll-top)
    (reset! host-node* host-node)
    {:host-node host-node
     :next-scroll-top next-scroll-top}))

(defn- sync-active-scroll-window!
  [{:keys [props* last-window-state* row-store]} host-node next-scroll-top]
  (let [current-window-state @last-window-state*
        overscan-rows (list-window/asset-list-dynamic-overscan-rows current-window-state next-scroll-top)
        next-window-state (asset-list-window-state @props* next-scroll-top overscan-rows)]
    (when-not (asset-list-window-covered? current-window-state next-window-state)
      (render-asset-list-body! host-node @props* next-scroll-top overscan-rows row-store)
      (reset! last-window-state* next-window-state))))

(defn- asset-list-scroll-handler
  [node runtime-state]
  (fn [_event]
    (let [was-scrolling? @(:scrolling?* runtime-state)
          {:keys [host-node next-scroll-top]} (sync-asset-list-live-node! node runtime-state)]
      (when-not was-scrolling?
        (begin-asset-list-active-scroll! runtime-state))
      (sync-active-scroll-window! runtime-state host-node next-scroll-top)
      (ensure-asset-list-scroll-settle! runtime-state))))

(defn- unmount-asset-list-runtime!
  [node memory]
  (when (detachment/dispose-once! memory)
    (set-asset-list-scroll-active! false)
    (set-asset-list-freeze-active! false)
    (set-asset-list-live-market-subscriptions-paused! false)
    (doseq [[event-type handler] [["wheel" (:on-wheel memory)]
                                  ["touchstart" (:on-touch-start memory)]
                                  ["scroll" (:on-scroll memory)]]
            :when handler]
      (.removeEventListener node event-type handler))
    (detachment/each-timeout! memory clear-asset-list-timeout-atom!)
    (when-let [host-node (some-> (:host-node* memory) deref)]
      (r/unmount host-node))))

(defn- mount-asset-list-runtime!
  [props node remember]
  (let [runtime-state (build-asset-list-runtime-state props node)
        on-wheel (asset-list-wheel-handler runtime-state)
        on-touch-start (asset-list-touch-handler runtime-state)
        on-scroll (asset-list-scroll-handler node runtime-state)
        memory (assoc runtime-state
                      :on-wheel on-wheel
                      :on-touch-start on-touch-start
                      :on-scroll on-scroll)
        {:keys [props* scroll-top* render-limit-sync-timeout*]} memory]
    (set-asset-list-scroll-active! false)
    (set-asset-list-freeze-active! false)
    (set! (.-scrollTop node) @scroll-top*)
    (.addEventListener node "wheel" on-wheel)
    (.addEventListener node "touchstart" on-touch-start)
    (.addEventListener node "scroll" on-scroll)
    (draw-asset-list! memory)
    (schedule-asset-list-fill! memory)
    (schedule-asset-list-render-limit-sync! @props* render-limit-sync-timeout*)
    (detachment/watch-for-detachment! node memory #(unmount-asset-list-runtime! node memory))
    (remember-asset-list-runtime! remember memory)))

(defn- update-asset-list-runtime!
  [props node memory remember]
  (let [runtime-state (hydrate-asset-list-runtime-state props node memory)
        host-node* (:host-node* runtime-state)
        props* (:props* runtime-state)
        pending-props* (:pending-props* runtime-state)
        last-window-state* (:last-window-state* runtime-state)
        overscan-rows* (:overscan-rows* runtime-state)
        scroll-top* (:scroll-top* runtime-state)
        scrolling?* (:scrolling?* runtime-state)
        render-limit-sync-timeout* (:render-limit-sync-timeout* runtime-state)
        live-scroll-top (or (.-scrollTop node) @scroll-top*)
        host-node (or @host-node* (asset-list-host-node node))
        next-memory (assoc runtime-state
                           :on-wheel (:on-wheel memory)
                           :on-touch-start (:on-touch-start memory)
                           :on-scroll (:on-scroll memory))]
    (reset! scroll-top* live-scroll-top)
    (reset! host-node* host-node)
    (cond
      @scrolling?* (reset! pending-props* props)
      (and (nil? @pending-props*) (= props @props*)
           (= (asset-list-window-state props @scroll-top* @overscan-rows*) @last-window-state*)) nil
      :else
      (do
        (sync-asset-list-props! runtime-state props)
        (schedule-asset-list-render-limit-sync! @props* render-limit-sync-timeout*)))
    (remember-asset-list-runtime! remember next-memory)))

(defn asset-list-on-render
  [props]
  (fn [{:keys [:replicant/life-cycle :replicant/node :replicant/memory :replicant/remember]}]
    (case life-cycle
      :replicant.life-cycle/mount
      (mount-asset-list-runtime! props node remember)

      :replicant.life-cycle/update
      (update-asset-list-runtime! props node memory remember)

      :replicant.life-cycle/unmount
      (unmount-asset-list-runtime! node memory)

      nil)))

(defn asset-list
  ([assets selected-market-key highlighted-market-key favorites missing-icons loaded-icons render-limit scroll-top]
   (asset-list assets selected-market-key highlighted-market-key favorites missing-icons loaded-icons render-limit scroll-top false nil))
  ([assets selected-market-key highlighted-market-key favorites missing-icons loaded-icons render-limit scroll-top suppress-empty-state?]
   (asset-list assets selected-market-key highlighted-market-key favorites missing-icons loaded-icons render-limit scroll-top suppress-empty-state? nil))
  ([assets selected-market-key highlighted-market-key favorites missing-icons loaded-icons render-limit scroll-top suppress-empty-state? scroll-reset-key]
   (let [props {:assets assets
                :selected-market-key selected-market-key
                :highlighted-market-key highlighted-market-key
                :favorites favorites
                :missing-icons missing-icons
                :loaded-icons loaded-icons
                :render-limit render-limit
                :scroll-top scroll-top
                :suppress-empty-state? suppress-empty-state?}]
     [:div
      {:class ["max-h-[clamp(6rem,calc(100vh-25rem),16rem)]" "overflow-y-auto" "scrollbar-hide"]
       :style {:overflow-anchor "none"}
       :data-role "asset-selector-scroll-container"
       :replicant/key (or scroll-reset-key "asset-selector-list")
       :replicant/on-render (asset-list-on-render props)}
      [:div {:style {:overflow-anchor "none"}
             :data-role "asset-selector-list-body-host"}]])))
