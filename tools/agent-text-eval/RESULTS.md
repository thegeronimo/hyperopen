# Agent-text ablation: results

The registration is in `PREREGISTRATION.md`, the run conditions and grading protocol are in `ADDENDUM.md`, and the raw scorecard is `scorecard.json` in the ablation root.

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

**T1/C.** The only sub-ceiling cell is T1/C (median 16), and all three of its runs hit the 60-minute cap under external load. Per the addendum it is reported and not interpreted.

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
- **Single-arity `with-redefs` stubs of multi-arity fns (2 replicates):** this is now `lint:with-redefs-arity`. It flags such a stub only when `src` calls the var directly, because ClojureScript then emits a direct `$arity$N` call that a single-arity fn lacks; calls through a local or injected dependency fall back to `.call` and work. On the replicate trees it flags the `confetti!` and `rekt-overlay!` stubs in both failing runs but not the `sort-trade-history-by-column` stub, which src never calls directly by name, and it found one latent case in the base tree (`asset_cache_persistence_test.cljs`), which is fixed.

## Archives

Read literally, step 2 of the rule also deletes `docs/exec-plans` and `docs/qa` (748 files). Step 3 exempts archives that a tool writes to. Several tools read these archives:

- the browser-QA eval corpus, through `sourcePath`
- design-review routing
- the multi-agent planner, which writes to `docs/exec-plans/active`
- the bundle budget
- metrics tooling

The archives are kept pending the owner's decision.
