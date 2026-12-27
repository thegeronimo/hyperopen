(ns hyperopen.ui.held-key
  "A key that is held down is one press.")

(defn- writes-lines?
  [^js target]
  (or (= "TEXTAREA" (some-> target .-tagName))
      (true? (some-> target .-isContentEditable))))

(defn press-once!
  "Lets a held Enter key press a button or send a form once. Its repeats would press the
  button again and answer the question that the first press has opened."
  [^js event]
  (when (and (true? (.-repeat event))
             (= "Enter" (.-key event))
             (not (writes-lines? (.-target event))))
    (.preventDefault event)))
