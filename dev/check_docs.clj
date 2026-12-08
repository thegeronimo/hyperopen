#!/usr/bin/env bb

(ns dev.check-docs
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]))

(def default-required-files
  ["AGENTS.md"])

(def default-governed-explicit
  ["AGENTS.md"])

(def default-governed-dirs
  [])

(def default-index-rules
  [])

(def default-active-exec-plan-dir
  "docs/exec-plans/active")

(def default-work-tracking-policy-files
  ["AGENTS.md"
   "docs/qa/agent-first-ui-manual-exceptions.md"])

(def default-entry-docs
  ["AGENTS.md"
   "CLAUDE.md"])

(def default-machine-path-scope
  {:flat-markdown-dirs ["" "docs"]
   :markdown-dirs []
   :all-file-dirs [".agents" ".codex"]
   :named-file-roots [{:dir "src" :file-name "BOUNDARY.md"}]})

(def default-skills-dir
  ".agents/skills")

(def default-reference-prefixes
  ["src/" "test/" "dev/" "tools/" "docs/" ".agents/" ".codex/" ".github/"])

(def default-reference-archive-dirs
  ["docs/exec-plans/" "docs/qa/" "tools/agent-text-eval/"])

(def default-reference-code-roots
  ["src" "dev" "tools" ".codex"])

(def default-reference-code-extensions
  #{"clj" "cljs" "cljc" "edn" "js" "mjs" "cjs" "ts" "json" "html" "css" "sh" "bb" "toml"})

(def reference-walk-skip-dirs
  #{"node_modules" "out" ".git" ".shadow-cljs"})

(defn utc-today
  []
  (java.time.LocalDate/now (java.time.ZoneId/of "UTC")))

(defn default-config
  []
  {:required-files default-required-files
   :governed-explicit default-governed-explicit
   :governed-dirs default-governed-dirs
   :index-rules default-index-rules
   :entry-docs default-entry-docs
   :machine-path-scope default-machine-path-scope
   :skills-dir default-skills-dir
   :active-exec-plan-dir default-active-exec-plan-dir
   :work-tracking-policy-files default-work-tracking-policy-files
   :reference-prefixes default-reference-prefixes
   :reference-archive-dirs default-reference-archive-dirs
   :reference-code-roots default-reference-code-roots
   :reference-code-extensions default-reference-code-extensions
   :today (utc-today)})

(defn normalize-path
  [path]
  (str/replace path "\\" "/"))

(defn path-exists?
  [root rel-path]
  (.exists (io/file root rel-path)))

(defn rel-paths
  [root files]
  (let [root-path (.toPath (.getCanonicalFile (io/file root)))]
    (->> files
         (filter #(.isFile %))
         (map #(normalize-path (.toString (.relativize root-path
                                                      (.toPath (io/file (.getCanonicalPath %)))))))
         sort
         vec)))

(defn files-under
  [root rel-dir]
  (let [dir (io/file root rel-dir)]
    (if (.isDirectory dir)
      (rel-paths root (file-seq dir))
      [])))

(defn files-in-dir
  [root rel-dir]
  (let [dir (io/file root rel-dir)]
    (if (.isDirectory dir)
      (rel-paths root (.listFiles dir))
      [])))

(defn markdown-path?
  [path]
  (str/ends-with? path ".md"))

(defn markdown-files-under
  [root rel-dir]
  (filterv markdown-path? (files-under root rel-dir)))

(defn markdown-files-in-dir
  [root rel-dir]
  (filterv markdown-path? (files-in-dir root rel-dir)))

(defn parse-front-matter
  [text]
  (if-let [[_ meta-block body] (re-matches #"(?s)^---\n(.*?)\n---\n?(.*)$" text)]
    (let [lines (str/split-lines meta-block)
          parsed (reduce (fn [acc line]
                           (if (str/blank? line)
                             acc
                             (if-let [[_ k v] (re-matches #"^([a-z_]+):\s*(.+)$" line)]
                               (update acc :fields assoc (keyword k) (str/trim v))
                               (update acc :errors conj (str "invalid front matter line: " line)))))
                         {:fields {} :errors []}
                         lines)]
      (assoc parsed :body body))
    {:fields nil :errors ["missing front matter"] :body text}))

(defn parse-int
  [s]
  (try
    (Integer/parseInt s)
    (catch Exception _ nil)))

(defn parse-date
  [s]
  (try
    (java.time.LocalDate/parse s)
    (catch Exception _ nil)))

(defn parse-bool
  [s]
  (cond
    (= s "true") true
    (= s "false") false
    :else nil))

(defn err
  [code path message]
  {:code code :path path :message message})

(defn validate-front-matter-fields
  [rel-path fields today]
  (let [owner (:owner fields)
        status (:status fields)
        reviewed-raw (:last_reviewed fields)
        cycle-raw (:review_cycle_days fields)
        source-raw (:source_of_truth fields)
        reviewed (parse-date reviewed-raw)
        cycle (parse-int cycle-raw)
        source (parse-bool source-raw)
        allowed-status #{"canonical" "supporting" "draft" "deprecated"}
        owner-pattern #"^[a-z][a-z0-9-]*$"
        max-age (when cycle (min cycle 90))
        base-errors (-> []
                        (cond->
                          (not (and owner (re-matches owner-pattern owner)))
                          (conj (err :invalid-owner rel-path "owner must be a team slug (e.g. platform, trading-ui)"))

                          (not (contains? allowed-status status))
                          (conj (err :invalid-status rel-path "status must be canonical|supporting|draft|deprecated"))

                          (nil? reviewed)
                          (conj (err :invalid-last-reviewed rel-path "last_reviewed must be YYYY-MM-DD"))

                          (not (and cycle (pos? cycle)))
                          (conj (err :invalid-review-cycle rel-path "review_cycle_days must be a positive integer"))

                          (nil? source)
                          (conj (err :invalid-source-of-truth rel-path "source_of_truth must be true or false"))))]
    (if (and reviewed max-age)
      (let [age (.between java.time.temporal.ChronoUnit/DAYS reviewed today)]
        (if (> age max-age)
          (conj base-errors (err :stale-doc rel-path (str "document is stale: " age " days old, max allowed " max-age)))
          base-errors))
      base-errors)))

(defn link-targets
  [markdown]
  (map second (re-seq #"\[[^\]]+\]\(([^)]+)\)" markdown)))

(defn clean-link-target
  [raw]
  (-> raw
      str/trim
      (str/replace #"^<" "")
      (str/replace #">$" "")
      (str/split #"\s+" 2)
      first
      (#(first (str/split % #"[?#]" 2)))))

(defn external-link?
  [target]
  (or (str/blank? target)
      (str/starts-with? target "#")
      (str/starts-with? target "http://")
      (str/starts-with? target "https://")
      (str/starts-with? target "mailto:")
      (str/starts-with? target "tel:")))

(defn rel-path-from-canonical
  [root canonical]
  (let [root-path (normalize-path (.getCanonicalPath (io/file root)))
        canonical-path (normalize-path canonical)
        prefix (str root-path "/")]
    (when (str/starts-with? canonical-path prefix)
      (subs canonical-path (count prefix)))))

(defn resolve-link
  [root doc-rel target]
  (let [clean (clean-link-target target)]
    (when-not (external-link? clean)
      (cond
        (str/starts-with? clean "/hyperopen/")
        (subs clean (count "/hyperopen/"))

        (str/starts-with? clean "/")
        (subs clean 1)

        :else
        (let [doc-file (io/file root doc-rel)
              parent (or (.getParentFile doc-file) (io/file root))
              resolved (.getCanonicalPath (io/file parent clean))]
          (rel-path-from-canonical root resolved))))))

(defn validate-links
  [root rel-path body]
  (let [targets (link-targets body)]
    (reduce (fn [errors target]
              (if-let [resolved (resolve-link root rel-path target)]
                (if (path-exists? root resolved)
                  errors
                  (conj errors (err :broken-link rel-path (str "broken link target: " target " -> " resolved))))
                errors))
            []
            targets)))

(defn validate-no-machine-paths
  [rel-path markdown]
  (if (re-find #"/Users/[A-Za-z0-9._-]+" markdown)
    [(err :machine-specific-path rel-path "contains machine-specific absolute path; use /hyperopen/... repo-root paths")]
    []))

(defn required-file-errors
  [root required-files]
  (reduce (fn [errors rel-path]
            (if (path-exists? root rel-path)
              errors
              (conj errors (err :missing-file rel-path "required file is missing"))))
          []
          required-files))

(defn governed-doc-paths
  [root {:keys [governed-explicit governed-dirs]}]
  (->> (concat (filter #(.isFile (io/file root %)) governed-explicit)
               (mapcat #(markdown-files-under root %) governed-dirs))
       distinct
       sort
       vec))

(defn file-text
  [root rel-path]
  (slurp (io/file root rel-path)))

(defn named-files-under
  [root {:keys [dir file-name]}]
  (filterv #(= file-name (.getName (io/file %))) (files-under root dir)))

(defn machine-path-scope-paths
  [root {:keys [flat-markdown-dirs markdown-dirs all-file-dirs named-file-roots]}]
  (concat (mapcat #(markdown-files-in-dir root %) flat-markdown-dirs)
          (mapcat #(markdown-files-under root %) markdown-dirs)
          (mapcat #(files-under root %) all-file-dirs)
          (mapcat #(named-files-under root %) named-file-roots)))

(defn machine-path-errors
  [root config]
  (->> (concat (governed-doc-paths root config)
               (machine-path-scope-paths root (or (:machine-path-scope config) default-machine-path-scope)))
       distinct
       sort
       (mapcat #(validate-no-machine-paths % (file-text root %)))
       vec))

(defn strip-code
  [markdown]
  (-> markdown
      (str/replace #"(?ms)^\s*(```|~~~).*?^\s*\1[^\n]*$" "")
      (str/replace #"`[^`\n]*`" "")))

(defn import-targets
  [markdown]
  (->> (re-seq #"(?m)(?:^|(?<=\s))@([A-Za-z0-9._/~-]+)" (strip-code markdown))
       (map second)
       (map #(str/replace % #"[.,;:]+$" ""))
       (filter #(re-find #"[./]" %))
       (remove #(str/starts-with? % "~"))))

(defn validate-imports
  [root rel-path markdown]
  (->> (import-targets markdown)
       (keep (fn [target]
               (when-let [resolved (resolve-link root rel-path target)]
                 (when-not (path-exists? root resolved)
                   (err :broken-import rel-path (str "broken @import target: @" target " -> " resolved))))))
       vec))

(defn entry-doc-errors
  [root entry-docs]
  (->> entry-docs
       (filter #(.isFile (io/file root %)))
       (mapcat (fn [rel-path]
                 (let [text (file-text root rel-path)
                       body (:body (parse-front-matter text))]
                   (concat (validate-links root rel-path body)
                           (when (= "CLAUDE.md" (.getName (io/file rel-path)))
                             (validate-imports root rel-path body))))))
       vec))

(defn skill-front-matter
  [text]
  (when-let [[_ meta-block] (re-matches #"(?s)^---\r?\n(.*?)\r?\n---(?:\r?\n.*)?$" text)]
    (let [unquote (fn [v]
                    (let [v (str/trim v)]
                      (if-let [[_ inner] (or (re-matches #"^\"(.*)\"$" v)
                                             (re-matches #"^'(.*)'$" v))]
                        inner
                        v)))
          lines (str/split-lines meta-block)]
      (loop [remaining lines
             fields {}]
        (if-let [line (first remaining)]
          (if-let [[_ k v] (re-matches #"^([A-Za-z_][A-Za-z0-9_-]*):\s*(.*)$" line)]
            (if (re-matches #"^[|>][+-]?\s*$" v)
              (let [[block rest-lines] (split-with #(or (str/blank? %) (re-find #"^\s" %)) (rest remaining))]
                (recur rest-lines (assoc fields (keyword k) (str/trim (str/join "\n" (map str/trim block))))))
              (recur (rest remaining) (assoc fields (keyword k) (unquote v))))
            (recur (rest remaining) fields))
          fields)))))

(defn skill-errors
  [root skills-dir]
  (let [dir (io/file root (or skills-dir default-skills-dir))]
    (if-not (.isDirectory dir)
      []
      (->> (.listFiles dir)
           (filter #(.isDirectory %))
           (sort-by #(.getName %))
           (mapcat (fn [skill-dir]
                     (let [dir-name (.getName skill-dir)
                           rel-path (str (normalize-path (or skills-dir default-skills-dir)) "/" dir-name "/SKILL.md")
                           skill-file (io/file skill-dir "SKILL.md")]
                       (if-not (.isFile skill-file)
                         []
                         (let [fields (skill-front-matter (slurp skill-file))]
                           (cond
                             (nil? fields)
                             [(err :skill-missing-front-matter rel-path "SKILL.md must start with YAML front matter")]

                             :else
                             (cond-> []
                               (not= dir-name (:name fields))
                               (conj (err :skill-name-mismatch rel-path (str "front matter name must equal directory name " dir-name)))

                               (str/blank? (:description fields))
                               (conj (err :skill-missing-description rel-path "front matter description must be non-blank")))))))))
           vec))))

(defn active-exec-plan-unchecked-count
  [text]
  (count (re-seq #"(?m)^- \[ \]" text)))

(def active-exec-plan-required-sections
  [{:code :active-exec-plan-missing-purpose
    :pattern #"(?im)^##\s+(Purpose\b|Purpose / Big Picture\b|Objective\b)"
    :message "active ExecPlan must explain purpose or objective"}
   {:code :active-exec-plan-missing-progress
    :pattern #"(?im)^##\s+Progress\b"
    :message "active ExecPlan must include a Progress section"}
   {:code :active-exec-plan-missing-discoveries
    :pattern #"(?im)^##\s+Surprises & Discoveries\b"
    :message "active ExecPlan must include a Surprises & Discoveries section"}
   {:code :active-exec-plan-missing-decision-log
    :pattern #"(?im)^##\s+Decision Log\b"
    :message "active ExecPlan must include a Decision Log section"}
   {:code :active-exec-plan-missing-outcomes
    :pattern #"(?im)^##\s+Outcomes & Retrospective\b"
    :message "active ExecPlan must include an Outcomes & Retrospective section"}
   {:code :active-exec-plan-missing-validation
    :pattern #"(?im)^##\s+(Validation|Validation and Acceptance|Validation And Acceptance|Acceptance Criteria)\b"
    :message "active ExecPlan must include validation or acceptance expectations"}])

(def active-exec-plan-durable-context-patterns
  [#"(?im)^\s*Public refs?:"
   #"(?im)^\s*Public references?:"
   #"(?im)^\s*public_refs\s*:"
   #"(?im)^\s*Repo artifacts?:"
   #"(?im)^\s*repo_artifacts\s*:"
   #"(?im)\bGitHub (issue|pull request|PR)\b"
   #"(?im)\bparent ExecPlan\b"
   #"(?im)\bImprovement Plane\b"
   #"(?im)\bdirect (user|maintainer) request\b"])

(defn missing-section-errors
  [path text]
  (->> active-exec-plan-required-sections
       (remove #(re-find (:pattern %) text))
       (mapv #(err (:code %) path (:message %)))))

(defn durable-context-reference?
  [text]
  (boolean (some #(re-find % text) active-exec-plan-durable-context-patterns)))

(defn active-exec-plan-errors
  [root {:keys [active-exec-plan-dir]}]
  (let [plan-dir (or active-exec-plan-dir default-active-exec-plan-dir)
        plan-files (->> (markdown-files-in-dir root plan-dir)
                        (remove #(= % (str plan-dir "/README.md")))
                        vec)]
    (if (empty? plan-files)
      []
      (mapcat (fn [path]
                (let [text (file-text root path)
                      unchecked-count (active-exec-plan-unchecked-count text)]
                  (cond-> (missing-section-errors path text)
                    (not (durable-context-reference? text))
                    (conj (err :active-exec-plan-missing-context-reference
                               path
                               "active ExecPlan must include a durable context reference such as a GitHub issue/PR, parent ExecPlan, Improvement Plane artifact, repo artifact, or direct user/maintainer request"))

                    (zero? unchecked-count)
                    (conj (err :active-exec-plan-no-unchecked-progress
                               path
                               "active ExecPlan has no remaining unchecked progress items; move it out of active")))))
              plan-files))))

(def stale-bd-requirement-patterns
  [{:pattern #"(?im)\bbd\b[^\n.]*\b(source of truth|canonical issue tracker|lifecycle source of truth|issue lifecycle source of truth)\b"
    :message "bd must not be described as canonical or as a source of truth"}
   {:pattern #"(?im)\b(source of truth|canonical issue tracker|lifecycle source of truth|issue lifecycle source of truth)\b[^\n.]*\bbd\b"
    :message "bd must not be described as canonical or as a source of truth"}
   {:pattern #"(?im)\buse\s+`?bd`?\s+for\s+all\b"
    :message "bd must not be required for all backlog, bug, feature, or follow-up tracking"}
   {:pattern #"(?im)\bensure\b[^\n.]*\btracked in\s+`?bd`?\b"
    :message "bd must not be required before work can proceed"}
   {:pattern #"(?im)\bactive ExecPlans?\b[^\n.]*\bmust reference\b[^\n.]*\bbd\b"
    :message "active ExecPlans must not require bd issue ids"}
   {:pattern #"(?im)\bmust reference at least one\b[^\n.]*\bbd issue\b"
    :message "active ExecPlans must not require bd issue ids"}])

(defn stale-bd-requirement-errors
  [root policy-files]
  (mapcat (fn [path]
            (if-not (path-exists? root path)
              []
              (let [text (file-text root path)]
                (->> stale-bd-requirement-patterns
                     (filter #(re-find (:pattern %) text))
                     (map #(err :stale-bd-requirement path (:message %)))))))
          policy-files))

(defn validate-governed-doc
  [root rel-path today]
  (let [text (file-text root rel-path)
        {:keys [fields errors body]} (parse-front-matter text)]
    (into []
          (concat
           (map #(err :front-matter-parse rel-path %) errors)
           (when fields
             (concat
              (validate-front-matter-fields rel-path fields today)
              (validate-links root rel-path body)))))))

(defn index-coverage-errors
  [root {:keys [index dir]}]
  (let [files (->> (markdown-files-under root dir)
                   (remove #(= % index))
                   set)]
    (cond
      (not (.isDirectory (io/file root dir)))
      []

      (not (path-exists? root index))
      (if (seq files)
        [(err :missing-index index "index file is missing")]
        [])

      :else
      (let [index-body (:body (parse-front-matter (file-text root index)))
            index-links (->> (link-targets index-body)
                             (map #(resolve-link root index %))
                             (remove nil?)
                             set)
            missing (sort (remove index-links files))]
        (mapv #(err :missing-index-link index (str "index missing link to " %)) missing)))))

(defn git-listed-files
  "Tracked and untracked-but-not-ignored files as repo-relative paths, or nil
  when root is not the top of a git work tree."
  [root]
  (let [top (shell/sh "git" "-C" (str root) "rev-parse" "--show-toplevel")]
    (when (and (zero? (:exit top))
               (= (.getCanonicalPath (io/file (str/trim (:out top))))
                  (.getCanonicalPath (io/file root))))
      (let [{:keys [exit out]} (shell/sh "git" "-C" (str root) "ls-files" "-co" "--exclude-standard")]
        (when (zero? exit)
          (->> (str/split-lines out)
               (remove str/blank?)
               (filter #(.isFile (io/file root %)))
               sort
               vec))))))

(defn walk-repo-files
  "Every file under root as a repo-relative path, pruning dependency and build
  output directories."
  [root]
  (let [root-file (io/file root)
        root-path (.toPath (.getCanonicalFile root-file))]
    (->> (tree-seq (fn [f] (and (.isDirectory f)
                                (not (contains? reference-walk-skip-dirs (.getName f)))))
                   (fn [f] (or (.listFiles f) []))
                   root-file)
         (filter #(.isFile %))
         (map #(normalize-path (.toString (.relativize root-path (.toPath %)))))
         sort
         vec)))

(defn reference-glob-or-placeholder?
  [s]
  (boolean (or (re-find #"[*<>{$\s]" s)
               (str/includes? s "..."))))

(defn all-caps-root-file?
  [s]
  (boolean (re-matches #"[A-Z][A-Z0-9_]*\.md" s)))

(defn strip-reference-suffix
  [s]
  (-> s
      (str/replace #"#.*$" "")
      (str/replace #"(?::\d+)+(?:-\d+)?$" "")))

(defn repo-reference
  "Normalizes a candidate string into a repo path reference, or nil when it does
  not look like one."
  [prefixes raw]
  (let [candidate (str/trim raw)]
    (when-not (or (str/blank? candidate) (reference-glob-or-placeholder? candidate))
      (let [clean (str/replace-first (strip-reference-suffix candidate) #"^/hyperopen/" "")]
        (when (and (not (str/blank? clean))
                   (or (some #(str/starts-with? clean %) prefixes)
                       (all-caps-root-file? clean)))
          clean)))))

(defn without-fenced-code
  [markdown]
  (str/replace markdown #"(?ms)^\s*(```|~~~).*?^\s*\1[^\n]*$" ""))

(defn markdown-reference-candidates
  [root doc-rel prefixes markdown]
  (let [body (without-fenced-code markdown)
        spans (map second (re-seq #"`([^`\n]+)`" body))
        links (keep #(resolve-link root doc-rel %) (link-targets body))]
    (->> (concat (keep #(repo-reference prefixes %) spans)
                 (keep #(repo-reference prefixes %) links))
         distinct)))

(defn reference-exists?
  [root doc-rel ref]
  (let [doc-parent (.getParentFile (io/file root doc-rel))]
    (or (path-exists? root ref)
        (and doc-parent (.exists (io/file doc-parent ref))))))

(defn archived-path?
  [archive-dirs path]
  (boolean (some #(str/starts-with? path %) archive-dirs)))

(defn markdown-dangling-errors
  [root files {:keys [reference-prefixes reference-archive-dirs]}]
  (let [prefixes (or reference-prefixes default-reference-prefixes)
        archives (or reference-archive-dirs default-reference-archive-dirs)]
    (->> files
         (filter markdown-path?)
         (remove #(archived-path? archives %))
         (mapcat (fn [doc]
                   (->> (markdown-reference-candidates root doc prefixes (file-text root doc))
                        (remove #(reference-exists? root doc %))
                        (map #(err :dangling-reference doc (str "references missing repo path: " %))))))
         vec)))

(defn test-source-path?
  [path]
  (boolean (or (re-find #"_test\.cljs?c?$" path)
               (re-find #"\.test\.(mjs|js)$" path)
               (some #{"test"} (butlast (str/split path #"/"))))))

(defn code-source-path?
  [roots extensions path]
  (boolean (and (some #(str/starts-with? path (str % "/")) roots)
                (contains? extensions (last (str/split path #"\.")))
                (not (test-source-path? path)))))

(defn code-reference-pattern
  [prefixes]
  (re-pattern (str "(?<![A-Za-z0-9_./-])(?:/hyperopen/)?((?:"
                   (str/join "|" (map #(java.util.regex.Pattern/quote %) prefixes))
                   ")[A-Za-z0-9_./-]*\\.md|(?<=/hyperopen/)[A-Z][A-Z0-9_]*\\.md)(?![A-Za-z0-9_-])")))

(defn code-dangling-errors
  [root files {:keys [reference-prefixes reference-code-roots reference-code-extensions]}]
  (let [prefixes (or reference-prefixes default-reference-prefixes)
        pattern (code-reference-pattern prefixes)
        roots (or reference-code-roots default-reference-code-roots)
        extensions (or reference-code-extensions default-reference-code-extensions)]
    (->> files
         (filter #(code-source-path? roots extensions %))
         (mapcat (fn [path]
                   (->> (re-seq pattern (file-text root path))
                        (map second)
                        distinct
                        (remove #(path-exists? root %))
                        (map #(err :dangling-reference path (str "references missing repo path: " %))))))
         vec)))

(defn dangling-reference-errors
  [root config]
  (let [files (or (git-listed-files root) (walk-repo-files root))]
    (into (markdown-dangling-errors root files config)
          (code-dangling-errors root files config))))

(defn check-repo
  ([root]
   (check-repo root (default-config)))
  ([root config]
   (let [today (:today config)
         governed (governed-doc-paths root config)]
     (->> (concat (required-file-errors root (:required-files config))
                  (mapcat #(validate-governed-doc root % today) governed)
                  (machine-path-errors root config)
                  (mapcat #(index-coverage-errors root %) (:index-rules config))
                  (active-exec-plan-errors root config)
                  (stale-bd-requirement-errors root (:work-tracking-policy-files config))
                  (entry-doc-errors root (or (:entry-docs config) default-entry-docs))
                  (skill-errors root (:skills-dir config))
                  (dangling-reference-errors root config))
          distinct
          vec))))

(def advisory-codes
  "Finding codes that are reported but DO NOT fail the gate. Document staleness
  is a review-hygiene signal, not a correctness defect; keeping it advisory means
  an unrelated doc clock can never block the compile/test gates that run after
  `lint:docs` in the (short-circuiting) `npm run check` chain."
  #{:stale-doc})

(defn blocking-errors
  [findings]
  (remove #(advisory-codes (:code %)) findings))

(defn advisory-findings
  [findings]
  (filter #(advisory-codes (:code %)) findings))

(defn print-errors!
  [errors]
  (doseq [{:keys [code path message]} errors]
    (println (str "[" (name code) "] " path " - " message))))

(defn -main
  [& _args]
  (let [root (.getCanonicalPath (io/file "."))
        config (default-config)
        findings (check-repo root config)
        advisories (advisory-findings findings)
        blocking (blocking-errors findings)]
    (when (seq advisories)
      (println "Docs advisories (non-blocking):")
      (print-errors! advisories))
    (if (empty? blocking)
      (do
        (println "Docs check passed.")
        (System/exit 0))
      (do
        (println "Docs check failed:")
        (print-errors! blocking)
        (System/exit 1)))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
