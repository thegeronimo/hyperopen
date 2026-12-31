(ns hyperopen.release.build
  "One release of the app: its hash, when it went out and what changed. Pure.
  `hyperopen.release.page-build` reads the release that is running."
  (:require [clojure.string :as str]
            [hyperopen.utils.formatting :as formatting]))

(def ^:private missing-message
  "Build metadata unavailable")

(defn- non-blank
  [value]
  (let [text (some-> value str str/trim)]
    (when (seq text)
      text)))

(defn- raw-field
  [raw field]
  (cond
    (map? raw) (get raw field)
    (some? raw) (aget raw (name field))
    :else nil))

(defn- short-sha
  [sha]
  (when-let [text (non-blank sha)]
    (subs text 0 (min 7 (count text)))))

(defn- safe-build-token
  [value]
  (when-let [text (non-blank value)]
    (when (and (not (str/starts-with? text "<"))
               (not (re-find #"\s" text)))
      text)))

(defn- normalize-env
  [env]
  (let [env* (some-> env non-blank str/lower-case)]
    (if (#{"prod" "staging" "dev"} env*)
      env*
      "dev")))

(defn- date-ms
  [value]
  (when-let [text (non-blank value)]
    (let [ms (.getTime (js/Date. text))]
      (when (js/Number.isFinite ms)
        ms))))

(defn normalize-build
  "The release that `raw` (a map or the page's JS object) describes, or nil
  without a usable hash. `:deployed-at` is nil when the time is not known."
  [raw fallback-build-id]
  (when-let [sha (or (safe-build-token (raw-field raw :sha))
                     (safe-build-token fallback-build-id))]
    (let [deployed-at (or (non-blank (raw-field raw :deployedAt))
                          (non-blank (raw-field raw :deployed-at)))]
      {:sha sha
       :short (or (short-sha (raw-field raw :short))
                  (short-sha sha))
       :branch (or (non-blank (raw-field raw :branch)) "unknown")
       :message (or (non-blank (raw-field raw :message)) missing-message)
       :deployed-at (when (date-ms deployed-at) deployed-at)
       :env (normalize-env (raw-field raw :env))
       :region (or (non-blank (raw-field raw :region)) "global")})))

(defn development?
  [build]
  (= "dev" (:env build)))

(defn relative-time
  "How long ago the release went out, in its largest whole unit, or nil."
  [now-ms deployed-at]
  (when-let [deployed-ms (date-ms deployed-at)]
    (let [elapsed-min (max 0 (js/Math.floor (/ (- now-ms deployed-ms) 60000)))]
      (cond
        (< elapsed-min 1) "just now"
        (< elapsed-min 60) (str elapsed-min "m ago")
        (< elapsed-min 1440) (str (js/Math.floor (/ elapsed-min 60)) "h ago")
        :else (str (js/Math.floor (/ elapsed-min 1440)) "d ago")))))

(defn release-date-text
  [deployed-at]
  (when-let [deployed-ms (date-ms deployed-at)]
    (str (formatting/format-intl-date-time deployed-ms {:month "short" :day "numeric"})
         " at "
         (formatting/format-intl-date-time deployed-ms {:hour "numeric" :minute "2-digit"}))))

(defn later-release?
  "Whether `candidate` went out after `build`. False when either time is not
  known, and for the same hash deployed twice."
  [build candidate]
  (let [build-ms (date-ms (:deployed-at build))
        candidate-ms (date-ms (:deployed-at candidate))]
    (boolean (and build-ms
                  candidate-ms
                  (not= (:sha build) (:sha candidate))
                  (< build-ms candidate-ms)))))

(defn- merge-text
  "What a merge subject says apart from the names of branches, or nil."
  [subject]
  (cond
    (re-find #"^Merge (?:remote-tracking )?(?:branch|commit|tag|pull request) " subject)
    (second (re-find #": (.+)$" subject))

    (re-find #"^Merge \S+ into \S+$" subject)
    nil

    :else
    (str/replace subject #"^Merge " "")))

(defn- housekeeping?
  [subject]
  (or (= missing-message subject)
      (some? (re-find #"(?i)\[(?:skip ci|ci skip)\]" subject))
      (some? (re-find #"^(?:build|chore|ci|docs|refactor|style|test)(?:\([^)]*\))?!?: " subject))))

(defn what-changed
  "The release's commit subject as a sentence for users, or nil when it says
  nothing to them."
  [{:keys [message]}]
  (when-let [subject (non-blank message)]
    (when-not (housekeeping? subject)
      (when-let [text (some-> (merge-text subject)
                              (str/replace #"^(?:feat|fix|perf|revert)(?:\([^)]*\))?!?: " "")
                              non-blank)]
        (str (str/upper-case (subs text 0 1)) (subs text 1))))))

(defn copy-text
  [{:keys [sha env region deployed-at branch message]}]
  (str "Build: " sha "\n"
       "Env: " env " (" region ")\n"
       "Deployed: " (or deployed-at "unknown") "\n"
       "Branch: " branch "\n"
       "Message: " message))
