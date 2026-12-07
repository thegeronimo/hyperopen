---
owner: platform
status: canonical
last_reviewed: 2026-12-07
review_cycle_days: 90
source_of_truth: true
---

# Multi-Agent Workflow And Work Tracking

## Rules

- When runtime code and prose drift apart, fix the runtime or mark the compatibility behavior. Never document two canonical flows.
- GitHub Issues and PRs are the backlog and the review record. Do not keep a markdown backlog or issue queue.
- Beads / `bd` is optional local scratch; never run `bd sync` or `bd dolt push`/`pull` unless the user asks (`.claude/settings.json` asks first).
- Before handoff, put follow-ups and blockers in a GitHub issue or PR or in the active ExecPlan, never only in local scratch or `tmp/multi-agent/` artifacts.

## Troubleshooting Instruction Loading

After changing `AGENTS.md` or `.codex/config.toml`, start a fresh Codex run and check what it loaded:

- `env -u TERM codex exec -s read-only --cd . "Summarize the current instructions."`
- `env -u TERM codex exec -s read-only --cd src/hyperopen/views "Show which instruction files are active."`

Expect the project `.codex/config.toml` to be active, `AGENTS.md` to be the root instruction file, and UI subdirectories to pick up the root contract plus the governed UI docs.
