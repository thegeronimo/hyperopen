(ns hyperopen.strategies.actions
  "Strategies action handlers for paper mode (HO-SPEC-015 sections 8 and 9,
  Release S0): the `/strategies` route family, strategy and sleeve
  selection, sleeve creation and removal, the sleeve's account, mode,
  allocation and arming, parameter drafts committed through the document
  validator, and the development clock.

  Pure: each handler returns effects, projection writes first and at most one
  `[:effects/strategies-io op params]` last. Nothing here signs or places an
  order; a sleeve set to `:live` is only ever placed by Milestone 4 behind
  the strategies execution gate.

  Storage is written only after the persisted sleeves were loaded
  (`[:strategies :ui :persisted?]`), and a write names only what changed; a
  sleeve added before the load is persisted when the load is applied."
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.strategies.application.sleeves :as sleeves]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.settings :as settings]
            [hyperopen.strategies.domain.validate :as validate]))

(def canonical-route "/strategies")

(def ^:private registry-documents-path (conj contracts/registry-path :documents))
(def ^:private selected-strategy-path (conj contracts/ui-path :selected-strategy-id))
(def ^:private selected-sleeve-path (conj contracts/ui-path :selected-sleeve-id))
(def ^:private settings-open-path (conj contracts/ui-path :settings-open?))
(def ^:private drafts-path (conj contracts/ui-path :parameter-drafts))
(def ^:private errors-path (conj contracts/ui-path :parameter-errors))
(def ^:private persisted-path (conj contracts/ui-path :persisted?))
(def ^:private load-error-path (conj contracts/ui-path :load-error))

(defn now-ms
  "The instant actions act at: the development clock when set, else
  `fallback-ms`, else the system clock. The only clock read in Strategies
  application code."
  ([state] (now-ms state nil))
  ([state fallback-ms]
   (or (get-in state contracts/dev-clock-path)
       fallback-ms
       (js/Date.now))))

(defn- path-without-query
  [path]
  (-> (str (or path "")) (str/split #"[?#]" 2) first str/trim))

(defn- trim-trailing-slashes
  [path]
  (loop [p path]
    (if (and (> (count p) 1) (str/ends-with? p "/"))
      (recur (subs p 0 (dec (count p))))
      p)))

(defn normalize-route-path
  [path]
  (trim-trailing-slashes (path-without-query path)))

(defn- decode-segment
  [segment]
  (try (js/decodeURIComponent segment) (catch :default _ segment)))

(defn parse-strategies-route
  "`{:kind :home}`, `{:kind :strategy :strategy-id kw}`,
  `{:kind :run :strategy-id kw :run-id s}` or `{:kind :other}`. The section
  and strategy id are case-insensitive; a run id is kept as given."
  [path]
  (let [segments (vec (remove str/blank? (str/split (normalize-route-path path) #"/")))
        [section strategy runs run-id & more] segments
        strategy-id (some-> strategy str/lower-case not-empty keyword)]
    (cond
      (not= "strategies" (some-> section str/lower-case)) {:kind :other}
      (= 1 (count segments)) {:kind :home}
      (= 2 (count segments)) {:kind :strategy :strategy-id strategy-id}
      (and (= 4 (count segments)) (empty? more) (= "runs" (str/lower-case runs)))
      {:kind :run :strategy-id strategy-id :run-id (decode-segment run-id)}
      :else {:kind :other})))

(defn strategies-route?
  [path]
  (not= :other (:kind (parse-strategies-route path))))

(defn strategy-path
  [strategy-id]
  (str canonical-route "/" (name strategy-id)))

(defn run-path
  [strategy-id run-id]
  (str (strategy-path strategy-id) "/runs/" (js/encodeURIComponent (str run-id))))

(defn- persisted?
  [state]
  (true? (get-in state persisted-path)))

(defn- persist-effects
  "The io effect persisting what `sleeves-map` changes, or none before the
  stored sleeves were loaded."
  [state sleeves-map]
  (if (persisted? state)
    [[:effects/strategies-io :persist-sleeves (settings/changes (sleeves/sleeves state) sleeves-map)]]
    []))

(defn- save-sleeve-effects
  "Write `sleeve` into the projection and persist what changed."
  ([state sleeve] (save-sleeve-effects state sleeve []))
  ([state sleeve extra-path-values]
   (let [all (assoc (sleeves/sleeves state) (:id sleeve) sleeve)]
     (into [[:effects/save-many (into [[contracts/sleeves-path all]] extra-path-values)]]
           (persist-effects state all)))))

(defn- strategy-ids
  [state]
  (into (sorted-set) (map :id) (sleeves/documents state)))

(defn- route-selection
  [state {:keys [kind strategy-id run-id]}]
  (case kind
    :home (let [ids (strategy-ids state)]
            (when (= 1 (count ids)) {:strategy-id (first ids)}))
    :strategy {:strategy-id strategy-id}
    :run {:strategy-id strategy-id
          :sleeve-id (get-in state (conj contracts/runs-path run-id :sleeve-id))}
    nil))

(defn load-strategies-route
  "Select the strategy (and, for a run route, its sleeve) named by `path`,
  then load the stored sleeves and documents once."
  [state path]
  (let [route (parse-strategies-route path)]
    (if (= :other (:kind route))
      []
      (let [{:keys [strategy-id sleeve-id]} (route-selection state route)
            writes (cond-> []
                     strategy-id (conj [selected-strategy-path strategy-id])
                     sleeve-id (conj [selected-sleeve-path sleeve-id]))]
        (cond-> []
          (seq writes) (conj [:effects/save-many writes])
          (not (persisted? state)) (conj [:effects/strategies-io :load-persisted {}]))))))

(defn select-strategy
  "Select `strategy-id`, keeping the selected sleeve only when it runs it."
  [state strategy-id]
  (let [selected (sleeves/sleeve state (get-in state selected-sleeve-path))]
    [[:effects/save-many (cond-> [[selected-strategy-path strategy-id]]
                           (and selected (not= strategy-id (:strategy-id selected)))
                           (conj [selected-sleeve-path nil]))]]))

(defn select-sleeve
  [state sleeve-id]
  (if-let [sleeve (sleeves/sleeve state sleeve-id)]
    [[:effects/save-many [[selected-sleeve-path sleeve-id]
                          [selected-strategy-path (:strategy-id sleeve)]]]]
    []))

(defn set-settings-open
  [_state open?]
  [[:effects/save settings-open-path (boolean open?)]])

(defn add-sleeve
  "A paper, disarmed sleeve of the latest version of `strategy-id` on the
  connected owner's main account, selected with its settings open."
  [state strategy-id now-ms]
  (if-let [document (sleeves/latest-document state strategy-id)]
    (let [sleeve (sleeves/new-sleeve document (account-context/owner-address state) now-ms)]
      (save-sleeve-effects state sleeve [[selected-strategy-path strategy-id]
                                         [selected-sleeve-path (:id sleeve)]
                                         [settings-open-path true]]))
    []))

(defn- nested-write
  "A path-value that sets `[sleeve-id k]` inside the map at `map-path`. State
  paths hold keywords only, so sleeve ids never appear in a path."
  [state map-path sleeve-id k value]
  [map-path (assoc-in (get-in state map-path) [sleeve-id k] value)])

(defn- error-write [state sleeve-id k value] (nested-write state errors-path sleeve-id k value))

(defn- forget-sleeve
  [state sleeve-id]
  (let [remaining (dissoc (sleeves/sleeves state) sleeve-id)
        selected? (= sleeve-id (get-in state selected-sleeve-path))]
    (into [[:effects/save-many (cond-> [[contracts/sleeves-path remaining]
                                        [drafts-path (dissoc (get-in state drafts-path) sleeve-id)]
                                        [errors-path (dissoc (get-in state errors-path) sleeve-id)]]
                                 selected? (conj [selected-sleeve-path nil]
                                                 [settings-open-path false]))]]
          (persist-effects state remaining))))

(defn remove-sleeve
  "Forget the sleeve. While it is armed or has a run in progress it stays, and
  the reason is recorded under `:remove`."
  [state sleeve-id]
  (if-let [sleeve (sleeves/sleeve state sleeve-id)]
    (if-let [refusal (sleeves/remove-refusal state sleeve)]
      [[:effects/save-many [(error-write state sleeve-id :remove refusal)]]]
      (forget-sleeve state sleeve-id))
    []))

(defn- update-sleeve
  [state sleeve-id f]
  (if-let [sleeve (sleeves/sleeve state sleeve-id)]
    (save-sleeve-effects state (f sleeve))
    []))

(defn dismiss-attention
  "Mark one mailbox entry of the sleeve's runs as read; the marks live on the
  sleeve so a finished run is never committed again for it."
  [state sleeve-id entry-id]
  (let [run-ids (set (keys (get-in state contracts/runs-path)))
        of-a-run? (fn [id] (some #(str/starts-with? id (str % "/")) run-ids))]
    (update-sleeve state sleeve-id
                   #(assoc % :attention-read-ids (into #{(str entry-id)} (filter of-a-run?) (:attention-read-ids %))))))

(defn set-inbox-open
  [_state open?]
  [[:effects/save [:header-ui :strategies-inbox-open?] (true? open?)]])

(defn set-sleeve-account
  "Move the sleeve to the owner's main account or one of its subaccounts.
  Any other address is ignored."
  [state sleeve-id address]
  (if-let [account (sleeves/account-for-address state address)]
    (update-sleeve state sleeve-id #(assoc % :account account))
    []))

(defn- mode-error-write
  [state sleeve-id value]
  (nested-write state errors-path sleeve-id :mode value))

(defn set-sleeve-mode
  "`:paper` or `:live`. Live on an imported document version is refused,
  with a message under the mode control, until that version has one
  completed paper run; placement itself stays behind the execution gate."
  [state sleeve-id mode]
  (let [mode* (if (string? mode) (keyword (str/lower-case (str/trim mode))) mode)
        sleeve (sleeves/sleeve state sleeve-id)]
    (cond
      (or (nil? sleeve) (not (contains? contracts/sleeve-modes mode*))) []
      (and (= :live mode*) (not (sleeves/live-eligible? state sleeve)))
      [[:effects/save-many [(mode-error-write state sleeve-id sleeves/live-needs-paper-run-message)]]]
      :else
      (into [[:effects/save-many [(mode-error-write state sleeve-id nil)]]]
            (update-sleeve state sleeve-id #(assoc % :mode mode*))))))

(defn- draft-write [state sleeve-id k value] (nested-write state drafts-path sleeve-id k value))
(defn- draft-path [sleeve-id k] (conj drafts-path sleeve-id k))

(defn set-sleeve-allocated
  "Allocate capital from typed text: a decimal of zero or more. Invalid text
  records an error under `:allocated-usd` and changes nothing else."
  [state sleeve-id text]
  (if-let [sleeve (sleeves/sleeve state sleeve-id)]
    (let [amount (sleeves/parse-decimal text)]
      (if (and amount (not (neg? amount)))
        (save-sleeve-effects state (assoc sleeve :allocated-usd amount)
                             [(error-write state sleeve-id :allocated-usd nil)])
        [[:effects/save-many [(error-write state sleeve-id :allocated-usd
                                           "Allocated capital must be a dollar amount of zero or more.")]]]))
    []))

(defn set-sleeve-armed
  "Arm or pause the sleeve. Arming needs capital allocated and an account."
  [state sleeve-id armed?]
  (let [sleeve (sleeves/sleeve state sleeve-id)]
    (if (and sleeve (or (not armed?) (sleeves/can-arm? sleeve)))
      (save-sleeve-effects state (assoc sleeve :armed? (boolean armed?)))
      [])))

(defn set-sleeve-parameter-draft
  [state sleeve-id param-key text]
  (if (sleeves/sleeve state sleeve-id)
    [[:effects/save-many [(draft-write state sleeve-id param-key text)]]]
    []))

(defn- labelled-message
  [parameter param-key message]
  (str/replace message (str "Parameter " (pr-str param-key)) (:label parameter)))

(defn- validation-message
  [document parameter param-key params]
  (let [errors (validate/validate-parameters document params)
        own (some #(when (= [param-key] (:path %)) %) errors)]
    (some->> (or own (first errors)) :message (labelled-message parameter param-key))))

(defn- commit-parameter-value
  "Validate `value` for `param-key` against the sleeve's document and either
  record the error (keeping the draft) or store it, clear the draft and
  persist."
  [state sleeve document param-key value]
  (let [parameter (get-in document [:parameters param-key])
        sleeve-id (:id sleeve)
        params (assoc (merge (sleeves/default-parameters document) (:parameters sleeve)) param-key value)]
    (if-let [message (validation-message document parameter param-key params)]
      [[:effects/save-many [(error-write state sleeve-id param-key message)]]]
      (save-sleeve-effects state (assoc-in sleeve [:parameters param-key] value)
                           [(draft-write state sleeve-id param-key nil)
                            (error-write state sleeve-id param-key nil)]))))

(defn commit-sleeve-parameter
  "Coerce the typed draft by the parameter's kind, validate it with the rest
  of the sleeve's parameters, then store and persist it."
  [state sleeve-id param-key]
  (let [sleeve (sleeves/sleeve state sleeve-id)
        document (sleeves/document-for-sleeve state sleeve)
        parameter (get-in document [:parameters param-key])
        draft (get-in state (draft-path sleeve-id param-key))]
    (cond
      (or (nil? sleeve) (nil? parameter) (nil? draft)) []
      :else (let [{:keys [value error]} (sleeves/coerce-parameter parameter draft)]
              (if error
                [[:effects/save-many [(error-write state sleeve-id param-key error)]]]
                (commit-parameter-value state sleeve document param-key value))))))

(defn toggle-sleeve-parameter
  "Flip a `:boolean` parameter and persist."
  [state sleeve-id param-key]
  (let [sleeve (sleeves/sleeve state sleeve-id)
        document (sleeves/document-for-sleeve state sleeve)
        parameter (get-in document [:parameters param-key])]
    (if (and sleeve (= :boolean (:kind parameter)))
      (commit-parameter-value state sleeve document param-key
                              (not (true? (sleeves/sleeve-parameter-value document sleeve param-key))))
      [])))

(defn set-dev-clock*
  "Set or clear the development clock when `debug?`; otherwise nothing."
  [debug? _state ms]
  (if (and debug? (or (nil? ms) (and (number? ms) (js/isFinite ms))))
    [[:effects/save contracts/dev-clock-path ms]]
    []))

(defn set-dev-clock
  "Development builds only: pin the Strategies clock to `ms`, or nil to
  follow the system clock."
  [state ms]
  (set-dev-clock* ^boolean goog.DEBUG state ms))

(defn apply-persisted
  "Merge stored documents into the registry and the stored sleeves under any
  created before the load, and mark storage as loaded. A stored document is
  always imported, whatever its row says, and the build's documents win over
  stored ones of the same key, so storage can never shadow a shipped
  document. Sleeves created before the load are persisted now. A sleeve on
  an older shipped version of its strategy moves to the latest one when it
  has no run in progress (`sleeves/upgrade-sleeves`) and is persisted.
  Unreadable stored records are reported as the load error."
  [state {:keys [sleeves documents runs unreadable]}]
  (let [current (sleeves/sleeves state)
        stored (or sleeves {})
        stored-documents (into {} (map (fn [[k document]] [k (assoc document :origin :imported)])) documents)
        registry (merge stored-documents (get-in state registry-documents-path))
        all-runs (merge (or runs {}) (get-in state contracts/runs-path))
        {merged :sleeves upgraded :upgraded}
        (sleeves/upgrade-sleeves (-> state
                                     (assoc-in registry-documents-path registry)
                                     (assoc-in contracts/runs-path all-runs))
                                 (merge stored current))
        unsaved? (or (seq (remove #(contains? stored %) (keys current)))
                     (seq upgraded))]
    (cond-> [[:effects/save-many
              [[registry-documents-path registry]
               [contracts/sleeves-path merged]
               [contracts/runs-path all-runs]
               [persisted-path true]
               [load-error-path (when (seq unreadable)
                                  (str (count unreadable) " stored Strategies record(s) could not be read."))]]]]
      unsaved? (conj [:effects/strategies-io :persist-sleeves (settings/changes stored merged)]))))

(defn apply-persisted-error
  "Record why stored sleeves could not be loaded. Storage stays unwritten so
  an unreadable store is never overwritten."
  [_state message]
  [[:effects/save load-error-path (str message)]])
