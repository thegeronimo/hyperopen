(ns hyperopen.strategies.application.sleeves
  "Pure sleeve helpers shared by the Strategies actions and view models
  (HO-SPEC-015 sections 8 and 9): document lookup, new sleeves with every
  parameter at its default, coercion of typed parameter text by the
  parameter's `:kind`, the account choices for a sleeve and its exposure.

  Nothing here reads a clock or performs I/O; callers pass the instant."
  (:require [clojure.string :as str]
            [hyperopen.account.context :as account-context]
            [hyperopen.strategies.contracts :as contracts]
            [hyperopen.strategies.domain.validate :as validate]
            [hyperopen.strategies.registry :as registry]
            [hyperopen.utils.parse :as parse]))

(def main-account-label "Main account")
(def no-wallet-label "No wallet connected")

(defn documents
  "Every document in the registry projection, shipped and imported."
  [state]
  (vec (vals (get-in state (conj contracts/registry-path :documents)))))

(defn latest-document
  "Highest version of the strategy `strategy-id` in the registry, or nil."
  [state strategy-id]
  (registry/document-by-id (documents state) strategy-id))

(defn sleeves
  "The sleeves map `{sleeve-id sleeve}`."
  [state]
  (or (get-in state contracts/sleeves-path) {}))

(defn sleeve
  [state sleeve-id]
  (get (sleeves state) sleeve-id))

(defn document-for-sleeve
  "The exact document version the sleeve runs, falling back to the latest
  version of its strategy when that version is no longer in the registry."
  [state sleeve]
  (when sleeve
    (or (get-in state (conj contracts/registry-path :documents
                            [(:strategy-id sleeve) (:strategy-version sleeve)]))
        (latest-document state (:strategy-id sleeve)))))

(defn default-parameters
  "Every declared parameter of `document` at its default."
  [document]
  (into {} (map (fn [[k spec]] [k (:default spec)])) (:parameters document)))

(defn sleeve-parameter-value
  "The sleeve's value for `param-key`, or the document default when unset."
  [document sleeve param-key]
  (let [params (:parameters sleeve)]
    (if (contains? params param-key)
      (get params param-key)
      (get-in document [:parameters param-key :default]))))

(defn sleeve-id-for
  [strategy-id now-ms]
  (str "sleeve-" (name strategy-id) "-" now-ms))

(defn new-sleeve
  "A paper, disarmed sleeve of `document` on the owner's main account with no
  capital allocated. A nil owner gives an empty address, which the screens
  show as a wallet still to connect."
  [document owner-address now-ms]
  {:id (sleeve-id-for (:id document) now-ms)
   :strategy-id (:id document)
   :strategy-version (:version document)
   :account {:address (or owner-address "") :kind :main :vault-address nil}
   :mode :paper
   :armed? false
   :allocated-usd 0
   :parameters (default-parameters document)
   :created-at-ms now-ms})

(defn parse-decimal
  "A finite number from typed text (or a number), else nil."
  [text]
  (cond
    (number? text) (when (js/isFinite text) text)
    (string? text) (let [n (parse/parse-localized-decimal text)]
                     (when (and (number? n) (js/isFinite n)) n))
    :else nil))

(defn- normalize-coin
  [token]
  (let [colon (str/index-of token ":")]
    (if (some? colon)
      (str (subs token 0 (inc colon)) (str/upper-case (subs token (inc colon))))
      (str/upper-case token))))

(defn parse-coin-list
  "Coins from text separated by whitespace or commas, ticker upper-cased and
  any `dex:` prefix kept as typed. A sequential value is normalized the same
  way."
  [value]
  (let [tokens (if (sequential? value)
                 (map str value)
                 (str/split (str (or value "")) #"[\s,]+"))]
    (into [] (comp (map str/trim) (remove str/blank?) (map normalize-coin) (distinct)) tokens)))

(defn coerce-parameter
  "Coerce typed `text` to the value `parameter` declares by `:kind`:
  `{:value v}` or `{:error \"plain English\"}`. Bounds are not checked here;
  the validator owns them. A coin list may be emptied only when its default
  is empty (a list of markets to leave out, not the universe itself)."
  [parameter text]
  (case (:kind parameter)
    :number (if-let [n (parse-decimal text)]
              {:value n}
              {:error (str (:label parameter) " must be a number.")})
    :boolean (cond
               (boolean? text) {:value text}
               (= "true" (some-> text str str/trim str/lower-case)) {:value true}
               (= "false" (some-> text str str/trim str/lower-case)) {:value false}
               :else {:error (str (:label parameter) " must be true or false.")})
    :coin-list (let [coins (parse-coin-list text)]
                 (if (or (seq coins) (and (sequential? (:default parameter)) (empty? (:default parameter))))
                   {:value coins}
                   {:error (str (:label parameter) " needs at least one market.")}))
    {:error (str (:label parameter) " cannot be edited here.")}))

(defn format-parameter-value
  "Text a settings input shows for a stored parameter value."
  [parameter value]
  (case (:kind parameter)
    :coin-list (str/join ", " value)
    (if (nil? value) "" (str value))))

(defn- subaccount-options
  [state]
  (->> (get-in state [:account-context :subaccounts :rows])
       (keep (fn [row]
               (when-let [address (account-context/normalize-address (:sub-account-user row))]
                 {:address address
                  :label (or (not-empty (some-> (:name row) str str/trim)) address)
                  :kind :subaccount})))
       (sort-by (comp str/lower-case :label))
       vec))

(defn sleeve-account-options
  "Accounts a sleeve may trade from: the connected owner first as the main
  account, then its subaccounts by name. Empty without a wallet."
  [state]
  (if-let [owner (account-context/owner-address state)]
    (into [{:address owner :label main-account-label :kind :main}] (subaccount-options state))
    []))

(defn account-for-address
  "The sleeve `:account` for `address` when it is the owner or one of its
  subaccounts, else nil."
  [state address]
  (let [address* (account-context/normalize-address address)
        option (when address* (some #(when (= address* (:address %)) %) (sleeve-account-options state)))]
    (case (:kind option)
      :main {:address address* :kind :main :vault-address nil}
      :subaccount {:address address* :kind :subaccount :vault-address address*}
      nil)))

(defn- short-address
  [address]
  (if (> (count address) 12)
    (str (subs address 0 6) "…" (subs address (- (count address) 4)))
    address))

(defn account-label
  "Human label for the sleeve's account."
  [state sleeve]
  (let [address (get-in sleeve [:account :address])]
    (if (str/blank? address)
      no-wallet-label
      (or (some #(when (= (account-context/normalize-address address) (:address %)) (:label %))
                (sleeve-account-options state))
          (if (= :main (get-in sleeve [:account :kind]))
            (str main-account-label " " (short-address address))
            (short-address address))))))

(defn run-account
  "The account `run` trades on: the one it was approved on, or the sleeve's
  for a run that is not approved yet or was stored without one."
  [sleeve run]
  (or (:account run) (:account sleeve)))

(defn effective-equity
  "Equity the sleeve sizes against: its allocated capital."
  [sleeve]
  (or (:allocated-usd sleeve) 0))

(defn gross-usd
  "Gross exposure at the sleeve's allocated equity and leverage."
  [sleeve]
  (contracts/sleeve-gross-usd sleeve (effective-equity sleeve)))

(defn can-arm?
  "A sleeve arms only with capital allocated; a live sleeve also needs an
  account address. Paper runs read public data only."
  [sleeve]
  (boolean (and (pos? (or (:allocated-usd sleeve) 0))
                (or (not= :live (:mode sleeve))
                    (not (str/blank? (get-in sleeve [:account :address])))))))

(declare current-run)

(defn- run-in-progress?
  "True when the sleeve has a run that has done a step and not finished: its
  document must not change under it."
  [state sleeve]
  (when-let [run (current-run state (:id sleeve))]
    (boolean (seq (:steps-done run)))))

(defn upgraded-sleeve
  "`sleeve` moved onto the latest shipped version of its strategy, or nil
  when nothing changes: it already runs that version, its document is not
  shipped, or it has a run in progress (it moves at a later load, once that
  run has finished). The sleeve stores every parameter, so a stored value
  equal to the old version's default takes the new default, a value the
  user changed is kept when the new version declares that parameter and
  accepts the value, and parameters the new version no longer declares are
  dropped once `registry/parameter-carryovers` has carried a changed value
  into the parameter that replaced it."
  [state sleeve]
  (let [documents (get-in state (conj contracts/registry-path :documents))
        current (get documents [(:strategy-id sleeve) (:strategy-version sleeve)])
        shipped (filter #(and (= (:strategy-id sleeve) (:id %)) (= :shipped (:origin %))) (vals documents))
        latest (when (seq shipped) (apply max-key :version shipped))]
    (when (and latest current
               (= :shipped (:origin current))
               (< (:version current) (:version latest))
               (not (run-in-progress? state sleeve)))
      (let [old-defaults (default-parameters current)
            accepted? (fn [k value]
                        (and (get-in latest [:parameters k])
                             (nil? (validate/validate-parameters latest {k value}))))
            kept (into {}
                       (filter (fn [[k value]] (and (not= value (get old-defaults k)) (accepted? k value))))
                       (:parameters sleeve))
            carry (get registry/parameter-carryovers [(:id current) (:version current)])
            carried (into {}
                          (filter (fn [[k value]] (accepted? k value)))
                          (when carry (carry (:parameters sleeve))))]
        (assoc sleeve
               :strategy-version (:version latest)
               :parameters (merge (default-parameters latest) kept carried))))))

(defn upgrade-sleeves
  "`{:sleeves {id sleeve} :upgraded [id ...]}` with every sleeve that can move
  to its strategy's latest shipped version moved (see `upgraded-sleeve`)."
  [state sleeves]
  (reduce (fn [acc [id sleeve]]
            (if-let [upgraded (upgraded-sleeve state sleeve)]
              (-> acc
                  (assoc-in [:sleeves id] upgraded)
                  (update :upgraded conj id))
              acc))
          {:sleeves sleeves :upgraded []}
          sleeves))

(defn paper-run-completed?
  "True when some reconciled paper run exists for the exact document version
  the sleeve runs."
  [state sleeve]
  (boolean (some #(and (= (:strategy-id sleeve) (:strategy-id %))
                       (= (:strategy-version sleeve) (:strategy-version %))
                       (= :paper (:provenance %))
                       (= :reconciled (:state %)))
                 (vals (get-in state contracts/runs-path)))))

(defn live-eligible?
  "A sleeve may place live orders on a shipped document at once; on an
  imported or edited document only after one completed paper run of that
  version (HO-SPEC-015 section 13.3). The exact version must be in the
  registry: a fallback to another version never goes live."
  [state sleeve]
  (let [document (get-in state (conj contracts/registry-path :documents
                                     [(:strategy-id sleeve) (:strategy-version sleeve)]))]
    (and (some? document)
         (or (= :shipped (:origin document))
             (paper-run-completed? state sleeve)))))

(def live-needs-paper-run-message
  "Live needs one completed paper run of this imported document version first.")

(defn sleeves-for-strategy
  "Sleeves of `strategy-id`, oldest first."
  [state strategy-id]
  (->> (vals (sleeves state))
       (filter #(= strategy-id (:strategy-id %)))
       (sort-by (juxt :created-at-ms :id))
       vec))

(defn current-run
  "The sleeve's latest run that has not finished, or nil."
  [state sleeve-id]
  (->> (vals (get-in state contracts/runs-path))
       (filter #(and (= sleeve-id (:sleeve-id %))
                     (not (contracts/terminal-run-state? (:state %)))))
       (sort-by (juxt :cycle-start-ms :id))
       last))

(defn open-account-label
  "Label of the account the sleeve trades on now: that of its open run, else
  its own."
  [state sleeve]
  (account-label state {:account (run-account sleeve (current-run state (:id sleeve)))}))

(defn last-finished-run
  "The sleeve's latest run in a terminal state, or nil."
  [state sleeve-id]
  (->> (vals (get-in state contracts/runs-path))
       (filter #(and (= sleeve-id (:sleeve-id %))
                     (contracts/terminal-run-state? (:state %))))
       (sort-by (juxt :cycle-start-ms :id))
       last))

(defn removable?
  "A sleeve can be removed while it is paused and has no run in progress: only
  the sleeve closes the positions of its run."
  [state sleeve]
  (and (not (:armed? sleeve))
       (nil? (current-run state (:id sleeve)))))

(defn- disconnected?
  "True for a live run on an account that is not among the connected ones."
  [state sleeve run]
  (and (= :live (:provenance run))
       (nil? (account-for-address state (:address (run-account sleeve run))))))

(defn remove-refusal
  "Why the sleeve cannot be removed now and what to do first, or nil."
  [state sleeve]
  (let [run (current-run state (:id sleeve))]
    (cond
      (removable? state sleeve) nil
      (nil? run) "Pause the sleeve before you remove it."
      (= :flat (:state run)) "This run has closed its positions and waits for its result. Arm the sleeve until the run has ended, then remove the sleeve."
      (disconnected? state sleeve run)
      (str "This run is still open and may hold positions on " (account-label state {:account (run-account sleeve run)})
           ". Connect that account, press Flatten and wait until the run has ended, then remove the sleeve.")
      :else "This run is still open and may hold positions. Press Flatten and wait until the run has ended, then remove the sleeve.")))
