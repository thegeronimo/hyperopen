---
owner: trading-ui
status: canonical
last_reviewed: 2026-12-07
review_cycle_days: 90
source_of_truth: true
---

# Frontend Interaction Policy

Trading-specific rules live in [trading-ui-policy.md](/hyperopen/docs/agent-guides/trading-ui-policy.md); browser QA in [BROWSER_TESTING.md](/hyperopen/docs/BROWSER_TESTING.md).

## Interaction Runtime
- Apply the user-visible transition (close the dropdown, project the selection) before subscribe or fetch effects, and issue each side effect once per interaction. The effect-order contract checks only actions listed in `src/hyperopen/runtime/effect_order_contract.cljs`, so add new interaction-critical heavy-I/O actions there.
- Batch the state writes of one interaction into one projection effect, and one transition into one `swap!`.
- If intermediate states are intentionally observable, record why in the ExecPlan and add an ordering test.
- Keep one writer per projection path (`:active-asset`, `:selected-asset`, `:active-market`). `:active-asset` is canonical identity; `:active-market` is a derived projection, so render the symbol from `:active-asset` when the market projection is partial.

## Controls and Copy
- Prefer anchored popovers, dropdowns or sheets for page-local recoverable controls. Use modals only for focus isolation, destructive confirmation, wallet/provider steps or risky multi-step state.
- Render instruments and vaults by human-readable label; raw instrument ids, vault addresses and backend ids are metadata unless the user asks for them. Namespaced ids render as base symbol plus a prefix chip (`xyz:NVDA` -> `NVDA` + `xyz`).
- No dark patterns: exits as easy as entries, controls do what they say, neutral opt-out copy, safer/cancel actions never visually hidden.
- Offer cancel or undo for recoverable actions, and use the same term and status label for the same thing across views.
- Never put critical information or actions behind hover only.
- Prefer semantic controls (`button`, `input`, `select`) over clickable `div`s. A control that drops its outline (`focus:outline-none`, `focus:ring-0`) adds a `focus-visible:ring-*` replacement.
