(ns hyperopen.ui.viewport
  "The window widths at which pages are built from other parts, which styles
  alone cannot switch.")

(def ^:private layout-widths-px
  [641 1024 1280])

(def ^:private fallback-width-px
  1024)

(defn layout-size
  "How many of the layout widths a window has reached. Pages are built from the
  same parts in all windows of one layout size."
  ([]
   (layout-size (some-> js/globalThis .-innerWidth)))
  ([width]
   (let [width* (if (number? width) width fallback-width-px)]
     (count (take-while #(>= width* %) layout-widths-px)))))

(defn on-layout-size-change!
  "Call f each time a resize takes the window to another layout size."
  [set-resize-listener! f]
  (let [size* (atom (layout-size))]
    (set-resize-listener!
     (fn [_]
       (let [[before now] (reset-vals! size* (layout-size))]
         (when-not (= before now)
           (f)))))))
