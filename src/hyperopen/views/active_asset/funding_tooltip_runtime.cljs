(ns hyperopen.views.active-asset.funding-tooltip-runtime
  (:require [hyperopen.system :as app-system]
            [nexus.registry :as nxr]))

(defn close-on-resize
  "Replicant lifecycle hook for the viewport-fixed funding tooltip."
  [pin-id & [restore-focus?]]
  (fn [{:keys [replicant/life-cycle replicant/memory replicant/remember replicant/node]}]
    (case life-cycle
      :replicant.life-cycle/mount
      (let [on-resize #(nxr/dispatch app-system/store
                                     nil
                                     [[:actions/set-funding-tooltip-pinned pin-id false]
                                      [:actions/set-funding-tooltip-visible pin-id false]])
            escape #(when (= "Escape" (.-key %)) (on-resize))
            trigger (when restore-focus? (.-previousElementSibling node))]
        (.addEventListener js/window "resize" on-resize)
        (.addEventListener js/window "keydown" escape)
        (remember {:on-resize on-resize :escape escape :trigger trigger}))

      :replicant.life-cycle/update
      (remember memory)

      :replicant.life-cycle/unmount
      (when-let [on-resize (:on-resize memory)]
        (.removeEventListener js/window "resize" on-resize)
        (.removeEventListener js/window "keydown" (:escape memory))
        (when-let [trigger (:trigger memory)]
          (when (and (.-isConnected trigger) (identical? js/document.body js/document.activeElement))
            (.focus trigger #js {:preventScroll true}))))

      nil)))
