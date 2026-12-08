# High-severity audit batch 8: optimizer execution and vault funding

Durable context: direct maintainer request on 2026-12-08, batch 8 of the 43 high-severity findings from the 2026-12-07 money-path invariant audit. Batches 1 to 7 are in `docs/exec-plans/completed/2026-12-08-invariant-audit-high-batch-*.md`.

## Purpose

Three ways the optimizer's execution paths reported or planned something the exchange would not do:

- **Pause (opt-rebalance-exec-8):** pausing a run recorded it as fully executed. The rows the pause held back could not be resumed.
- **Spot exit (opt-rebalance-exec-9):** exiting a spot holding sold the whole balance, including the part held by open orders, so the venue refused the leg.
- **Vault rebalance (vaults-2):** deposits were planned from gross withdrawals. Hyperliquid keeps the leader's commission on the profit in a withdrawal, so the last deposit could exceed the cash that arrived.

## Scope and acceptance criteria

- [x] opt-rebalance-exec-8:
  - `execution/final-ledger-status` counts rows a pause held back (`:skipped :aborted`).
    - With accepted orders, the run is `:partially-executed`.
    - With none, it is `:blocked`, which is terminal and shows the halted band without a failure message.
  - `recoverable-row` re-arms paused rows as `:ready`, so Resume sends them.
  - The outcome toast says "Execution paused".
  - The Execution tab band reads "Execution paused — N filled · M not sent". Resume starts from the first unsent row, and the run total counts paused rows.
- [x] opt-rebalance-exec-9:
  - The wire and plan-intent caps at the unheld balance were already in place from f55137329.
  - `execution-sizing/sized-row` now also scales a capped leg's notional and cost with its quantity, so the Execution tab shows what will actually be sold.
- [x] vaults-2:
  - `plan/build-plan` reads each holding's `:withdraw-fee`, the fraction of a withdrawal the leader keeps. It shares out only cash plus net withdrawals and reports `:totals :commission`.
  - `model/withdraw-fee` = the leader's profit share × the profit part of the position, which is `pnl / vault-equity` from this wallet's own follower state.
    - The whole withdrawal counts as profit when the follower state is missing.
    - The fee is 0 for the vault's own leader.
  - The limits read now asks `vaultDetails` with `user`, so the follower state comes back. The dedupe key includes the wallet.
  - A withdrawing vault whose profit share is unknown blocks the sheet: "Couldn't read <vault>'s leader commission."
  - The sheet footer shows "Leader commission (est.)".

## Validation

- `npm run gates` passes.
- `npm run test:vol-range` passes.
- Regression tests:
  - `test/hyperopen/portfolio/optimizer/application/paused_run_resume_test.cljs` covers ledger status, scenario status, the pause flag ending with the run, resume re-arming, the Resume action, and the spot exit through to the wire and the shown notional.
  - `test/hyperopen/portfolio/optimizer/application/vault_funding_commission_test.cljs` covers the audit case (1,000 withdrawn nets 950), missing or foreign follower state, a percent-valued share, the leader, the fresh read, the unknown-share block, and net conservation in the planner.
  - Two Execution-tab cases in `execution_tab_test.cljs` cover a paused run with fills and one paused before any send.
- Each new test fails with the batch's source changes reversed and passes with them applied. The spot-exit wire assertions already passed before this batch; only the shown notional failed.
- The vault funding fixture now carries details for the held vault: a 10% share and no profit, so a fee of 0.
- No Playwright changes. No browser QA was run.

## Decision Log

- 2026-12-08: a run paused before any order was sent ends `:blocked`, not `:failed`. `:failed` would show "Execution failed before any rows submitted." Nothing failed.
- 2026-12-08: a commission estimate errs toward depositing less. Missing follower state counts the whole withdrawal as profit, which leaves cash idle rather than over-depositing. No repo source gives a default profit share, so an unknown share blocks the sheet instead of guessing one.
- 2026-12-08: the commission formula is profit share × (pnl / equity) × withdrawal. This follows `docs/exec-plans/completed/2026-10-04-vault-deposit-position-band.md`: cost basis = `vaultEquity − pnl`, and ledger withdrawals carry `basis`, `commission` and `netWithdrawnUsd`. Raw `leaderCommission` is a fraction (fixtures show "0.2"); values over 1 are read as percent.

## Progress

- [x] Pause lands halted and resumable.
- [x] Capped legs show their capped notional.
- [x] Vault deposits planned from net withdrawals.
- [x] Regression tests with a red check against the old source.
- [x] Gates and Vol Range tests pass.

## Surprises & Discoveries

- The pause flag needs no reset on Resume. Both `begin-execution-state` and `apply-execution-ledger` replace the whole execution map, so the flag ends with the paused run.
- `sized-row` already capped the spot exit (f55137329). The audit's archived test still failed only on the preview quantity.

## Outcomes & Retrospective

All three batch-8 findings are fixed with regression tests.

Left open:

- The rebalance preview rows (before staging) still show the uncapped spot-exit quantity. The Execution tab plan rows, the intent and the wire are capped.
- The commission estimate can drift if the vault's P&L moves between the limits read and the send. Hyperliquid's `closingCost` on a withdrawal is not planned for. The runner still sends fixed deposit sizes, so either can leave the last deposit refused and the run partial.
