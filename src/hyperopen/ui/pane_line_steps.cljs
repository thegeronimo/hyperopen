(ns hyperopen.ui.pane-line-steps
  "What moving a line between two panes has in common on every page: the sizes
  it catches on, and how far a key moves it.")

(def ^:private snap-px 8)
(def ^:private key-step-px 10)
(def ^:private key-big-step-px 50)

(defn clamp
  [least value most]
  (max least (min most value)))

(defn round
  [value]
  (js/Math.round value))

(defn usable-number?
  [value]
  (and (number? value) (js/isFinite value)))

(defn measured?
  "Whether `geometry` holds a size for each of `dimensions`."
  [geometry dimensions]
  (every? #(let [value (get geometry %)]
             (and (usable-number? value) (pos? value)))
          dimensions))

(defn snap
  "The target that `value` is close enough to, or `value` itself."
  [value targets]
  (or (some #(when (<= (js/Math.abs (- value %)) snap-px) %) targets)
      value))

(defn key-step
  [shift?]
  (if shift? key-big-step-px key-step-px))

(defn restore
  "The sizes in `raw`, the stored JSON text, as `normalize` leaves them;
  anything unreadable is the default."
  [normalize raw]
  (try
    (normalize (some-> raw js/JSON.parse (js->clj :keywordize-keys true)))
    (catch :default _
      {})))
