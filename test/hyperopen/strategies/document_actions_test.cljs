(ns hyperopen.strategies.document-actions-test
  (:require [cljs.reader :as reader]
            [cljs.test :refer-macros [deftest is testing]]
            [clojure.string :as str]
            [hyperopen.strategies.actions :as actions]
            [hyperopen.strategies.application.editor-model :as editor-model]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.document-actions :as document-actions]
            [hyperopen.strategies.domain.cycle :as cycle]
            [hyperopen.strategies.fixtures :as fx]
            [hyperopen.strategies.run-actions :as run-actions]))

(def coins ["xyz:A" "xyz:B" "xyz:C" "xyz:D"])

(def sleeve
  {:id "sleeve-1"
   :strategy-id (:id fx/document)
   :strategy-version (:version fx/document)
   :account {:address "0xabc" :kind :main :vault-address nil}
   :mode :paper
   :armed? true
   :allocated-usd 100000
   :parameters (assoc fx/worked-example-parameters :margin-ceiling-fraction 1 :assumed-cost-bps 4)
   :created-at-ms 1})

(def markets
  (into {} (map (fn [coin] [coin {:coin coin :dex "xyz" :sz-decimals 3 :max-leverage 10
                                  :only-isolated? false :delisted? false}])) coins))

(defn- snapshots [mids]
  (into {} (map (fn [[coin mid]] [coin {:mid mid :bid (- mid 0.01) :ask (+ mid 0.01)
                                        :ask-depth-within-bps 1000000 :bid-depth-within-bps 1000000
                                        :last-trade-age-ms 1000}])) mids))

(def anchor (- (:friday-16-00 fx/january) (* 4 86400000) (* 16 3600000)))

(defn- run-with-snapshots []
  (let [{:keys [friday-16-00 saturday-11-00]} fx/january
        steps (into {} (map (juxt :id identity)) (cycle/timed-steps (:schedule fx/document) anchor))
        run (cycle/new-run fx/document sleeve anchor :paper)
        run (cycle/apply-step fx/document sleeve run (:reference steps)
                              {:markets markets :snapshots (snapshots (zipmap coins [100.0 100.0 100.0 100.0])) :provenance :live}
                              friday-16-00)]
    (cycle/apply-step fx/document sleeve run (:signal steps)
                      {:markets markets :snapshots (snapshots (zipmap coins [102.0 100.5 99.5 98.0])) :provenance :live}
                      saturday-11-00)))

(def base-state
  {:strategies {:registry {:documents {(contracts/document-key fx/document) fx/document}}
                :sleeves {"sleeve-1" sleeve}
                :runs {}
                :ui {:persisted? true :parameter-errors {}}}})

(defn- apply-saves
  "Apply `:effects/save` and `:effects/save-many` writes to `state`."
  [state effects]
  (reduce (fn [s [effect & args]]
            (case effect
              :effects/save (assoc-in s (first args) (second args))
              :effects/save-many (reduce (fn [s* [path v]] (assoc-in s* path v)) s (first args))
              s))
          state
          effects))

(deftest export-round-trip-with-a-changed-slippage-cap-test
  (let [[[_ op params]] (document-actions/export-document base-state (:id fx/document))
        exported (:text params)
        edited (str/replace exported ":default 10, :min 1, :max 100" ":default 25, :min 1, :max 100")]
    (is (= :download-text op))
    (is (= "strategy-weekend-reversal-v1.edn" (:filename params)))
    (is (= fx/document (reader/read-string exported)) "export is the whole document, version and origin included")
    (is (not= exported edited) "the slippage cap default was changed in the text")
    (testing "importing the edited text yields a valid new imported version"
      (let [state (apply-saves base-state (document-actions/document-picked base-state edited))
            editor (get-in state document-actions/editor-path)]
        (is (= :import (:kind editor)))
        (is (empty? (:errors editor)) (pr-str (:errors editor)))
        (is (= 2 (get-in editor [:document :version])))
        (is (= :imported (get-in editor [:document :origin])))
        (is (= 25 (get-in editor [:document :parameters :slippage-cap-bps :default])))
        (testing "the preview on the stored snapshots matches the shipped document's targets"
          (let [run (run-with-snapshots)
                state* (assoc-in state [:strategies :runs (:id run)] run)
                model (editor-model/editor-model state*)
                shipped (into {} (map (juxt :coin :target-usd)) (:signal-table run))
                previewed (into {} (map (juxt :coin :target-usd)) (get-in model [:preview :rows]))]
            (is (true? (:valid? model)))
            (is (= (:id run) (get-in model [:preview :source-run-id])))
            (is (= 4 (get-in model [:preview :total])))
            (is (= shipped previewed))
            (is (re-find #"v2" (:save-label model)))))
        (testing "saving stores the new version, selects it and persists only imported documents"
          (let [effects (document-actions/save-editor state)
                state* (apply-saves state effects)
                io (last effects)]
            (is (= [(:id fx/document) 2] (contracts/document-key (get-in state* [:strategies :registry :documents [(:id fx/document) 2]]))))
            (is (= 2 (count (get-in state* [:strategies :registry :documents]))) "the shipped version stays")
            (is (nil? (get-in state* document-actions/editor-path)))
            (is (= (:id fx/document) (get-in state* [:strategies :ui :selected-strategy-id])))
            (is (= :persist-documents (second io)))
            (is (= [[(:id fx/document) 2]] (keys (get-in io [2 :documents]))))
            (testing "a second import of the same id takes version 3"
              (is (= 3 (get-in (apply-saves state* (document-actions/document-picked state* edited))
                               (conj document-actions/editor-path :document :version)))))))))))

(deftest import-errors-test
  (testing "unreadable file"
    (let [editor (get-in (apply-saves base-state (document-actions/document-picked base-state nil)) document-actions/editor-path)]
      (is (= [document-actions/unreadable-file-message] (map :message (:errors editor))))
      (is (nil? (:document editor)))))
  (testing "not EDN, not a map, missing keys"
    (doseq [text ["{:id" "[1 2 3]" "{:id :x :name \"x\"}"]]
      (let [editor (get-in (apply-saves base-state (document-actions/document-picked base-state text)) document-actions/editor-path)]
        (is (seq (:errors editor)) text)
        (is (nil? (:document editor)) text))))
  (testing "a bad expression is reported with its path, and saving does nothing"
    (let [text (document-actions/print-document (assoc-in fx/document [:targets :score] [:sqrt 1]))
          state (apply-saves base-state (document-actions/document-picked base-state text))
          errors (get-in state (conj document-actions/editor-path :errors))]
      (is (seq errors))
      (is (some #(re-find #"targets" (document-actions/error-text %)) errors))
      (is (= [] (document-actions/save-editor state)))))
  (testing "origin and version in the file are overridden"
    (let [text (document-actions/print-document (assoc fx/document :origin :shipped :version 1))
          document (get-in (apply-saves base-state (document-actions/document-picked base-state text))
                           (conj document-actions/editor-path :document))]
      (is (= :imported (:origin document)))
      (is (= 2 (:version document)))))
  (testing "a new id keeps its own version"
    (let [text (document-actions/print-document (assoc fx/document :id :another-rule :version 7))
          document (get-in (apply-saves base-state (document-actions/document-picked base-state text))
                           (conj document-actions/editor-path :document))]
      (is (= 7 (:version document))))))

(deftest open-and-edit-test
  (let [state (apply-saves base-state (document-actions/open-editor base-state "weekend-reversal"))
        editor (get-in state document-actions/editor-path)]
    (is (= :edit (:kind editor)))
    (is (= (document-actions/print-document fx/document) (:text editor)))
    (is (= 2 (get-in editor [:document :version])))
    (testing "typing re-validates"
      (let [state* (apply-saves state (document-actions/set-editor-text state "{:id"))]
        (is (seq (get-in state* (conj document-actions/editor-path :errors))))
        (is (= "{:id" (get-in state* (conj document-actions/editor-path :text))))))
    (testing "cancel closes"
      (is (nil? (get-in (apply-saves state (document-actions/close-editor state)) document-actions/editor-path))))
    (is (= [] (document-actions/open-editor base-state :nope)))
    (is (= [] (document-actions/set-editor-text base-state "x")) "no editor open")))

(deftest live-needs-a-paper-run-of-an-imported-version-test
  (let [imported (assoc fx/document :origin :imported :version 2)
        state (-> base-state
                  (assoc-in [:strategies :registry :documents (contracts/document-key imported)] imported)
                  (assoc-in [:strategies :sleeves "sleeve-2"] (assoc sleeve :id "sleeve-2" :strategy-version 2)))]
    (testing "a shipped version goes live at once"
      (let [effects (actions/set-sleeve-mode state "sleeve-1" :live)]
        (is (= :live (get-in (apply-saves state effects) [:strategies :sleeves "sleeve-1" :mode])))
        (is (nil? (get-in (apply-saves state effects) [:strategies :ui :parameter-errors "sleeve-1" :mode])))))
    (testing "an imported version is refused until a paper run has reconciled"
      (let [effects (actions/set-sleeve-mode state "sleeve-2" :live)
            state* (apply-saves state effects)]
        (is (= :paper (get-in state* [:strategies :sleeves "sleeve-2" :mode])))
        (is (= "Live needs one completed paper run of this imported document version first."
               (get-in state* [:strategies :ui :parameter-errors "sleeve-2" :mode])))
        (is (= :paper (run-actions/provenance-for state (assoc sleeve :id "sleeve-2" :strategy-version 2 :mode :live)))
            "a stored live sleeve on an ineligible version still runs paper")))
    (testing "after one reconciled paper run of that version"
      (let [paper-run {:id "run-sleeve-2-2026-W40" :sleeve-id "sleeve-2" :strategy-id (:id fx/document) :strategy-version 2
                       :provenance :paper :state :reconciled :cycle-id "2026-W40" :cycle-start-ms 0}
            state* (assoc-in state [:strategies :runs (:id paper-run)] paper-run)
            after (apply-saves state* (actions/set-sleeve-mode state* "sleeve-2" :live))]
        (is (= :live (get-in after [:strategies :sleeves "sleeve-2" :mode])))
        (is (= :live (run-actions/provenance-for state* (assoc sleeve :id "sleeve-2" :strategy-version 2 :mode :live))))))))
