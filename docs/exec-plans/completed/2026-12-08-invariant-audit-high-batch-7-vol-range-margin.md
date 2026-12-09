# High-severity audit batch 7: Vol Range perp margin with resting orders

Durable context: direct maintainer request on 2026-12-08, batch 7 of the 43 high-severity findings from the 2026-12-07 money-path invariant audit. Batches 1 to 6 are in `docs/exec-plans/completed/2026-12-08-invariant-audit-high-batch-*.md`.

## Purpose

On perps, the Vol Range planner and the repair flow reported "fits margin" for orders that would open a position with no margin behind it.

- **Planner (vol-range-plan-1):** the margin check ignored resting orders. Take a long of 8 with 3 resting sells: new sells of 8 were admitted as pure closes, but 3 of them would open a short. The same happened for a short with resting buys.
- **Repair (vol-range-plan-2):** the review and the final guard ran only the mid-priced balance check. It ignores the survivors' resting orders and prices sells at the mid even though they rest above it.

## Scope and acceptance criteria

- [x] vol-range-plan-1:
  - `plan-margin/opening-quantity` nets resting same-side orders against the position they close. Resting orders that already open the opposite position hold their own margin, so only the increment the new orders add is counted.
  - `sell-margin-errors` uses it, and a new `buy-margin-errors` mirrors it for buys.
  - `prepare-plan-core` passes the existing exposure to both.
  - `sell-room`, the base for the sell percent shortcuts, counts only the long left after resting sells.
- [x] vol-range-plan-2:
  - `repair-plan/account-summary` carries the snapshot's `:margin`.
  - `repair-plan/bound-errors` runs the same rung-priced margin check on the repair legs, with the survivors netted, and reports `:repair/insufficient-base` or `:repair/insufficient-usdc`.
  - The final guard (`revalidate-repair`) calls `bound-errors`, so it inherits the check.

## Validation

- `npm run gates` passes.
- `npm run test:vol-range` passes.
- Regression tests are in `test/hyperopen/vol_range/perp_resting_orders_margin_test.cljs`. They cover the audit's planner counterexamples on both sides, and both repair failure modes: survivors consuming the long, and a sell priced above the mid. Each fails with the batch's source changes reversed and passes with them applied.
- No Playwright changes.

## Decision Log

- 2026-12-08: resting orders that already open a position are not charged again. Hyperliquid holds margin for resting orders that open, and the snapshot's `withdrawable` is net of it, so only the new orders' increment is checked against the capacity.
- 2026-12-08: repair margin shortfalls reuse the existing `:repair/insufficient-base` and `:repair/insufficient-usdc` codes. A new code would need contract and copy changes. These shortfalls are never turned into `:repair/funds-pending`, because pending reservations do not explain a margin shortfall.

## Progress

- [x] Planner margin nets resting orders on both sides.
- [x] Repair review and final guard run the rung-priced margin check.
- [x] Regression tests with a red check against the old source.
- [x] Gates and Vol Range tests pass.

## Surprises & Discoveries

- The planner already netted resting sells for the "Resting sells already cover your long" hint (`sellable-excess`). Only the admission check skipped the netting.

## Outcomes & Retrospective

Both batch-7 findings are fixed with regression tests.

Left open: the repair margin check uses the snapshot's capacity without subtracting pending reservations from earlier operations. Hyperliquid's own margin hold for orders that have landed is already in `withdrawable`.
