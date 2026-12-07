---
owner: platform
status: canonical
last_reviewed: 2026-12-07
review_cycle_days: 90
source_of_truth: true
---

# Tooling Gotchas

Commands live in `package.json` and each tool's usage text. This file keeps only what they do not tell you.

- Formal and TLA+ checks are not in CI. After editing `spec/lean/**`, run `npm run formal:sync -- --surface <s>` and `npm run formal:verify -- --surface <s>`. After editing `spec/tla/**` or websocket reducer invariants, run `npm run tla:verify -- --spec <spec>`.
- Live local bugs: try browser attach first (see `docs/BROWSER_TESTING.md`). For runtime eval, get the nREPL port from `tools/shadow-nrepl-port`, never from a global `ps` or `lsof` scan; other worktrees may be running.
- CSS-only edits are not live-swapped into the open tab. Refresh the browser to see Tailwind output.
- `npm run mutate:nightly` reports only "Nightly mutation coverage build failed." Run `npm run coverage` to see the cause.
- Use `--skip-coverage` only when `coverage/lcov.info` exists and was produced from the current tree. Mutation results on stale or red coverage are not trustworthy.
- `test:browser-inspection` and `test:browser-qa-evals` are not in `npm run check` or CI; run them after changing `tools/browser-inspection/**`.
- Refresh indicator kernel bench baselines from the median of at least 3 `npm test` runs, confirm with `HYPEROPEN_STRICT_KERNEL_BENCH=1 npm test`, and record before/after values in the ExecPlan.
- Workbench scene namespaces must end in `-scenes`. The `:portfolio` build selects them by `:ns-regexp`, so a misnamed scene is silently left out.
