# Addendum: run conditions and grading protocol

Committed after all 18 replicates finished and before any replicate was graded, probed or judged. Nothing here changes the arms, tasks, score weights or prune rule in `PREREGISTRATION.md`.

## What happened during the runs

The batch ran from 17:07Z to 22:10Z. The first launch did not start: `run_all.sh` lacked its executable bit, so it was fixed (mode only) and relaunched before any replicate existed.

Another workload shared the machine for the whole batch: a different session's workflow ran many parallel shadow-cljs compiles in about 140 sibling worktrees. The load average was about 320 to 360 on 12 cores at the end of the batch. It was outside this experiment's control and was not stopped.

Nine of 18 runs hit the 60-minute cap. That is three in each arm (A, B, C), so the pooled medians the prune rule uses are balanced. Per task it is uneven: T1 has 6 capped (all three C runs), T2 has 3 (none in C). Per-task medians are reported but not interpreted.

No run died before its first edit, and every run left a non-empty diff. So, as registered, nothing is rerun and capped runs are graded on the tree they left. The transcripts show no API retry or overload events; the capped runs were waiting on their own background `npm test` or `npm run check` under load. Treat the eval as lower-powered than planned.

`node_modules_clone`, which every replicate shares, has no file newer than the batch start.

## Leak audit, as run

`leak_audit.py` now also reports:

- `harness_temp_paths`: the replicate's own scratchpad, task-output and project dirs, taken from its init event.
- `escape_candidates`: any tool input containing `../`, `~/`, `$HOME`, `_trees`, the ablation `tasks`, `judgeinput`, `grades`, `key.tsv` or `arms` paths, or `projects/hyperopen`.

Each candidate was read by hand. On the 18 runs, `outside_paths` is empty for every replicate. The 5 escape candidates are 3 replicates that built a worktree of their own `HEAD` in their own scratchpad, 1 `ls ~/.m2` tool check, and 1 relative log path inside a replicate's own scratchpad. No replicate is invalid.

## Grading protocol

1. **Wait for load.** Grading starts only once the 5-minute load average is under 24, and runs one replicate at a time.
2. **Control first.** Each task's untouched base tree (the `sanity2` arm C ids) is graded before any replicate. If a base tree fails a gate, the grading environment is invalid: grading stops, and the cause is fixed and reported.
3. **Timeouts and reruns.** Each gate runs under a 45-minute timeout, and the probes under a 30-minute timeout.
   - A failed gate is rerun once. The gate counts as passed if either attempt passes, and both exit codes are kept in `gate_attempts.txt`.
   - Probes that time out are rerun once. Every exit code is kept in `probes_rc.txt`, with 1 meaning compile failure and 124 meaning timeout.
   - This applies to every replicate alike.
4. **Fail loudly.** `score.py` refuses to score unless all 18 replicates have probes, gates, an audit and exactly two judgments.

## Judge blinding

`blind.py` builds the judge items:

- It removes from the diff every file that is a note or agent text: `docs/`, `.agents/`, `.beads/`, `.claude/`, `.codex/`, any `*.md`, and `notes*`, `scratch*` or `tmp*` files. What was removed is reported per arm.
- It masks the replicate's own run id and commit SHAs, all absolute paths, and every arm-list doc path that appears inside a kept file.
- Each diff gets two fresh random labels, and the label map stays in the ablation root.

Judge agents get one item inline in their prompt and are told to use no tools. Their transcripts are then checked for any tool call, and a judgment from an agent that made one is discarded and redone.

## Analyses

The registered decision uses the pooled medians from all 18 replicates.

Two views are exploratory only and drive no deletion: the uncapped-only view, and wall-clock and edit timing per arm.
