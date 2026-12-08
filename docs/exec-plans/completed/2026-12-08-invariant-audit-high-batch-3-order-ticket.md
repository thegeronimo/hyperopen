# High-severity audit batch 3: order ticket trigger checks

Durable context: direct maintainer request on 2026-12-08, batch 3 of the 43 high-severity findings from the 2026-12-07 money-path invariant audit. Batches 1 and 2 are in `docs/exec-plans/completed/2026-12-08-invariant-audit-high-batch-*.md`.

## Purpose

Four order-ticket paths sent a trigger order or TP/SL leg priced somewhere other than where the user put it:

- A stop or take market order carried a hidden, stale price left by an earlier market order.
- TP/SL triggers set by offset were rounded to five decimals rather than the market tick, which could move a stop several ticks toward the entry.
- TP and SL on the wrong side of the entry, including those set by negative offsets, were sent unchecked.
- Post Only was offered for stop-limit and take-limit orders but never sent.

## Scope and acceptance criteria

- [x] order-submit-3: `submit_policy/prepare-order-form-for-submit` clears `:price` for stop-market and take-market, so the request prices them at their trigger.
- [x] order-submit-4: `trigger-from-offset-input` takes a `:price->text` formatter. The ticket's transitions and the TP/SL panel pass the active market's canonical price formatter (`state.trading/canonical-price-string`).
- [x] order-submit-2: ticket validation adds `:tpsl/tp-wrong-side` and `:tpsl/sl-wrong-side` for perps. A negative offset yields no trigger.
- [x] order-submit-6: the registry sets `:supports-post-only? false` for stop-limit and take-limit, so the toggle is hidden.

## Validation

- `npm run gates` passes.
- `npm run test:vol-range` passes.
- Regression tests are in `test/hyperopen/state/trading/order_ticket_trigger_checks_test.cljs` plus a take-limit case in `order_form_vm_test`. Each fails with the batch's source changes reversed and passes with them applied.
- Two updated fixtures:
  - `entry_mode_test` stored 5-decimal TP/SL triggers on a market whose tick is 0.01. They are now the on-tick triggers the offset path produces.
  - `order_form_vm_test` asserted that stop-limit shows Post Only. It now asserts it is hidden.
- No Playwright changes.

## Decision Log

- 2026-12-08: wrong-side TP/SL blocks submit rather than warning. The position TP/SL modal already blocks the same condition ("Take Profit Price Too Low"), so the ticket now matches it. The entry used is the limit price, the trigger for stop and take market orders, else the reference price (best ask or bid, then mark). The check is skipped for spot and when no entry price is known.
- 2026-12-08: the offset trigger is truncated to the tick like every other price the builders send. A trigger above the entry can therefore land up to one tick closer to it, never more.
- 2026-12-08: Post Only is hidden for trigger limit orders rather than sent. Hyperliquid trigger orders carry `isMarket` and `triggerPx` with no time-in-force.

## Progress

- [x] Stop and take market priced at the trigger.
- [x] TP/SL offsets at the market tick and negative offsets rejected.
- [x] TP/SL side-ordering validation.
- [x] Post Only hidden for trigger limit types.
- [x] Regression tests with a red check against the old source.
- [x] Gates and Vol Range tests pass.

## Surprises & Discoveries

- The gates run passed 33 of 34. The failure was the load-sensitive optimizer worker budget test, at 6279 ms against 5000 ms with load near 95. Run on its own, `npm test` passed: 8686 tests, 0 failures.

## Outcomes & Retrospective

All four batch-3 findings are fixed with regression tests. The Lean submit-policy model has no vectors for the new side-ordering codes.
