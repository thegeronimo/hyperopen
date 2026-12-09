# High-severity audit batch 5: margin recommendation top-ups and shared collateral

Durable context: direct maintainer request on 2026-12-08, batch 5 of the 43 high-severity findings from the 2026-12-07 money-path invariant audit. Batches 1 to 4 are in `docs/exec-plans/completed/2026-12-08-invariant-audit-high-batch-*.md`.

## Purpose

The liquidation-risk top-ups could act on stale numbers or overspend collateral.

- An auto top-up after a fill was resolved against the recommendation for the pre-fill position. The fill starts a recompute, but the old result stays `:ok` meanwhile. The intent was then skipped as already funded, or under-funded, and never retried.
- The batch panel kept one pool per dex. In a unified account every USDC dex draws on the same spot balance, so the panel reported full coverage and submitted more than the account held.
- One auto top-up pass gave every intent the full available balance. Two legs on one dex could each send the whole balance.

## Scope and acceptance criteria

- [x] margin-rec-1: `state/current-rec` returns a recommendation only when its `:structural-sig` matches the live position's size and equity.
  - `ready-recommended-equity` and `batch-candidates` read through it, so a pending intent waits for the recompute.
  - `batch-computing-count` counts a stale recommendation as unresolved.
- [x] margin-rec-2: `state/collateral-pool-key` names the balance a top-up draws on.
  - In unified mode this is `[:spot token]` for the dex's collateral token.
  - Otherwise it is `[:dex dex]`.
  - Batch candidates carry `:pool-key`, and the pools, the plan and the coverage all use it.
- [x] margin-rec-3: `margin-rec-process-intents` threads the remaining pool balances through every intent in one pass.

## Validation

- `npm run gates` passes.
- `npm run test:vol-range` passes.
- Regression tests are in `test/hyperopen/margin_rec/shared_collateral_test.cljs`, using the audit's counterexamples. Each fails with the batch's source changes reversed and passes with them applied.
- Existing margin-rec fixtures seeded recommendations without a `:structural-sig`. They now carry the signature of the fixture position, and the pool maps use pool keys.
- No Playwright changes.

## Decision Log

- 2026-12-08: a stale recommendation is hidden, not deleted. The positions panel still shows the last result while the recompute runs. Only the actions that move money, and the batch list that offers them, require a current one.
- 2026-12-08: in unified mode, a position whose dex collateral token is unknown falls back to a per-dex pool key. Its available amount is 0 after batch 4, so it can never draw on a shared balance.

## Progress

- [x] Current-recommendation gate.
- [x] Collateral pool keys for the batch.
- [x] Pool draining across one intent pass.
- [x] Regression tests with a red check against the old source.
- [x] Gates and Vol Range tests pass.

## Surprises & Discoveries

- `modal-hint`, the Adjust Margin prefill hint, still reads the cached recommendation without the signature check, because it receives only the recs map. It only prefills an amount the user reviews and submits.

## Outcomes & Retrospective

All three batch-5 findings are fixed with regression tests.

Left open:

- Intents in one pass drain a shared pool in the intents map's iteration order, not most-at-risk first.
- `modal-hint` can show a stale suggestion for a moment after a fill.
