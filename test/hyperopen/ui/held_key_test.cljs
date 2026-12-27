(ns hyperopen.ui.held-key-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [hyperopen.ui.held-key :as held-key]
            [hyperopen.views.app-view :as app-view]))

(defn- still-does-something?
  "Whether the browser goes on with a key press, for a button clicks it, after the page has
  seen it."
  [event target]
  (let [prevented? (atom false)
        event* (js/Object.assign #js {:target target
                                      :preventDefault #(reset! prevented? true)}
                                 (clj->js event))]
    (held-key/press-once! event*)
    (not @prevented?)))

(def ^:private button #js {:tagName "BUTTON"})
(def ^:private text-field #js {:tagName "INPUT"})
(def ^:private text-area #js {:tagName "TEXTAREA"})
(def ^:private rich-text #js {:tagName "DIV" :isContentEditable true})

(deftest a-held-enter-key-presses-once-test
  (doseq [[title event target goes-on?]
          [["Enter" {:key "Enter" :repeat false} button true]
           ["Enter, held" {:key "Enter" :repeat true} button false]
           ["Enter, held in a field" {:key "Enter" :repeat true} text-field false]
           ["Enter, held in a text" {:key "Enter" :repeat true} text-area true]
           ["Enter, held in a rich text" {:key "Enter" :repeat true} rich-text true]
           ["Enter, held on nothing" {:key "Enter" :repeat true} nil false]
           ["an arrow, held" {:key "ArrowDown" :repeat true} button true]
           ["a digit, held" {:key "1" :repeat true} text-field true]
           ["Space, held" {:key " " :repeat true} button true]]]
    (testing title
      (is (= goes-on? (still-does-something? event target))))))

(deftest the-whole-page-hears-a-held-key-before-a-dialog-can-stop-it-test
  (doseq [path ["/portfolio" "/vaults" "/staking"]]
    (let [[_ attrs] (app-view/app-view {:router {:path path}})]
      (is (= {:replicant.event/handler held-key/press-once!
              :replicant.event/capture true}
             (get-in attrs [:on :keydown]))
          path))))
