# Agent-text ablation: results

The registration is in `PREREGISTRATION.md`, and the run conditions and grading protocol are in `ADDENDUM.md`. The task prompts the replicates got are `tasks/T1/prompt.md` and `tasks/T2/prompt.md`. The raw data is in `data/`: `scorecard.json`, `key.tsv` (run id to task, arm and replicate), the judge label map and judgments, and the per-run leak audits, with machine paths masked.

## Scorecard (0-20)

| Task | Arm | Rep 1 | Rep 2 | Rep 3 |
|---|---|---|---|---|
| T1 | A (full) | 20 | 20 | 19 |
| T1 | B (domain) | 15.83 | 20 | 20 |
| T1 | C (root only) | 20 | 16 | 13 |
| T2 | A | 20 | 16 | 20 |
| T2 | B | 20 | 20 | 20 |
| T2 | C | 20 | 20 | 20 |

**Medians**

| | A | B | C |
|---|---|---|---|
| Pooled | 20 | 20 | 20 |
| T1 | 20 | 20 | 16 |
| T2 | 20 | 20 | 20 |

**Mean scores (exploratory):** A 19.17, B 19.31, C 18.17.

## Decision

- **B over C (domain text):** 0 < 2, so it is deleted.
- **A over C (process text, skills, archives):** 0 < 2, so it is deleted.
- **Hurt flag:** none.

**Ceiling.** 13 of 18 replicates scored 20/20, so the eval could not detect help: the tasks were within reach of AGENTS.md alone. The judge is redundant to the outcome, because probes plus gates alone give the same medians.

**T1/C.** Nine of 18 runs hit the 60-minute cap under external load (6 in T1, 3 in T2, 3 per arm). The only sub-ceiling cell is T1/C (median 16), and all three of its runs were capped. Per the addendum it is reported and not interpreted.

## Leak audit and doc use

- No replicate read outside its own directory.
- The only doc any replicate opened was `AGENTS.md`, in 16 of 18 runs, and it is already in the system prompt.
- Not one file of the 809 that arm A adds over arm C was opened by any replicate.
  - That includes `ARCHITECTURE.md`, the skills, `docs/FRONTEND.md`, the trading-UI policy, the product specs and the ADRs.
  - Arm B has 49 extra files and arm A has 809, and no replicate opened any of them.

## Where gates and probes failed

Every failure traces to the replicate's own code. None is environmental.

| Replicate | Arm | What failed | Cause |
|---|---|---|---|
| T2 A 2 | A | check | `lint:namespace-sizes`: it grew a test namespace past 500 lines with no exception entry. |
| T1 C 2 | C | test, websocket | `with-redefs` stubbed multi-arity fns (`fx/confetti!`, `sort-trade-history-by-column`) with single-arity lambdas, which fail under ClojureScript direct-arity calls. |
| T1 C 3 | C | all three | Namespace-size cap exceeded, the same `with-redefs` arity stub mistake, and a wrong sort expectation. |
| T1 B 1 | B | probes 11/15 | It checked `:crossed` before the viewed-account match, so the user's own maker-side liquidation was misread as a counterparty fill. |

## Recurring failures turned into checks

- **Namespace-size growth (2 replicates):** `lint:namespace-sizes` already caught it, which is working as intended.
- **`with-redefs` stubs that lack an arity src calls directly (2 replicates):** this is now `lint:with-redefs-arity`.
  - ClojureScript compiles a direct call to a multi-arity var as `f.cljs$core$IFn$_invoke$arity$N`.
  - A single-body fn literal has no such property, and a multi-body one has it only for the arities it defines.
  - On both failing replicate trees, the lint flags every stub that broke: `confetti!`, `rekt-overlay!`, and `sort-trade-history-by-column`, which lacked arity 5.
  - It found one latent case in the base tree (`asset_cache_persistence_test.cljs`), which is fixed.
  - On a passing replicate it flags the same latent cases. That replicate's tests never reach the uncovered call.

## Archives: a deviation from the rule

Step 2 of the registered rule deletes everything arm A adds over the survivor, archives included. Step 3's exemption for archives that a tool writes to only applies inside a surviving set, and there is none. So the rule as registered deletes `docs/exec-plans` and `docs/qa` (748 files).

They are kept anyway, as a disclosed deviation, pending the owner's decision. Several tools read or write these archives:

- the browser-QA eval corpus, through `sourcePath`
- design-review routing
- the multi-agent planner, which writes to `docs/exec-plans/active`
- the bundle budget
- metrics tooling

57 of the 72 active ExecPlans still cite deleted specs and runbooks (for example the vol-range spec and its real-money runbook). `lint:docs` skips the archive dirs, so it does not report them.

## Known limits of the new lints

- **`lint:with-redefs-arity`**
  - It treats `constantly` and other non-literal stubs as safe.
  - It counts only calls with a symbol head, so not `->` threading or `apply`.
  - Its shadowing check is per file, not per scope.
- **`lint:docs` dangling references**
  - It ignores bare root names such as `ARCHITECTURE.md` in code unless they are written `/hyperopen/ARCHITECTURE.md`.
  - It ignores relative `./` and `../` paths in code, and paths inside fenced code or plain prose in markdown.

## Where the final tree differs from what was tested

- **`AGENTS.md`** is the arm C file minus two lines that pointed at deleted files: the `.agents/PLANS.md` pointer and the Codex `$feature-flow`/`$bug-flow`/`$ui-flow` skills line.
- **`.codex/**`** was registered as held constant. Two agent prompts (`architect-review.toml`, `ui-designer.toml`) and the multi-agent planner prompts in `tools/multi-agent/src/manager.mjs` were edited, only to drop references to deleted docs.
- **Only Claude Code on opus was tested.** The Codex workflow skills, `docs/MULTI_AGENT.md` and `.agents/PLANS.md` were deleted on that evidence, and Codex use of them was never measured.

## Deleted files that are not only agent text

These were in arm A's list and fell under the rule, but people may want them back. Each can be restored from the parent of commit `31b964e21`:

- `docs/async_audit.md`: an open async-correctness backlog.
- `docs/product-specs/product-roadmap.md`.
- `docs/runbooks/vol-range-local-money-test.md`: a real-money test procedure that active vol-range plans still cite.
