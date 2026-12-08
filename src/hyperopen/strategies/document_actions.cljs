(ns hyperopen.strategies.document-actions
  "Pure actions for strategy documents (HO-SPEC-015 section 13.3): import
  from a file the user picks, the document editor, saving an edited or
  imported document as a new version, and export.

  A document the user supplies is read as EDN data, never evaluated. Before
  it is saved it is forced to `:origin :imported` and given the next version
  of its id, so a stored document can never shadow a shipped one, and it
  must pass `validate/validate-document`. The editor state under
  `[:strategies :ui :editor]` always carries the full text the user sees,
  the prepared document when it is valid, and every error otherwise."
  (:require [cljs.reader :as reader]
            [clojure.string :as str]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.validate :as validate]))

(def editor-path (conj contracts/ui-path :editor))
(def ^:private registry-documents-path (conj contracts/registry-path :documents))
(def ^:private selected-strategy-path (conj contracts/ui-path :selected-strategy-id))
(def ^:private persisted-path (conj contracts/ui-path :persisted?))

(def unreadable-file-message "The file could not be read.")

(defn print-document
  "The document as EDN text, the form the editor shows and export writes."
  [document]
  (binding [*print-length* nil *print-level* nil *print-meta* false]
    (pr-str document)))

(defn- parse-text
  [text]
  (try
    (let [value (reader/read-string (str text))]
      (if (map? value)
        {:document value}
        {:parse-error "A strategy document is an EDN map."}))
    (catch :default e
      {:parse-error (str "Not readable as EDN: " (or (.-message e) e))})))

(defn next-version
  "The version a saved copy of `document` gets: one above the highest stored
  version of its id, or the document's own version when the id is new."
  [state document]
  (let [existing (filter #(= (:id document) (:id %)) (sleeves/documents state))]
    (if (seq existing)
      (inc (apply max (map :version existing)))
      (let [v (:version document)]
        (if (pos-int? v) v 1)))))

(defn prepare
  "`document` as it would be stored: imported, at the next version."
  [state document]
  (assoc document :origin :imported :version (next-version state document)))

(defn editor-state
  "The editor projection for `text`: `{:kind :strategy-id :text :document
  :errors}` where `:document` is the prepared document when valid."
  [state kind strategy-id text]
  (let [{:keys [document parse-error]} (parse-text text)
        prepared (when document (prepare state document))
        errors (cond
                 parse-error [{:path [] :message parse-error}]
                 (not (keyword? (:id prepared))) [{:path [:id] :message "The document needs a keyword :id."}]
                 :else (validate/validate-document prepared))]
    {:kind kind
     :strategy-id (or strategy-id (:id prepared))
     :text (str text)
     :document (when (empty? errors) prepared)
     :errors (vec errors)}))

(defn open-editor
  "Edit the latest version of `strategy-id` as text."
  [state strategy-id]
  (let [strategy-id* (if (string? strategy-id) (keyword strategy-id) strategy-id)]
    (if-let [document (sleeves/latest-document state strategy-id*)]
      [[:effects/save editor-path (editor-state state :edit strategy-id* (print-document document))]]
      [])))

(defn import-document
  "Ask for a file. The app never fetches a strategy from a URL."
  [_state]
  [[:effects/strategies-io :pick-document-file {}]])

(defn document-picked
  "The picked file's text, or nil when it could not be read."
  [state text]
  (if (string? text)
    [[:effects/save editor-path (editor-state state :import nil text)]]
    [[:effects/save editor-path {:kind :import :strategy-id nil :text ""
                                 :document nil
                                 :errors [{:path [] :message unreadable-file-message}]}]]))

(defn set-editor-text
  [state text]
  (if-let [{:keys [kind strategy-id]} (get-in state editor-path)]
    [[:effects/save editor-path (editor-state state kind strategy-id text)]]
    []))

(defn close-editor
  [_state]
  [[:effects/save editor-path nil]])

(defn- imported-documents
  [documents]
  (into {} (filter (fn [[_ document]] (= :imported (:origin document)))) documents))

(defn save-editor
  "Store the editor's document as a new version and select its strategy.
  Only imported documents are written to storage; shipped ones come from the
  build."
  [state]
  (let [{:keys [document errors]} (get-in state editor-path)]
    (if (and document (empty? errors))
      (let [documents (assoc (get-in state registry-documents-path)
                             (contracts/document-key document) document)]
        (cond-> [[:effects/save-many [[registry-documents-path documents]
                                      [editor-path nil]
                                      [selected-strategy-path (:id document)]]]]
          (true? (get-in state persisted-path))
          (conj [:effects/strategies-io :persist-documents {:documents (imported-documents documents)}])))
      [])))

(defn export-filename
  [document]
  (str "strategy-" (name (:id document)) "-v" (:version document) ".edn"))

(defn export-document
  "Download the latest version of `strategy-id` as EDN, version and origin
  included."
  [state strategy-id]
  (let [strategy-id* (if (string? strategy-id) (keyword strategy-id) strategy-id)]
    (if-let [document (sleeves/latest-document state strategy-id*)]
      [[:effects/strategies-io :download-text {:filename (export-filename document)
                                               :text (print-document document)
                                               :mime "application/edn;charset=utf-8"}]]
      [])))

(defn error-text
  "One line for an editor error."
  [{:keys [path message]}]
  (if (seq path)
    (str (str/join " " (map pr-str path)) ": " message)
    message))
