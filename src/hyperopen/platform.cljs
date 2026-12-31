(ns hyperopen.platform)

(defn now-ms []
  (.now js/Date))

(defn random-value []
  (js/Math.random))

(defn confirm! [message]
  (js/confirm message))

(defn reload-page! []
  (.reload (.-location js/globalThis)))

(defn set-timeout! [f ms]
  (js/setTimeout f ms))

(defn clear-timeout! [timer-id]
  (js/clearTimeout timer-id))

(defn set-interval! [f ms]
  (js/setInterval f ms))

(defn clear-interval! [timer-id]
  (js/clearInterval timer-id))

(defn offline?
  "True when the browser itself reports that there is no network."
  []
  (and (exists? js/navigator)
       (false? (.-onLine js/navigator))))

(defn hidden?
  "True while the page is in a background tab or a hidden window."
  []
  (and (exists? js/document)
       (= "hidden" (.-visibilityState js/document))))

(defn local-storage-set! [key value]
  (when (exists? js/localStorage)
    (js/localStorage.setItem key value)))

(defn local-storage-get [key]
  (when (exists? js/localStorage)
    (.getItem js/localStorage key)))

(defn local-storage-remove! [key]
  (when (exists? js/localStorage)
    (.removeItem js/localStorage key)))

(defn queue-microtask! [f]
  (if (fn? (.-queueMicrotask js/globalThis))
    (.queueMicrotask js/globalThis f)
    (set-timeout! f 0)))

(defn request-animation-frame! [f]
  (if (fn? (.-requestAnimationFrame js/globalThis))
    (.requestAnimationFrame js/globalThis f)
    (set-timeout! f 16)))

(defonce ^:private resize-listener* (atom nil))

(defn set-resize-listener!
  "Call f with each resize event of the window, instead of the f set before."
  [f]
  (when (fn? (.-addEventListener js/globalThis))
    (let [[before] (reset-vals! resize-listener* f)]
      (when before
        (.removeEventListener js/globalThis "resize" before))
      (.addEventListener js/globalThis "resize" f))))

(defn schedule-idle-or-timeout!
  "Run f when the main thread is idle, or after timeout-ms at the latest."
  [f timeout-ms]
  (if (fn? (.-requestIdleCallback js/globalThis))
    (.requestIdleCallback js/globalThis f #js {:timeout timeout-ms})
    (set-timeout! f timeout-ms)))

(defn monotonic-now-ms
  "Milliseconds on a clock that never jumps (performance.now), else wall time."
  []
  (if (and (exists? js/performance)
           (fn? (.-now js/performance)))
    (.now js/performance)
    (now-ms)))

(defn- resolve-in-next-message-task!
  [resolve]
  (let [^js channel (js/MessageChannel.)
        ^js port (.-port1 channel)]
    (set! (.-onmessage port) (fn [_]
                               (.close port)
                               (resolve nil)))
    (.postMessage (.-port2 channel) nil)))

(defn yield-to-main!
  "A promise that resolves in a later task, so input, rendering and other
   queued work can run first. Prefers scheduler.yield, whose continuation
   resumes ahead of other queued tasks; else a MessageChannel message, else a
   zero-delay timeout."
  []
  (let [^js scheduler (.-scheduler js/globalThis)]
    (if (and scheduler (fn? (.-yield scheduler)))
      (.yield scheduler)
      (js/Promise.
       (fn [resolve]
         (if (exists? js/MessageChannel)
           (resolve-in-next-message-task! resolve)
           (set-timeout! #(resolve nil) 0)))))))

(def short-task-run-opts
  "`hyperopen.utils.work-plan/run-plan!` options that yield to the main thread
   after each ~8ms of work, keeping background computation out of long tasks."
  {:yield! yield-to-main!
   :now-ms monotonic-now-ms
   :budget-ms 8})

(defonce ^:private inflate-raw-support (atom nil))

(defn- probe-inflate-raw-support []
  (boolean
   (when (and (exists? js/DecompressionStream)
              (exists? js/Blob)
              (exists? js/Response)
              (fn? (.-atob js/globalThis)))
     (try
       (js/DecompressionStream. "deflate-raw")
       true
       (catch :default _ false)))))

(defn inflate-raw-base64-supported?
  "Whether this runtime can inflate base64 raw-DEFLATE payloads.

   `deflate-raw` is a narrower capability than `DecompressionStream` itself, so the
   probe constructs one rather than sniffing for the constructor. Cached because
   callers hit it on every subscription change."
  []
  (if-some [cached @inflate-raw-support]
    cached
    (reset! inflate-raw-support (probe-inflate-raw-support))))

(defn inflate-raw-base64!
  "base64 raw-DEFLATE text -> Promise of the decompressed string.

   Raw DEFLATE carries neither a zlib nor a gzip header, so `deflate-raw` is the
   only decoder that accepts it."
  [base64-text]
  (js/Promise.
   (fn [resolve reject]
     (try
       (let [binary (.atob js/globalThis base64-text)
             length (.-length binary)
             bytes (js/Uint8Array. length)]
         (dotimes [index length]
           (aset bytes index (.charCodeAt binary index)))
         (-> (.stream (js/Blob. #js [bytes]))
             (.pipeThrough (js/DecompressionStream. "deflate-raw"))
             (js/Response.)
             (.text)
             (.then resolve)
             (.catch reject)))
       (catch :default error
         (reject error))))))
