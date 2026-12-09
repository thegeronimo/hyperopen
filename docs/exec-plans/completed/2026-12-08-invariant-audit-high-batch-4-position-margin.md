# High-severity audit batch 4: position margin Max and collateral pool

Durable context: direct maintainer request on 2026-12-08, batch 4 of the 43 high-severity findings from the 2026-12-07 money-path invariant audit. Batches 1 to 3 are in `docs/exec-plans/completed/2026-12-08-invariant-audit-high-batch-*.md`.

## Purpose

The isolated-margin modal had two problems.

Its Max and 100% buttons could fill an amount that its own validation then rejected. Float error in the bound, or a spot balance with 8 decimals, rounded the 6-decimal text up past the bound. The liquidation-risk auto top-up hit the same rejection and was skipped as `:request-invalid` exactly when collateral was tight.

The modal also offered the wrong collateral pool. In unified mode it offered spot USDC for every dex, including dexes collateralised in another token, such as `flx` in USDH. In classic mode a named dex fell back to the base dex's withdrawable.

## Scope and acceptance criteria

- [x] position-history-6: `max-amount` floors the bound to the micro-dollar grid that `ntli` uses, with the trading core's float-error allowance. Max, 100%, the prefill clamp and validation all share that bound. A float-error bound of 0.19999999999999998 is 0.2, and an 8-decimal balance of 1.23456789 is 1.234567.
- [x] position-history-7: `available-to-add` reads only the position's own pool.
  - Unified mode reads the spot balance of the dex's collateral token, which is the market's `:quote`. The base dex uses USDC when the catalog has no entry.
  - A named dex with no collateral balance row, or one missing from the catalog, offers 0.
  - Classic mode reads only that dex's clearinghouse. There is no fallback to the base dex.

## Validation

- `npm run gates` passes.
- `npm run test:vol-range` passes.
- Regression tests are in `test/hyperopen/account/history/position_margin_pools_and_max_test.cljs`:
  - the four audit counterexamples, asserting the exact `ntli`;
  - a typed amount above the floored bound is still rejected;
  - a margin-rec auto top-up capped at the available balance is submitted through `margin-rec-process-intents`;
  - the per-dex pools in unified and classic mode.
- Each test fails with the batch's source changes reversed and passes with them applied.
- `position_margin_test` pinned the classic base-dex fallback (an `xyz` row with an empty `xyz` snapshot offered the base dex's balance). It now asserts that the named dex's own margin summary is used.
- No Playwright changes.

## Decision Log

- 2026-12-08: the bound is quantized, not just the text. Flooring only the text with the float-error allowance still yields "0.2" against a raw bound of 0.19999999999999998. A plain floor would drop a real micro-dollar. The venue computes 0.2 exactly from the wire strings.
- 2026-12-08: the classic base-dex fallback was removed. It dates from the modal's first commit, and no payload shape needs it: named-dex rows exist only when that dex's clearinghouse snapshot exists, and the snapshot carries `withdrawable`.
- 2026-12-08: in unified mode the base dex still falls back to the base clearinghouse withdrawable when the spot USDC row is absent. This was the existing behaviour, and the base clearinghouse is the same USDC pool.
- 2026-12-08: token matching normalizes case and whitespace. USDC keeps its prefix match; every other token matches exactly, so USDT is not confused with USDT0.

## Progress

- [x] Max, 100% and prefill stay within the bound.
- [x] Available-to-add from the dex's own collateral pool.
- [x] Regression tests with a red check against the old source.
- [x] Gates and Vol Range tests pass.

## Surprises & Discoveries

- `build-perp-markets` defaults a dex's `:quote` to USDC when spot metadata lacks its collateral token. If the catalog is ever built before spot metadata, a USDH dex would read as USDC until it reloads. Today both load in the same `build-market-state` call.

## Outcomes & Retrospective

Both batch-4 findings are fixed with regression tests.

Left open for batch 5: `margin_rec/state.cljs` `batch-available-pools` keys pools by dex. In unified mode, dexes that share one collateral token share one spot balance, so a batch can count the same USDC more than once.
