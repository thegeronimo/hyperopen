# High-severity audit batch 6: lending value and unpriced debt

Durable context: direct maintainer request on 2026-12-08, batch 6 of the 43 high-severity findings from the 2026-12-07 money-path invariant audit. Batches 1 to 5 are in `docs/exec-plans/completed/2026-12-08-invariant-audit-high-batch-*.md`.

## Purpose

HyperCore lending counted as zero whenever it could not be valued, and that zero looked like a real figure:

- The classic Account Equity total and the portfolio Total Equity left out supplied funds in several cases:
  - while lending loaded after an account switch;
  - for good after a failed user-state read;
  - when positions arrived before the reserves that price them.
- An unpriced borrow read as no debt. Health showed none, the full borrow limit was on offer, and every unit of collateral could be withdrawn.

## Scope and acceptance criteria

- [x] account-equity-1:
  - `bl-account/net-earn-usd` returns 0 with no account shown. It returns nil when the stored lending state is another account's, still loading, failed, or not fully priced.
  - The classic Account Equity total and `compute-total-equity` (top-up off) require a number. The portfolio Earn Balance row shows "--" while unknown.
- [x] account-equity-7:
  - The projections' `total-usd` and `model/borrowed-usd` return nil while any non-zero leg has no oracle price.
  - `model/health` and `health-after` mark a nil borrow `:debt-unknown?` and report nothing derived from it.
  - The Earn summary labels health "Prices loading".
  - The modal preview shows "--" instead of "No debt".
  - Borrow and withdraw are refused while debt is unknown, and withdraw also when the token has no reserve. The refusal applies even at max. Repay and supply stay open.

## Validation

- `npm run gates` passes.
- `npm run test:vol-range` passes.
- Regression tests are in `test/hyperopen/borrow_lend/unknown_lending_value_test.cljs`. They cover:
  - the account switch, the failed read, positions arriving before reserves in either order, and a never-lent account getting a total once its empty lending loads (without resetting the metrics cache between reads);
  - the unpriced-borrow health, modal maxima and submit refusals.
- Each test fails with the batch's source changes reversed and passes with them applied.
- Updated pinned tests:
  - `another-accounts-lending-is-not-counted-test` now expects an unknown total rather than one that omits lending.
  - The earn-balance helper case for another account now expects nil.
- Classic-total fixtures in the account-equity, portfolio, funds-locations and trade-view tests now include a loaded, empty lending state for their account. The shared `funding.test-support.hyperevm-transfer/state` carries one too.
- No Playwright changes. No browser QA was run: the visible changes are "--" and "Prices loading" in states the fixtures cover.

## Decision Log

- 2026-12-08: unknown lending blanks the total rather than showing a partial figure. This matches the vault leg ("Unknown is never zero"), and the audit's leak guard still holds, because another account's value is unknown, not counted.
- 2026-12-08: borrow and withdraw are refused while debt is unknown, not just capped. A nil modal maximum means "no cap" to the validator, so failing closed needs an explicit refusal, placed above the max path.
- 2026-12-08: a token whose LTV is 0 and known can still be withdrawn in full, since it backs no borrow. Only a missing reserve blocks withdraw.

## Progress

- [x] Lending value unknown until loaded and priced.
- [x] Unpriced debt propagates as unknown through health and modal limits.
- [x] Regression tests with a red check against the old source.
- [x] Gates and Vol Range tests pass.

## Surprises & Discoveries

- The bootstrap fetch uses the effective account address (`address_watcher` reads `effective-account-address`), the same one `user-state-current?` compares against. Spectating or switching subaccounts therefore refetches lending, and the total returns once it loads.

## Outcomes & Retrospective

Both batch-6 findings are fixed with regression tests.

Left open:

- A failed lending read (reserves or user state) now leaves the classic total at "--" until the next fetch: an account switch, the Earn route, or a reload. Before, it showed a figure missing the lending value. Nothing retries a failed read on a timer.
