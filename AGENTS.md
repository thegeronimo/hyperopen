---
owner: platform
status: canonical
last_reviewed: 2026-12-07
review_cycle_days: 90
source_of_truth: true
---

# Hyperopen AGENTS

Lints, tests and permission rules enforce most repo rules, and their failure messages say how to fix a violation. This file keeps the judgment they cannot check.

## Before calling work done
- Run `npm run gates` (check, test, test:websocket) and report its matrix with the files you changed, the commands you ran, and open risks.
- Push or pull from a remote only when the user asks for it in this session.

## Judgment
- Preserve public APIs unless the user asks to change them.
- Keep decisions pure and deterministic (domain policies, websocket reducers). Side effects belong in effect interpreters and infrastructure adapters.
- Complex or multi-session work gets an ExecPlan in `docs/exec-plans/active/`, written per `.agents/PLANS.md`.
- Rationale goes in commit messages and ExecPlans, not in code comments.
- "Land the worktree" (or `$land`) means `npm run land:worktree -- --message "<msg>"`. It never pushes.

## Codex
- Workflow skills are explicit-only: `$feature-flow` for complex features and multi-file behavior changes, `$bug-flow` for unclear bugs, `$ui-flow` for views and styles. Use exact agent `name` values from `.codex/config.toml`.

## Where to look
- [ARCHITECTURE.md](ARCHITECTURE.md): layering, runtime, signing, browser storage.
- [docs/FRONTEND.md](docs/FRONTEND.md), [docs/agent-guides/trading-ui-policy.md](docs/agent-guides/trading-ui-policy.md), [docs/THEMING.md](docs/THEMING.md): UI work.
- [docs/PRODUCT_SENSE.md](docs/PRODUCT_SENSE.md): product and engineering judgment.
- [docs/product-specs/index.md](docs/product-specs/index.md) and `docs/architecture-decision-records/`: feature specs and decisions.
- [docs/BROWSER_TESTING.md](docs/BROWSER_TESTING.md): Playwright vs Browser MCP, design review, live attach.
- [docs/tools.md](docs/tools.md): tooling gotchas.
- [docs/MULTI_AGENT.md](docs/MULTI_AGENT.md): Codex orchestration and work tracking.
