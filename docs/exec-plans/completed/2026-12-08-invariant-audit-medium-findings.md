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
- 39 were live. After the fourth follow-up on 2026-12-09, all 39 are fixed as stated. The judgment calls behind the last five are recorded under "Partial findings completed on 2026-12-09". None are held.
  - The first pass reported "34 fixed, 5 partial, 4 untouched", which sums to 43. The correct first-pass count was 30 fixed, 5 partial and 4 untouched.
- Partly addressed until the fourth follow-up (see "Partial findings completed on 2026-12-09"):
  - trading-core-3: the displayed max matched what is sent, but the estimate was measured from the mid.
  - trading-core-9: only float slack was fixed.
  - account-equity-9: daily rows were fixed; the tolerance shadow was left.
  - fills-ledger-12: the misleading copy was fixed; mixed markets were still consolidated.
  - portfolio-metrics-8: the base was interpolated at the boundary, but an estimated base still reported `:ok`.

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
| c06e6e6ea | account-equity-9 (tolerance shadow) |
| 1086cd4d5 | portfolio-metrics-8 (estimated base marked low-confidence) |
| c6fbb89de | fills-ledger-12 (basket toast) |
| a4959ab99 | trading-core-3 (estimate reference and fill check) |
| 39705737d | trading-core-9 (100% spot market buy) |

## Behaviour changes worth knowing

- Funding wire amounts are floored exactly at the asset's precision. MAX, available and max texts now floor instead of round.
- Hyperunit lifecycle polling ignores operations created more than 120 s before polling started.
- The default funding-history window is open-ended. Typing an end time closes it; clearing the end reopens it.
- Four or more same-side fills across several markets within 10 s show a basket toast: "N fills · Bought M markets" and the total notional, no size or average price. The consolidated toast is always one market.
- The order ticket's max slippage shows the bound actually sent, 5% by default, where it used to show a fixed 8%. Est is measured from the best ask or bid, the bound's reference, where it used to be measured from the mid, so it reads about half the spread lower. When the bound would cut a market order's fill short of the visible book, the footer says "Only X of Y fills within max slippage. The rest is cancelled." The order book's hover readout keeps its "Slippage vs mid".
- A 100% spot market buy is sized at the price the IOC is sent at (the best ask plus the slippage setting), so with the default 5% it buys about 4.8% less than the balance would at the ask. Limit buys and perps size as before.
- MTD to 1Y and the multi-year rows show as estimated (`~`) when the window starts between two samples more than 2 days apart, with the reason "Estimated: this window starts between two samples more than 2 days apart, so its starting value is interpolated."
- Earn realized APY leaves out interest from a row whose rebuilt balance is under the tolerance; that interest still counts in interest received.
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

Open until 2026-12-09, then completed (see "Partial findings completed on 2026-12-09"):
- trading-core-9: checking whether a 100% spot market buy is held at the slippage-raised price would mean placing an order on the venue. It is now sized so that it is placeable either way.

Left from the first pass, then completed on 2026-12-09:
- account-equity-9 tolerance shadow, trading-core-3's estimate reference and fills-ledger-12's mixed-market consolidation: see "Partial findings completed on 2026-12-09".
- opt-history-13: the shock is in equity-weight units with gross preserved. A cash-funded or gross-scaled shock were the alternatives. On 2026-12-09 the maintainer kept gross preserved, so Weight Stability tests a reallocation without changing leverage. No code change.

## Follow-ups noted, then done on 2026-12-09

- 4065404ad: `utils/parse` escaped the group symbol with two backslashes, so a "." separator never matched and de-DE "1.234,56" was rejected. Symbols are now replaced as literal strings.
- 91db2d9c9 (fills-ledger-3 reverse race): a REST fills page keeps the websocket rows no older than its newest row, unless a page row already summarises their order instant.
- 090b03710: removed `state/batch-coverage` and the slice's `:batch-available-pools`; `state/batch-available-pools` stays, as the plan uses it.

Each fix's new test fails with its source change reversed, except the removal, which has none.

## Partial findings completed on 2026-12-09

The maintainer asked to fully address the five partial findings, using judgment where something was uncertain.

- account-equity-9 (c06e6e6ea): interest from a row with no supplied balance behind it stays in `:interest` and out of `:realized-apy`, so a constant rate is recovered exactly. Crediting such a row to a balance withdrawn during its hour was tried and dropped: it breaks the constant-rate case under the model the tests use, where a withdrawal stamped inside an hour belongs to the next row.
- portfolio-metrics-8 (1086cd4d5): the interpolated base row records the gap between its samples. Over 2 days, the window's status is `:low-confidence` with reason `:interpolated-window-base`. A sample on the boundary or a daily series stays `:ok`. The boundary rule now matches `history/bounded-summary-window` for supplied curves: a row exactly on the boundary is the base. Judgment: 2 days, so a daily series missing a day is not flagged.
- fills-ledger-12 (c6fbb89de): a mixed-market same-side burst is the `:basket` variant. A test pins that every `:consolidated` payload covers one coin and one side.
- trading-core-3 (a4959ab99): Est uses the best level of the swept book. `order-summary` adds `:slippage-max-fillable-size` (the size the bound lets fill, when that is less than the visible book gives) and `:requested-size`; the VM contract gains the nilable `:slippage-warning`. Judgment: keep the wire price at best × (1 ± s) rather than move it to the mid, as Hyperliquid's Python SDK does, so nothing sent to the venue changes.
- trading-core-9 (39705737d): a background research pass found no statement of Hyperliquid's spot hold rule in its docs, its error list (`InsufficientSpotBalance`) or the reconstructed node source (`SpotBalance {total, hold, entry_ntl}`). Spot market buys are therefore sized at the sent limit, which is placeable under either rule. Spot buy fees are taken in the bought token (the Vol Range spec's base-token fees), so no USDC is reserved for them. Judgment calls: perps are unchanged, because the margining doc measures margin at mark and no rejections are known; the manual-entry affordability gate still checks the best ask, so an unproven rule does not block typed orders. The float-slack exact-fit tests now use limit orders, and the best-ask-tick re-projection test ticks 10% instead of 5%, beyond the new sizing margin.

## Validation

- `npm run gates` and `npm run test:vol-range` were run on the final tree.
- The decision follow-up was red-checked: each new test fails with its source change reversed.
- Browser, read-only spectate: HLP's deposit modal reads "The deposit lock-up period is 4 days." The 0% drawdown row is unit-tested only.
- After the fourth follow-up (the five partial findings): `npm run gates` passed 34/34 (8,821 tests in `npm test`) and `npm run test:vol-range` ran 1,671 tests with 0 failures. Each fix's new tests fail with its source change reversed. The slippage tests moved to `market_slippage_test.cljs` to keep `market_summary_test.cljs` under the 500-line limit, and the `fills.cljs` size exception rose from 522 to 534 for the basket variant.
- After the third follow-up (dust periods and the three noted bugs): `npm run gates` passed 34/34 (8,813 tests in `npm test`) and `npm run test:vol-range` ran 1,666 tests with 0 failures. `formal.clj verify` passes for portfolio-returns-estimator; the Lean model works in whole dollars, where a balance below $1 already returns 0, so it is unchanged.
- After the 2026-12-09 follow-up: `npm run gates` passed 34/34 and `npm run test:vol-range` ran 1,666 tests with 0 failures. No vault or tear-sheet view test moved. The Playwright fee-schedule assertion was updated, and on 2026-12-09 it passed.
- After the decision follow-up: `npm run gates` passed 34/34 (9,637 tests) and `npm run test:vol-range` ran 1,666 tests with 0 failures. Three vault-page view tests that pinned the old lock-up and the hidden drawdown row were updated (53c04c404).
- `npm run gates`: 34/34 pass (9,629 tests). `npm run test:vol-range`: 1,663 tests, 0 failures.
- Browser, read-only spectate on the dev build:
  - The market ticket shows "Est 0.0035% / Max 5.00%".
  - A HYPE/USDC spot ticket on an account with a HYPE perp short shows "Current position 0.0000 @107"; before the fix it showed the perp short.
- Not browser-checked: fill toasts, funding modals, the vault deposit modal, the margin-rec batch panel, the TP/SL modal and Earn ledger signs. Unit tests only.
- Playwright first could not run: stray `node_modules/node_modules` links in the main checkout and in this worktree's own `node_modules`, pointing at another worktree, made it load a second copy. The maintainer removed both on 2026-12-09. Then, against this branch's dev build: the fee-schedule test (with the updated `0.004%`) and the expanded trade blotter test pass, and the `@smoke` suite passes 41 of 46. The 5 failures (three optimizer draft-menu tests expecting 4 objective options where the menu renders 5, and two outcome-market tests expecting live prices such as "France 41%") fail the same way on `main` at 74a0f347a, so they predate this branch.
- The five stale smoke tests were then fixed (00f97ea91, dc95e5b61, 93bd69c7b, 53d5d1962):
  - Two were real layout bugs. From xl up, the draft Add asset popover opened off the left edge (x = -131 at 1280); it now opens rightward there. The objective menu ran past the window at 768 and under the fixed footer; it now measures the room above the footer and its body scrolls.
  - Three were stale tests. The objective menu shows five objectives since Equal Risk. The results rail hides return views under Minimum risk since dc61ee1bc. The outcome seed lacked the tight books, side aliases and candle stubs the app now reads, and named the chart by coin id instead of its label.
  - The `@smoke` suite then passed 46 of 46. The diagnostics popover test, which checks the "Copied" clipboard state, failed once as the first test of the run and passed on rerun.
  - `npm run gates` passed 34/34 (8,824 tests) and `npm run test:vol-range` ran 1,671 tests with 0 failures.
  - Eight non-smoke `@regression` tests in `trade-regressions.spec.mjs` failed the same way with and without those changes. They were then fixed (89e52e9f8, 4169ab31c, 051e298e6):
    - Three outcome tests expected the order book in dollars and payouts in USDH. The book shows cents since cbbaa730a, and the tooltip says USDC since cdb3e5c81.
    - Three vault tests stubbed and counted `webData2`, which the vault page no longer calls. They now stub its `clearinghouseState` request.
    - The BTC icon and trading-settings tests timed out reading the debug snapshot. Every outcome market carried the catalog-wide outcome and question indexes, which nothing reads, so the snapshot serialized about 200 MB of JSON. The markets no longer carry them, and the app state in the snapshot is about 3 MB.
    - `trade-regressions`, `outcome-markets` and `account-tab-lazy-module` then passed 61 of 61, and `@smoke` passed 46 of 46. `npm run gates` passed 34/34 (8,825 tests) and `npm run test:vol-range` ran 1,671 tests with 0 failures.
