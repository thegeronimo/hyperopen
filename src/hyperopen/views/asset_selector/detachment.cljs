(ns hyperopen.views.asset-selector.detachment)

(defn- ancestor-nodes
  [node]
  (loop [parent (.-parentNode node)
         ancestors []]
    (if parent
      (recur (.-parentNode parent) (conj ancestors parent))
      ancestors)))

(defn disconnect!
  [observer*]
  (when-let [observer (and observer* @observer*)]
    (when (fn? (.-disconnect observer))
      (.disconnect observer))
    (reset! observer* nil)))

(defn mark-disposed!
  [disposed?*]
  (or (nil? disposed?*)
      (compare-and-set! disposed?* false true)))

(defn dispose-once!
  [memory]
  (when (mark-disposed! (:disposed?* memory))
    (disconnect! (:detachment-observer* memory))
    true))

(defn each-timeout!
  [memory f]
  (doseq [key [:scroll-settle-timeout*
               :render-limit-sync-timeout*
               :live-subscription-resume-timeout*]]
    (when-let [timeout* (get memory key)]
      (f timeout*))))

(defn watch-for-detachment!
  [node {:keys [detachment-observer*]} dispose!]
  (when (and node
             detachment-observer*
             (nil? @detachment-observer*)
             (exists? js/MutationObserver))
    (when-let [ancestors (seq (ancestor-nodes node))]
      (let [observer (js/MutationObserver.
                      (fn [_ _]
                        (when (false? (.-isConnected node))
                          (disconnect! detachment-observer*)
                          (dispose!))))]
        (reset! detachment-observer* observer)
        (doseq [ancestor ancestors]
          (.observe observer ancestor #js {:childList true}))
        observer))))
