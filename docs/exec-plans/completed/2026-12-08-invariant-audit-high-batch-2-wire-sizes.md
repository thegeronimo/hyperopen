# High-severity audit batch 2: wire sizes, lot rounding and venue minimums

Durable context: direct maintainer request on 2026-12-08, batch 2 of the 43 high-severity findings from the 2026-12-07 money-path invariant audit. Batch 1 is `docs/exec-plans/completed/2026-12-08-invariant-audit-high-batch-1-wrong-asset.md`.

## Purpose

Orders went out with sizes the venue rejects or that differ from what the user asked for, and some legs were approved below the venue's minimums:

- Scale ladders lost a lot per leg to float flooring.
- Partial closes and partial TP/SL sent raw float sizes finer than the lot size.
- Scale validation checked only the two endpoint legs, and only at the untruncated price.
- The optimizer approved legs that fall under $10 once floored to whole lots.
- Restaging a plan smaller never re-checked the minimums.
- A leg switched to TWAP was never checked against the $100 TWAP minimum.
- An amend could cancel a working order whose replacement the venue would refuse.

## Scope and acceptance criteria

- [x] precision-8, order-submit-9: `core/floor-size-to-decimals` floors with the same float-error allowance as `base-size-string`. Scale legs of a lot-aligned size keep every lot.
- [x] order-submit-7, position-history-4: every order builder writes `:s` through `core/size->wire-text`. The size is floored to the market's szDecimals (8 when unknown) and written as a plain decimal. A builder refuses when the size floors to zero.
- [x] precision-1: scale validation checks the smallest leg notional across every leg, at the canonical wire price and the floored size.
- [x] opt-rebalance-exec-6: rebalance floors lots with the float-error allowance and blocks a row whose floored quantity is under $10. The execution attempt re-checks $10 on the wire size against the catalog market's szDecimals.
- [x] opt-rebalance-exec-10: the attempt blocks a TWAP leg under $100 on the wire. A restage blocks rows that scale under $10, and scales each row's dollar costs and the summary fee and slippage totals.
- [x] opt-rebalance-exec-7: an amend refuses before any cancel when the market has no asset index or the floored remainder at the replacement price is under $10.

## Validation

- `npm run gates` passes.
- `npm run test:vol-range` passes. It is not part of the gates matrix, and Vol Range shares the order builders.
- New regression tests:
  - `test/hyperopen/state/trading/wire_size_and_scale_minimum_test.cljs`
  - `test/hyperopen/portfolio/optimizer/application/execution_venue_minimums_test.cljs`
  - added cases in `position_reduce_test`, `position_tpsl_test` and `execution_amend_test`
- Each new test fails with the batch's source changes reversed and passes with them applied.
- Two `execution_test` fixtures priced orders at $0.005 notional and a TWAP at $25. Both are now realistic sizes so they still exercise wire formatting and type routing.
- Four assertions in `views/trade/order_form_view/scale_preview_test.cljs` had pinned the float-flooring defect: 13.8 split over 20 legs showed 0.6899 per leg. They now expect 0.69.
- No Playwright changes.

## Decision Log

- 2026-12-08: the wire-size floor reuses the existing `floor-scaled` allowance (relative 1e-12, capped at 1e-3 of a unit) instead of a decimal library, so ticket sizes and `base-size-string` agree by construction. The function moved from `market` to `core` and `market` delegates.
- 2026-12-08: the optimizer's $10 and $100 checks use the row's preview mark price times the floored wire size. This matches the reference price the preview itself uses for notional.
- 2026-12-08: the scale validation error keeps its key `:scale/endpoint-notional-too-small` because the Lean submit-policy model and the contract enum name it. Only the message changed: "Every scale order must be at least 10 in order value."

- 2026-12-08: the attempt-level $10 check applies to Resume, Revert and amend replacement legs as well as staged ones. No repo doc records whether Hyperliquid exempts reduce-only orders under $10, so a Revert of a fill under $10 is now refused locally instead of being sent. The preview already blocked such legs. A test pins this.
- 2026-12-08: a ticket size that floors to zero lots is reported as `:order/size-invalid`. Without this, the builder's refusal would surface as "Select an asset and ensure market data is loaded."

## Progress

- [x] Exact size floor and wire size text in the trading core and builders.
- [x] Scale validation on wire notionals.
- [x] Optimizer minimums on wire sizes, restage scaling, amend refusals.
- [x] Regression tests with a red check against the old source.
- [x] `npm run gates` passes.

## Surprises & Discoveries

- The final gates run passed 33 of 34. `npm test` aborted after 827 tests on an unhandled `TypeError: terminated` from Node's fetch, which is a network socket close and not a test failure. Run on its own, `npm test` passed: 8682 tests, 0 failures.

- A restaged plan carried the original summary fee and slippage totals. They are now recomputed from the scaled ready rows, the same way the preview totals them.

## Outcomes & Retrospective

All eight batch-2 findings are fixed with regression tests.

Left open:

- The Lean order-request and submit-policy models have no vectors for builder size truncation or the every-leg scale check.
- The optimizer's minimum is measured at the preview mark. A market order's padded wire price could put a borderline leg just under $10 at the venue.
