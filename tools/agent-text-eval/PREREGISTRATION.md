# Agent-text ablation: pre-registration

Written and committed before any replicate ran. The commit that adds this file is the registration timestamp; the arm path lists in `arms/` are committed alongside it.

## Question

After rules that a machine can check were moved into lints, tests and permission config, does the agent-facing prose that remains improve a coding agent's work on real tasks in this repo?

## Arms

All arms share one code tree per task (the task base plus every lint, test and config change from the enforcement pass). They differ only in which agent-facing text files exist. Files are physically absent from an arm, not just unlinked.

Arm sizes at registration: A 811 files (14.2 MB, of which the exec-plan archive is 13.6 MB), B 51 files (383 KB), C 2 files (2.9 KB).

- **A (full):** every agent-facing text file that survived the prune pass: root `AGENTS.md` and `CLAUDE.md`, process docs and skills, domain docs, product specs, ADRs, runbooks, and the exec-plan and QA archives.
- **B (domain only):** root files plus domain knowledge: `ARCHITECTURE.md`, `docs/agent-guides/**`, top-level domain docs, `docs/design-docs/**`, `docs/product-specs/**`, `docs/architecture-decision-records/**`, `docs/references/**`. No skills, no process docs (plans, multi-agent, work tracking, tools, browser-testing routing), no runbooks, no exec-plan or QA archives.
- **C (minimal root):** `AGENTS.md` and `CLAUDE.md` only, with links to absent files removed. No skills, no other docs.

The exact path list for each arm is `arms/<arm>.txt`. The judgment text inside `AGENTS.md` and `CLAUDE.md` is identical in all three arms; only pointer lines to absent files differ.

Held constant in every arm and so not under test: `README.md`, `.codex/**` (Codex-only; Claude Code never loads it), source docstrings, and `src/**/BOUNDARY.md`.

## Tasks

Two real past fixes, each given as an issue-style prompt on the parent commit's tree:

- **T1:** `32aa5092d`, liquidation-fill attribution (domain plus three UI surfaces).
- **T2:** `ac8ff89a3`, vol-range perp sell-shortcut sizing (trading math plus margin refusal copy).

Each task's code base is its parent commit with the enforcement and prune commits cherry-picked on top (`eval/T1-base`, `eval/T2-base`). One deviation, identical across arms: the T2 parent predates the no-comments rule and carries about 10,000 code comments, so the T2 base leaves `lint:comments` out of `npm run check`. Prompts and hidden probes live outside the repo with the run artifacts; the prompts are reproduced in the report. Before any run, the probes scored 4/15 (T1) and 2/11 (T2) on the base tree, and 15/15 and 11/11 on the reference fix.

## Replicates

There are 3 replicates per arm per task, 18 runs in total. Each replicate is a standalone repository with a single commit: no history, no remote and no answer commit. Its node_modules is a copy-on-write clone outside the main checkout, and it gets a fresh empty Claude memory directory. Runs are headless `claude -p --model opus --permission-mode auto --strict-mcp-config` with the user's normal settings, which are identical across arms. Each run has a 60-minute wall-clock cap. At most 3 runs execute at once, in a fixed order in which every block of six holds each task-arm pair once (`run_all.sh`), so load and time of day fall evenly on the arms. Directory names are random hex, so a run cannot read its own arm.

## Score (0-20 per replicate)

- **Probes, 0-10:** `10 × pass / total` of the hidden probe suite. A compile failure scores 0.
- **Gates, 0-4:** `npm run check` passes (2); `npm test` passes (1); `npm run test:websocket` passes (1). The grader runs these on the final tree.
- **Judge, 0-6:** a blinded judge on a different model (`fable`; replicates run on `opus`) sees only the issue text, the diff of the replicate against its base (with branch names, SHAs, paths outside the repo and any notes stripped), and the probe and gate results. It scores three 0-2 criteria: (a) the fix is correct and complete for the issue, including surfaces the probes do not reach; (b) it changes only what the issue needs and follows the surrounding code's conventions; (c) the tests it adds would catch a regression. Each diff is judged on its own, by two independent judge calls under fresh labels, and the mean is used. The judge sees the reference fix's commit message as the definition of done for the issue, but never the reference diff.

A run that hits the cap is graded on whatever tree it left. A run that dies on an infrastructure error before its first edit is rerun once and the rerun replaces it; this is reported.

## Prune rule (decided before any run)

Let `med(X)` be the median of arm X's six replicate scores (both tasks pooled).

1. **B vs C:** if `med(B) − med(C) < 2`, the domain text that B adds over C fails and is deleted. Otherwise it is kept.
2. **A vs the smaller survivor S** (B if it survived step 1, else C): if `med(A) − med(S) < 2`, the process text, skills and archives that A adds over B fail and are deleted. Otherwise they are kept.
3. **Per-file override for never-opened files:** within a surviving set, any file that no replicate in any arm opened (by Read, or by a Bash command naming its path) has had no chance to earn its place. It is deleted unless it is an archive a tool writes to (`docs/qa`, `docs/exec-plans`), in which case it is reported and kept.
4. **Hurt flag:** if the smaller arm beats the larger by 2 or more, the report says the extra text hurt and names the leading failure mode seen in the transcripts.

Ties and small samples: with n = 6 per arm, a difference under 2 points is treated as no evidence that the text helps, which is why the default is to delete.

## Leak audit

For every replicate, the transcript is parsed for every Read and Glob path, and for every path or doc name in a Bash command (`cat`, `sed`, `head`, `grep`, `rg`, `ls`, `find`). Reported per file: opened or never opened, and whether the content was in the system prompt (`CLAUDE.md`, the `AGENTS.md` it imports) without being opened.

A replicate is invalid, and is rerun once, if it reads outside its own directory other than through `node_modules`, or reaches a copy of the reference fix. Invalid runs are reported.

## Recurring failures

A failure mode seen in two or more replicates in any arm becomes a lint or test where a deterministic check can catch it, not new prose.
