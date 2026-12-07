---
owner: trading-ui
status: canonical
last_reviewed: 2026-12-07
review_cycle_days: 90
source_of_truth: true
---

# Trading UI Policy

## Order Lifecycle Honesty
- Design against expensive mistakes: wrong account, instrument, side, size or order type.
- Never show Working/Filled before backend confirmation; label optimistic state pending.
- Prevent double submit: block a second dispatch while a submit is in flight, and treat cancel/replace as in-flight states that block conflicting actions.
- Require explicit confirmation for high-risk actions (large notional, close-all/cancel-all, account switch with drafts).
- Trading hotkeys (submit, close-all, cancel-all) must be opt-in and visibly indicated.
- Error copy says what happened, why, and what to do next.

## Risk Near Submit
- Show cost, fee, margin/buying-power impact and the market-snapshot time next to submit; block submit until inline validation passes.
- State side and gain/loss in text (`Buy`, `Sell`, `+`/`-` signs), never by color alone.
- Format money, price, quantity and timestamps through `src/hyperopen/utils/formatting.cljs`; parse user-entered numbers through `src/hyperopen/utils/parse.cljs`, never `js/parseFloat`.

## Live and Stale Data
- Freeze and mark stale data stale; no fake zeros.
- Keep layout and table geometry stable under live updates: no reflow, row reordering, flicker or control jumps.
