# Medium-severity audit findings

Durable context: direct maintainer request on 2026-12-08, after the 43 high-severity findings and the open decisions were settled (`2026-12-08-invariant-audit-high-batch-*.md`, `2026-12-08-audit-open-decisions-long-only-backtest-liquidation.md`). The 2026-12-07 money-path invariant audit marked 41 findings medium.

## Method

The archived counterexample tests predate the high-severity fixes, so a failing archived test was not taken as proof. Each finding was re-checked against `3fcc42d46` in nine batches with disjoint files. Each batch ran in its own worktree and was classified as fixed, stale, or an owner decision. The fixes were then re-read, applied, and committed batch by batch here. Each fix has a regression test in the normal test tree.

Red checks:
- Each batch's subagent red-checked its own tests.
- One combined pass ran on the final tree: every modified src file since 3fcc42d46 was reversed and `npm test` run, giving 169 failures and 14 errors. Every batch's new tests appear among them.
- Two things could not be red-checked because the functions are new: the Vol Range base-token rule, which only its simulator scenario covers, and the direct `signed-gross-return/max-return` assertions. The Vol Range repair call sites have no test of their own.

## Outcome

- trading-core-7 already passed: an earlier high-severity fix had covered it.
- funding-transfers-7 was stale. cd5b38983 already reads the Unit spot coin (UBTC) for withdraw availability.
- 39 were live. After the third decision follow-up, 34 are fixed as stated and 5 are partly addressed. None are held.
  - The first pass reported "34 fixed, 5 partial, 4 untouched", which sums to 43. The correct first-pass count was 30 fixed, 5 partial and 4 untouched.
- Partly addressed:
  - trading-core-3: the displayed max now matches what is sent. The 5% default stays. The estimate's reference price is left open.
  - trading-core-9: only float slack is fixed. The finding's own case, size × the slippage-raised IOC price (and margin + fee) exceeding the balance, is not addressed.
  - account-equity-9: daily rows are fixed. The tolerance shadow is left, as recommended.
  - fills-ledger-12: the misleading copy is fixed. The mixed-market grouping the finding objected to is kept.
  - portfolio-metrics-8: on a sampled balance curve the window base is now the curve at the boundary, so a sample on the boundary is the base. Between samples the base is an estimate, so dropping a pre-window sample can still move a window's return.

| Commit | Findings |
|---|---|
| 510754fd5 | vaults-8, vaults-13, vaults-14, account-equity-6 |
| cfcc8e264 | portfolio-metrics-3, account-equity-9 (daily rows), portfolio-metrics-6 (screener) |
| e6b5c57c9 | fills-ledger-1, -2, -3, -5, -12, margin-rec-9 |
| 745fa1fe2 | margin-rec-4, margin-rec-12, opt-rebalance-exec-11 |
| 10288b1f9 | opt-objectives-2, -4, -5, -7, -15 |
| dea96294c | funding-transfers-2, -3, -8 |
| f8b8f0dee | trading-core-3 (displayed max), -4, -9 (float slack), -13, position-history-11 |
| 4852aec95 | opt-risk-3, opt-objectives-13, opt-history-13 |
| 2be2154a5 | vol-range-plan-3 (spot/perp and base token), -13, -15 |
| 68b6dc0e5, 53c04c404 | vaults-9, portfolio-metrics-6 (tear sheet) |
| 7d3156231 | portfolio-metrics-5 (flow screen) |
| d9b50e6e6, edefec1e3 | vol-range-plan-3 (perp dex on disabled accounts) |
| a45cadeff | portfolio-metrics-8 (window base at the boundary) |
| bd576aaae | portfolio-metrics-9 (popover rebate scaling) |
| 10d36d8c9 | portfolio-metrics-5 (periods starting under $1 record 0) |

## Behaviour changes worth knowing

- Funding wire amounts are floored exactly at the asset's precision. MAX, available and max texts now floor instead of round.
- Hyperunit lifecycle polling ignores operations created more than 120 s before polling started.
- The default funding-history window is open-ended. Typing an end time closes it; clearing the end reopens it.
- A consolidated fill toast across several markets reads "Bought N markets" and shows no average price.
- The order ticket's max slippage shows the bound actually sent, 5% by default, where it used to show a fixed 8%.
- The position TP/SL modal refuses a TP or SL price at or below zero.
- Position ROE in vault activity is always 100 × returnOnEquity.
- The TP/SL modal shows its error on a typed "0", including briefly while typing "0.05".
- Send and Hyperunit-withdraw payloads now carry the token's spotMeta `weiDecimals` precision. This is not verified against the venue.
- The vault deposit modal states the policy lock-up (1 day, 4 for HLP) whatever the depositor's history.
- Every tear sheet built by the metrics engine (portfolio, vaults, optimizer) shows a never-falling series as a 0% max drawdown over 0 days, flagged low-confidence where the drawdown gate says so. The row used to be hidden.
- A period that starts from a balance under $1 counts as 0, with or without a flow. It used to record its raw ratio, e.g. +40,000% from $0.001 to $0.401.
- MTD, 3M, 6M, YTD, 1Y and the 3/5/10-year annualized rows on a supplied balance curve (portfolio, vaults, optimizer tear sheets) start from the curve at the window boundary. The value there is compounded at a steady rate between the samples on either side. They used to start from the last sample before the boundary, up to 14 days early on HLP's all-time history. Rows rebuilt from daily returns keep counting a day stamped inside the window in full.
- The fee-schedule popover scales the maker rebate as Hyperliquid's fee docs and the order ticket do (stable pair ×0.2, growth mode ×0.1, aligned quote ×1.5), and then adds it to each row's maker fee. This replaces the flat rebate copied from Hyperliquid's own popover on 2026-04-17, and the popover's figures will now differ from Hyperliquid's popover on those market types.

## Owner decisions

On 2026-12-08 the maintainer asked for the recommended defaults. Outcome per item:

Applied:
- vaults-9 (68b6dc0e5): the deposit modal states `transfer-policy/deposit-lockup-days` (1 day, 4 for HLP), the value the funding planner uses. The vault address now reaches the policy, so HLP shows 4 before its name loads.
- portfolio-metrics-6 tear sheet (68b6dc0e5): `max-drawdown-stats` reports a never-falling series as 0% over 0 days, with no dates. The status follows the engine's drawdown reliability gate. The screener still reads such a series as a firm 0% with status `:ok`.
- vol-range-plan-3 remainder (d9b50e6e6, edefec1e3): on `disabled` accounts each perp dex keeps its own USDC reservations. Hyperliquid documents separate dex balances for the standard mode but does not define `default`, so `default` stays pooled. A perp with no dex is the first dex. Under `dexAbstraction` a named dex can draw on the first dex's collateral, so perp USDC stays pooled there, as it does for an unknown mode. Tests pin the rule and each of the four call sites. Two existing repair tests fail when their namespace runs alone, with or without this change; the full suite passes them.
- trading-core-3 default: stays at 5%. No code change.

Applied in part:
- portfolio-metrics-5 (7d3156231): the flow screen divides by the real starting balance instead of `max(balance, 1)`, so a flow that swamps a dust balance makes the period indeterminate. A dust balance with no flow still records its raw ratio; a test pins that. On 2026-12-09 the maintainer chose to count periods that start below $1 as 0 (10d36d8c9). The Lean model's denominator follows: positive balance, else 0. Its whole-dollar vectors are unchanged, since every balance at or below zero already returned 0. `formal:sync` and `formal.clj verify` pass.

Held after the first follow-up, then applied at the maintainer's request on 2026-12-09:
- portfolio-metrics-8 (a45cadeff): a flat "base row more than 7 days old" rule would have hidden 6M, 1Y and 3Y on vault all-time histories. HLP's all-time series is sampled every 14 days, and on 2026-12-08 those base rows were 12.1 days before their boundaries. Instead, a series supplied as cumulative rows interpolates its base at the boundary geometrically between the samples on either side. Rows rebuilt from daily returns are left alone, so the QuantStats-parity and timestamp-anchor tests hold. Tests: a fortnightly steady series gives the steady rate from the boundary for 6M and 1Y, and a sample on the boundary is the MTD base. Both fail with interpolation switched off.
- portfolio-metrics-9 (bd576aaae): the popover passes the selected rebate through `trading-fees/adjust-percentage-rates`, the ticket's function, and adds it to each row. Three 2026-04-17 expectations were updated, as was the Playwright assertion for Spot + Aligned Quote + Stable Pair (tier 0 maker `0.0026%` → `0.004%`). A new test pins the popover's top-tier maker rate to `quote-fees` for the same negative maker rate on all nine market types; six fail on the old popover.

Still open:
- trading-core-9: checking whether a 100% spot market buy is held at the slippage-raised price would mean placing an order on the venue, so it stays open.

Still open from the first pass:
- account-equity-9 tolerance shadow: interest on a row whose balance is below the tolerance is kept. The recommendation is to leave it.
- trading-core-3: an estimate measured from the mid price against a bound measured from the best price.
- opt-history-13: the shock is in equity-weight units with gross preserved. A cash-funded or gross-scaled shock are the alternatives.
- fills-ledger-12: mixed-market consolidation is kept, as the toast ExecPlan designs it.

## Follow-ups noted, then done on 2026-12-09

- 4065404ad: `utils/parse` escaped the group symbol with two backslashes, so a "." separator never matched and de-DE "1.234,56" was rejected. Symbols are now replaced as literal strings.
- 91db2d9c9 (fills-ledger-3 reverse race): a REST fills page keeps the websocket rows no older than its newest row, unless a page row already summarises their order instant.
- 090b03710: removed `state/batch-coverage` and the slice's `:batch-available-pools`; `state/batch-available-pools` stays, as the plan uses it.

Each fix's new test fails with its source change reversed, except the removal, which has none.

## Validation

- `npm run gates` and `npm run test:vol-range` were run on the final tree.
- The decision follow-up was red-checked: each new test fails with its source change reversed.
- Browser, read-only spectate: HLP's deposit modal reads "The deposit lock-up period is 4 days." The 0% drawdown row is unit-tested only.
- After the third follow-up (dust periods and the three noted bugs): `npm run gates` passed 34/34 (8,813 tests in `npm test`) and `npm run test:vol-range` ran 1,666 tests with 0 failures. `formal.clj verify` passes for portfolio-returns-estimator; the Lean model works in whole dollars, where a balance below $1 already returns 0, so it is unchanged.
- After the 2026-12-09 follow-up: `npm run gates` passed 34/34 and `npm run test:vol-range` ran 1,666 tests with 0 failures. No vault or tear-sheet view test moved. The Playwright fee-schedule assertion was updated but not run.
- After the decision follow-up: `npm run gates` passed 34/34 (9,637 tests) and `npm run test:vol-range` ran 1,666 tests with 0 failures. Three vault-page view tests that pinned the old lock-up and the hidden drawdown row were updated (53c04c404).
- `npm run gates`: 34/34 pass (9,629 tests). `npm run test:vol-range`: 1,663 tests, 0 failures.
- Browser, read-only spectate on the dev build:
  - The market ticket shows "Est 0.0035% / Max 5.00%".
  - A HYPE/USDC spot ticket on an account with a HYPE perp short shows "Current position 0.0000 @107"; before the fix it showed the perp short.
- Not browser-checked: fill toasts, funding modals, the vault deposit modal, the margin-rec batch panel, the TP/SL modal and Earn ledger signs. Unit tests only.
- Playwright was not run. A stray `node_modules/node_modules` symlink in the main checkout, pointing at another worktree, makes Playwright load a second copy. Removing it needs the maintainer.
