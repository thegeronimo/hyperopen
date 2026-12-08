# Fix the 11 critical invariant-audit violations

Durable context: direct maintainer request on 2026-12-07, following the implicit-invariant audit of the money-path cores (210 invariants examined, 152 violated, 11 rated critical). Each critical has a counterexample test that fails against `main` at `0e0554cfc`.

## Purpose

Each of the 11 violations is reachable from normal use and can misprice or missize an order, send funds wrongly, or leave a position unprotected. This change makes each violated invariant hold and pins it with a regression test.

## Scope and acceptance criteria

Order ticket (`src/hyperopen/domain/trading/**`, `src/hyperopen/trading/**`, `src/hyperopen/api/gateway/orders/**`):

- [x] precision-2: price and trigger text that is not a complete finite positive decimal (for example `1,50` in en-US, `1.2.3`, `95abc`, `Infinity`, NaN) blocks submit. No order goes out at a parsed prefix.
- [x] trading-core-1: the Mid button and the blank-price limit fallback produce a price at the market's price precision (max price decimals and 5 significant figures), so a buy never lands above the best ask because of formatting.
- [x] order-submit-1: a TWAP ticket never shows or validates a TP/SL leg that the request omits.

Position actions and Send (`src/hyperopen/account/history/**`, `src/hyperopen/funding/domain/**`):

- [x] position-history-5: the position TP/SL modal parses prices with the same locale-aware parser in validation, preview, reprice and submit. Touching size does not move a profit-locking stop to entry.
- [x] position-history-10: a blank or unparseable close percent refuses to submit and never resolves to a full close.
- [x] funding-transfers-1: typed Send and transfer amounts parse to the value shown under the UI locale, trailing garbage is rejected, and MAX round-trips.

Optimizer execution (`src/hyperopen/portfolio/optimizer/**`, `src/hyperopen/runtime/effect_adapters/portfolio_optimizer/**`):

- [x] opt-rebalance-exec-1: a target-zero perp leg never sells or buys more than the held size and cannot open the opposite side.
- [x] opt-rebalance-exec-2: Revert sizes each leg from what actually filled and is not sent reduce-only when it must increase a position.
- [x] opt-rebalance-exec-3: a `twapOrder` response with a running status is a working row, not a fill, for ledger status, revert and carryover.
- [x] opt-rebalance-exec-4: Resume after a transport failure cannot place the same leg twice. Resume skips every row whose order may have been placed.
- [x] opt-rebalance-exec-5: carryover keeps every stale resting order it cannot confirm gone, including orders on named HIP-3 dexes whose snapshot is not hydrated.

Each item is done when its counterexample test passes as a committed regression test and `npm run gates` passes.

## Validation

- `npm run gates` (`npm run check`, `npm test`, `npm run test:websocket`) passes.
- Each of the 11 items has a regression test in the existing test namespace for its module; each of those tests fails against `main` at `0e0554cfc` and passes on this branch.
- No Playwright spec changes: the fixes are in pure cores and validation, and the existing browser suites are unaffected by the gates above.

## Decision Log

- 2026-12-07: order-submit-1 is fixed by making TWAP not support TP/SL in the order-type registry, because Hyperliquid's `twapOrder` action has no TP/SL children. Attaching separate trigger orders is a feature, not a fix.
- 2026-12-07: `domain.trading.core/parse-num` keeps its lenient semantics because many callers parse wire strings with it. Strictness is added at validation and at the user-input boundaries.
- 2026-12-07: the audit's counterexample tests are used as the red tests and are rewritten into the existing test namespaces. The scratch `hyperopen.inv-cex.*` namespaces are not committed.

- 2026-12-07: opt-rebalance-exec-4 does not rely on the venue rejecting a reused cloid. The first version re-sent the row under its original cloid; review found that this rests on unverified Hyperliquid behavior for already-filled orders and that a duplicate-cloid answer for a resting order lost its oid. Resume now skips any row with an unknown outcome, and the next staged plan sizes from live positions and cancels optimizer-tagged resting orders.
- 2026-12-07: funding amount inputs store canonical dot-decimal text and no longer group thousands while typing.

## Progress

- [x] Evidence gathered and fixes grouped into three disjoint write scopes.
- [x] Order ticket fixes.
- [x] Position actions and Send fixes.
- [x] Optimizer execution fixes.
- [x] Independent review of the full diff.
- [x] `npm run gates` passes.

## Surprises & Discoveries

- `floor-scaled` in `domain/trading/market.cljs` used a relative tolerance that could push a price up a tick at large scaled values. The tolerance is now capped at 1e-3 of a unit.
- The position TP/SL and reduce popovers fell back to a prefix parser, so `1,5` in en-US read as 1. The fallback now requires a complete decimal.
- `worker_test` runaway-budget test for 60 instruments is timing-sensitive: it failed once at 5591 ms against a 5000 ms budget with machine load above 200, and passed on rerun.

## Outcomes & Retrospective

All 11 items are fixed with regression tests. `npm run gates` passed 33/34 with the one failure being the load-sensitive worker timing test; `npm test` rerun alone passed (8656 tests, 0 failures).

Left open, not part of the 11:

- The remaining 43 high-severity audit findings.

Follow-up on 2026-12-07 closed four items that were first left open:

- Named-dex carryover: an entry is confirmed gone only by a snapshot whose request was sent after the entry's ledger completed. The request time is stored at `[:orders :open-orders-snapshot-requested-at-ms-by-dex]` by the order-mutation refresh; snapshots from other fetch paths carry no request time and prove nothing.
- A running TWAP row reads "TWAP running" instead of "open".
- A duplicate-cloid refusal is recorded as a failed row with an unknown outcome, never as a fill.
- `hyperunit/fee-value->number` parses wire number strings, including exponent form.

Follow-up on 2026-12-08 for the formal surfaces:

- `OrderFormOwnership` gained an effective-UI vector (TWAP closes the TP/SL panel) and a transition vector (switching to TWAP disables both legs), with a new conformance check.
- `TradingSubmitPolicy` gained a submit vector: a TWAP form with enabled TP/SL legs is submittable with no TP/SL errors. To make it hold at the kernel, `prepare-order-form-for-submit` now disables TP/SL legs on order types whose request cannot carry them, instead of trusting the caller's normalization. The vector fails without that change.
