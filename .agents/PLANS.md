# ExecPlans

An ExecPlan is a living implementation plan, one markdown file under `docs/exec-plans/`, that a cold agent can resume from with only the working tree. `lint:docs` checks the sections an active plan must have.

## Lifecycle

- `active/` means being executed now. Move a finished plan to `completed/`, and a paused or superseded one to `deferred/`.

## Writing

- Make the plan self-contained: name files by repo-relative path, give exact commands, and define every term, so a cold agent can resume from the plan alone.
- Phrase acceptance as observable behavior: a command or flow plus its expected output, ideally a test that fails before the change and passes after.
- For performance-motivated work, record the baseline, the measurement method, the after-measurement, and why a simpler change was not enough.
- Write prose. Checkboxes belong only in `Progress`, and each checked entry carries a timestamp, for example `- [x] (2026-12-07 14:00Z) ...`.
- Do not use triple-backtick fences inside a plan; indent commands, transcripts and diffs instead.
- Besides the required sections, use these when they apply: `Context and Orientation`, `Plan of Work`, `Concrete Steps`, `Idempotence and Recovery`, `Artifacts and Notes`, `Interfaces and Dependencies`.
- In `Outcomes & Retrospective`, say whether the change raised or lowered overall complexity, and why.

## Executing

- Continue from milestone to milestone without asking for next steps, and update `Progress` at every stopping point.
