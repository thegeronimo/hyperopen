#!/usr/bin/env bb

(ns dev.check-docs-test
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [dev.check-docs :as docs]))

(def test-today
  (java.time.LocalDate/of 2026 2 13))

(defn test-config
  ([] (test-config {}))
  ([overrides]
   (merge {:required-files ["AGENTS.md" "docs/product-specs/index.md"]
           :governed-explicit ["AGENTS.md"]
           :governed-dirs ["docs/product-specs"]
           :index-rules [{:index "docs/product-specs/index.md" :dir "docs/product-specs"}]
           :active-exec-plan-dir "docs/exec-plans/active"
           :work-tracking-policy-files []
           :today test-today}
          overrides)))

(defn delete-recursive!
  [file]
  (when (.exists file)
    (doseq [child (reverse (file-seq file))]
      (.delete child))))

(defn with-temp-repo
  [f]
  (let [tmp-path (java.nio.file.Files/createTempDirectory "docs-check" (make-array java.nio.file.attribute.FileAttribute 0))
        root (.toFile tmp-path)]
    (try
      (f (.getCanonicalPath root))
      (finally
        (delete-recursive! root)))))

(defn write-file!
  [root rel-path text]
  (let [f (io/file root rel-path)]
    (when-let [parent (.getParentFile f)]
      (.mkdirs parent))
    (spit f text)))

(defn with-front-matter
  [meta-lines body]
  (str "---\n"
       (str/join "\n" meta-lines)
       "\n---\n\n"
       body))

(def default-meta
  ["owner: platform"
   "status: canonical"
   "last_reviewed: 2026-02-13"
   "review_cycle_days: 90"
   "source_of_truth: true"])

(def spec-meta
  ["owner: product"
   "status: supporting"
   "last_reviewed: 2026-02-13"
   "review_cycle_days: 90"
   "source_of_truth: true"])

(defn baseline-files!
  [root]
  (write-file! root
               "AGENTS.md"
               (with-front-matter default-meta
                                  "# Agents\n\n- [Specs](/hyperopen/docs/product-specs/index.md)\n"))
  (write-file! root
               "docs/product-specs/index.md"
               (with-front-matter spec-meta
                                  "# Specs\n\n- [Spec A](/hyperopen/docs/product-specs/spec-a.md)\n"))
  (write-file! root
               "docs/product-specs/spec-a.md"
               (with-front-matter spec-meta
                                  "# Spec A\n\ncontent\n")))

(def durable-context-text
  "## Context References\n\nPublic refs:\n- Direct maintainer request captured in this ExecPlan.\n\nRepo artifacts:\n- /hyperopen/docs/exec-plans/active/2026-03-09-sample.md\n\nLocal scratch refs (non-authoritative):\n- None.\n\n")

(defn active-plan
  [{:keys [context-text unchecked-count checked-count]}]
  (str "# Active Plan\n\n"
       "## Purpose / Big Picture\n\n"
       "Explain the user-visible purpose.\n\n"
       (or context-text durable-context-text)
       "## Progress\n\n"
       (apply str (repeat checked-count "- [x] Finished step.\n"))
       (apply str (repeat unchecked-count "- [ ] Remaining step.\n"))
       "\n## Surprises & Discoveries\n\n"
       "- Observation: None yet.\n  Evidence: Initial plan.\n\n"
       "## Decision Log\n\n"
       "- Decision: Keep scope narrow.\n  Rationale: Test fixture.\n  Date/Author: 2026-02-13 / Test\n\n"
       "## Outcomes & Retrospective\n\n"
       "Not complete yet.\n\n"
       "## Validation and Acceptance\n\n"
       "Run the focused validation command and expect it to pass.\n"))

(deftest passing-repo-has-no-errors
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (is (empty? (docs/check-repo root (test-config)))))))

(deftest missing-front-matter-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "docs/product-specs/spec-a.md" "# Missing front matter\n")
      (let [codes (set (map :code (docs/check-repo root (test-config))))]
        (is (contains? codes :front-matter-parse))))))

(deftest stale-doc-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root
                   "AGENTS.md"
                   (with-front-matter
                     ["owner: platform"
                      "status: canonical"
                      "last_reviewed: 2025-01-01"
                      "review_cycle_days: 30"
                      "source_of_truth: true"]
                     "# Agents\n\n- [Specs](/hyperopen/docs/product-specs/index.md)\n"))
      (let [codes (set (map :code (docs/check-repo root (test-config))))]
        (is (contains? codes :stale-doc))))))

(deftest stale-doc-is-advisory-not-blocking
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root
                   "AGENTS.md"
                   (with-front-matter
                     ["owner: platform"
                      "status: canonical"
                      "last_reviewed: 2025-01-01"
                      "review_cycle_days: 30"
                      "source_of_truth: true"]
                     "# Agents\n\n- [Specs](/hyperopen/docs/product-specs/index.md)\n"))
      (let [findings (docs/check-repo root (test-config))]
        (is (contains? (set (map :code findings)) :stale-doc))
        (is (seq (docs/advisory-findings findings)))
        (is (empty? (docs/blocking-errors findings)))))))

(deftest broken-link-is-still-blocking
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root
                   "AGENTS.md"
                   (with-front-matter default-meta
                                      "# Agents\n\n- [Specs](/hyperopen/docs/product-specs/index.md)\n- [Broken](/hyperopen/docs/missing.md)\n"))
      (let [findings (docs/check-repo root (test-config))]
        (is (seq (docs/blocking-errors findings)))
        (is (contains? (set (map :code (docs/blocking-errors findings))) :broken-link))))))

(deftest broken-link-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root
                   "AGENTS.md"
                   (with-front-matter default-meta
                                      "# Agents\n\n- [Specs](/hyperopen/docs/product-specs/index.md)\n- [Broken](/hyperopen/docs/missing.md)\n"))
      (let [codes (set (map :code (docs/check-repo root (test-config))))]
        (is (contains? codes :broken-link))))))

(deftest machine-specific-path-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root
                   "docs/product-specs/spec-a.md"
                   (with-front-matter spec-meta
                                      "# Spec A\n\nPath: `/Users/example/work/repo/file.md`\n"))
      (let [codes (set (map :code (docs/check-repo root (test-config))))]
        (is (contains? codes :machine-specific-path))))))

(deftest missing-index-coverage-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root
                   "docs/product-specs/spec-b.md"
                   (with-front-matter spec-meta "# Spec B\n"))
      (let [codes (set (map :code (docs/check-repo root (test-config))))]
        (is (contains? codes :missing-index-link))))))

(deftest legacy-prd-ppd-readmes-are-not-required
  (let [required (set docs/default-required-files)]
    (is (not (contains? required "PRDs/README.md")))
    (is (not (contains? required "PPDs/README.md")))))

(deftest active-exec-plan-with-durable-context-and-unchecked-progress-passes
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root
                   "docs/exec-plans/active/2026-03-09-sample.md"
                   (active-plan {:checked-count 1
                                 :unchecked-count 1}))
      (is (empty? (docs/check-repo root (test-config)))))))

(deftest active-exec-plan-without-durable-context-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root
                   "docs/exec-plans/active/2026-03-09-sample.md"
                   (active-plan {:context-text ""
                                 :checked-count 0
                                 :unchecked-count 1}))
      (let [codes (set (map :code (docs/check-repo root (test-config))))]
        (is (contains? codes :active-exec-plan-missing-context-reference))))))

(deftest active-exec-plan-local-bd-ref-alone-is-not-durable-context
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root
                   "docs/exec-plans/active/2026-03-09-sample.md"
                   (active-plan {:context-text "## Context References\n\nLocal scratch refs (non-authoritative):\n- bd: `hyperopen-123`, authoritative: false.\n\n"
                                 :checked-count 1
                                 :unchecked-count 1}))
      (let [codes (set (map :code (docs/check-repo root (test-config))))]
        (is (contains? codes :active-exec-plan-missing-context-reference))))))

(deftest active-exec-plan-without-unchecked-progress-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root
                   "docs/exec-plans/active/2026-03-09-sample.md"
                   (active-plan {:checked-count 2
                                 :unchecked-count 0}))
      (let [codes (set (map :code (docs/check-repo root (test-config))))]
        (is (contains? codes :active-exec-plan-no-unchecked-progress))))))

(deftest active-exec-plan-missing-required-section-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root
                   "docs/exec-plans/active/2026-03-09-sample.md"
                   (str "# Active Plan\n\n"
                        durable-context-text
                        "## Progress\n\n- [ ] Remaining step.\n"))
      (let [codes (set (map :code (docs/check-repo root (test-config))))]
        (is (contains? codes :active-exec-plan-missing-purpose))
        (is (contains? codes :active-exec-plan-missing-decision-log))
        (is (contains? codes :active-exec-plan-missing-validation))))))

(deftest stale-canonical-bd-requirement-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root
                   "docs/WORK_TRACKING.md"
                   (str "Use `b" "d` for all backlog, bug, feature, and follow-up issue tracking.\n"))
      (let [codes (set (map :code (docs/check-repo root
                                                   (test-config {:work-tracking-policy-files ["docs/WORK_TRACKING.md"]}))))]
        (is (contains? codes :stale-bd-requirement))))))

(deftest optional-non-authoritative-bd-reference-is-allowed
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root
                   "docs/WORK_TRACKING.md"
                   "Beads may be used as optional local scratch. Local refs may include bd: hyperopen-123 when authoritative: false.\n")
      (is (empty? (docs/check-repo root
                                   (test-config {:work-tracking-policy-files ["docs/WORK_TRACKING.md"]})))))))

(defn skill-meta
  [name description]
  (str "---\nname: \"" name "\"\ndescription: \"" description "\"\n---\n\n# Skill\n"))

(defn codes-for
  ([root] (codes-for root (test-config)))
  ([root config] (set (map :code (docs/check-repo root config)))))

(deftest default-required-files-is-only-agents
  (is (= ["AGENTS.md"] docs/default-required-files)))

(deftest default-config-on-repo-with-only-agents-has-no-blocking-errors
  (with-temp-repo
    (fn [root]
      (write-file! root "AGENTS.md" (with-front-matter default-meta "# Agents\n"))
      (is (empty? (docs/blocking-errors
                   (docs/check-repo root (assoc (docs/default-config) :today test-today))))))))

(deftest default-config-reports-missing-agents
  (with-temp-repo
    (fn [root]
      (is (contains? (codes-for root (assoc (docs/default-config) :today test-today)) :missing-file)))))

(deftest missing-governed-explicit-file-is-skipped
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (is (empty? (docs/check-repo root (test-config {:governed-explicit ["AGENTS.md" "docs/GONE.md"]})))))))

(deftest missing-index-dir-is-not-required
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (is (empty? (docs/check-repo root (test-config {:index-rules [{:index "docs/references/index.md"
                                                                     :dir "docs/references"}]})))))))

(deftest index-for-dir-without-other-docs-is-not-required
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "docs/references/image.png" "x")
      (is (empty? (docs/check-repo root (test-config {:index-rules [{:index "docs/references/index.md"
                                                                     :dir "docs/references"}]})))))))

(deftest missing-index-with-other-docs-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (.delete (io/file root "docs/product-specs/index.md"))
      (is (contains? (codes-for root (test-config {:required-files ["AGENTS.md"]})) :missing-index)))))

(deftest agents-without-required-links-passes
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "AGENTS.md" (with-front-matter default-meta "# Agents\n"))
      (is (empty? (docs/check-repo root (test-config)))))))

(deftest broken-agents-link-is-reported-once
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "AGENTS.md" (with-front-matter default-meta "# Agents\n\n- [Gone](docs/gone.md)\n"))
      (is (= 1 (count (filter #(= :broken-link (:code %)) (docs/check-repo root (test-config)))))))))

(deftest agents-links-checked-without-front-matter
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "AGENTS.md" "# Agents\n\n- [Gone](docs/gone.md)\n")
      (is (contains? (codes-for root (test-config {:governed-explicit []})) :broken-link)))))

(deftest claude-without-front-matter-and-valid-links-passes
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "CLAUDE.md" "# CLAUDE.md\n\nSee @AGENTS.md for the contract.\n\n- [Specs](docs/product-specs/index.md)\n\nUse `@name` and `@missing.md` in code.\n\n```\n@also-missing.md\n```\n")
      (is (empty? (docs/check-repo root (test-config)))))))

(deftest claude-broken-link-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "CLAUDE.md" "# CLAUDE.md\n\n- [Gone](docs/gone.md)\n")
      (is (contains? (codes-for root) :broken-link)))))

(deftest claude-broken-import-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "CLAUDE.md" "# CLAUDE.md\n\nSee @docs/GONE.md.\n")
      (is (contains? (codes-for root) :broken-import)))))

(deftest machine-path-is-reported-in-extended-scope
  (doseq [rel-path ["NOTES.md"
                    "docs/NOTES.md"
                    ".agents/PLANS.md"
                    ".codex/agents/worker.toml"
                    "src/hyperopen/foo/BOUNDARY.md"]]
    (with-temp-repo
      (fn [root]
        (baseline-files! root)
        (write-file! root rel-path "cd /Users/example/work\n")
        (is (contains? (codes-for root) :machine-specific-path) rel-path)))))

(deftest machine-path-is-ignored-outside-scope
  (doseq [rel-path ["docs/exec-plans/completed/plan.md"
                    "docs/qa/report.md"
                    "docs/runbooks/notes.txt"
                    "docs/archive/NOTES.md"
                    "src/hyperopen/foo/README.md"]]
    (with-temp-repo
      (fn [root]
        (baseline-files! root)
        (write-file! root rel-path "cd /Users/example/work\n")
        (is (not (contains? (codes-for root) :machine-specific-path)) rel-path)))))

(deftest valid-skill-front-matter-passes
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root ".agents/skills/bug-flow/SKILL.md" (skill-meta "bug-flow" "Use for bugs."))
      (write-file! root ".agents/skills/no-skill-file/notes.md" "# Notes\n")
      (is (empty? (docs/check-repo root (test-config)))))))

(deftest skill-name-mismatch-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root ".agents/skills/bug-flow/SKILL.md" (skill-meta "bugflow" "Use for bugs."))
      (is (contains? (codes-for root) :skill-name-mismatch)))))

(deftest skill-blank-description-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root ".agents/skills/bug-flow/SKILL.md" (skill-meta "bug-flow" "  "))
      (is (contains? (codes-for root) :skill-missing-description)))))

(deftest skill-missing-front-matter-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root ".agents/skills/bug-flow/SKILL.md" "# Bug flow\n")
      (is (contains? (codes-for root) :skill-missing-front-matter)))))

(defn dangling-messages
  [root]
  (->> (docs/check-repo root (test-config))
       (filter #(= :dangling-reference (:code %)))
       (map (juxt :path :message))
       set))

(deftest dangling-backtick-path-in-doc-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "docs/notes.md" "See `src/hyperopen/missing.cljs:42` for details.\n")
      (is (contains? (dangling-messages root)
                     ["docs/notes.md" "references missing repo path: src/hyperopen/missing.cljs"])))))

(deftest existing-backtick-path-in-doc-is-not-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "src/hyperopen/real.cljs" "(ns hyperopen.real)\n")
      (write-file! root "docs/notes.md" "See `src/hyperopen/real.cljs#L3` and `src/hyperopen/` and `AGENTS.md`.\n")
      (is (empty? (dangling-messages root))))))

(deftest relative-link-resolves-against-doc-dir
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "docs/guides/real.md" "# Real\n")
      (write-file! root "docs/guides/a.md" "[ok](real.md) and [bad](../gone/missing.md) and [web](https://example.com/docs/x.md)\n")
      (is (= #{["docs/guides/a.md" "references missing repo path: docs/gone/missing.md"]}
             (dangling-messages root))))))

(deftest archives-are-skipped-for-dangling-references
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "docs/exec-plans/completed/old.md" "See `src/gone.cljs`.\n")
      (write-file! root "docs/qa/report.md" "See `docs/gone.md`.\n")
      (is (empty? (dangling-messages root))))))

(deftest globs-and-placeholders-are-skipped
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root
                   "docs/notes.md"
                   (str "`src/**/*.cljs` `src/<ns>/x.cljs` `docs/{a,b}.md` `$ROOT/src/x.cljs` "
                        "`src/foo/...` `src/a b.cljs` `npm test` `NOT_A_FILE.txt`\n"))
      (is (empty? (dangling-messages root))))))

(deftest src-docstring-naming-missing-doc-is-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "docs/real.md" "# Real\n")
      (write-file! root
                   "src/hyperopen/core.cljs"
                   "(defn f\n  \"See docs/real.md and docs/missing-spec.md.\"\n  [])\n")
      (is (= #{["src/hyperopen/core.cljs" "references missing repo path: docs/missing-spec.md"]}
             (dangling-messages root))))))

(deftest repo-root-prefixed-paths-are-checked
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "docs/real.md" "# Real\n")
      (write-file! root "tools/x/routing.json" "{\"refs\": [\"/hyperopen/docs/real.md\", \"/hyperopen/docs/gone.md\"]}\n")
      (write-file! root "docs/notes.md" "See `/hyperopen/docs/real.md` and `/hyperopen/src/gone.cljs`.\n")
      (is (= #{["tools/x/routing.json" "references missing repo path: docs/gone.md"]
               ["docs/notes.md" "references missing repo path: src/gone.cljs"]}
             (dangling-messages root))))))

(deftest repo-rooted-root-files-and-codex-config-are-checked
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root ".codex/agents/a.toml" "x = \"see /hyperopen/GONE.md and /hyperopen/AGENTS.md\"\n")
      (write-file! root "dev/lint.clj" "(def m \"read ARCHITECTURE.md\")\n")
      (is (= #{[".codex/agents/a.toml" "references missing repo path: GONE.md"]}
             (dangling-messages root))))))

(deftest test-files-naming-missing-paths-are-not-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "dev/thing_test.clj" "(def p \"docs/missing.md\")\n")
      (write-file! root "tools/x/check.test.mjs" "const p = 'docs/missing.md'\n")
      (write-file! root "tools/x/test/fixture.clj" "(def p \"docs/missing.md\")\n")
      (is (empty? (dangling-messages root))))))

(deftest all-caps-bare-name-in-code-is-not-reported
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (write-file! root "src/hyperopen/core.cljs" "(def note \"see API_CONTRACT.md in the other repo\")\n")
      (is (empty? (dangling-messages root))))))

(defn -main
  [& _args]
  (let [{:keys [fail error]} (run-tests 'dev.check-docs-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))

(deftest git-ignored-directories-are-skipped-for-dangling-references
  (with-temp-repo
    (fn [root]
      (baseline-files! root)
      (shell/sh "git" "-C" (str root) "init" "-q")
      (write-file! root ".gitignore" "nested/\n")
      (write-file! root "nested/worktree/docs/plan.md" "See `src/hyperopen/gone.cljs`.\n")
      (write-file! root "docs/live.md" "See `src/hyperopen/also_gone.cljs`.\n")
      (let [messages (dangling-messages root)]
        (is (contains? messages ["docs/live.md" "references missing repo path: src/hyperopen/also_gone.cljs"]))
        (is (not-any? #(str/starts-with? (first %) "nested/") messages))))))
