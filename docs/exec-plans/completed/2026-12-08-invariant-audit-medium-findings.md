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
- 39 were live. 34 are fixed as stated. Five are only partly addressed:
  - trading-core-3: the displayed max now matches what is sent; the default and the estimate are left as decisions.
  - trading-core-9: only float slack is fixed. The finding's own case, size x the slippage-raised IOC price (and margin + fee) exceeding the balance, is not addressed.
  - portfolio-metrics-6: the screener is fixed; the tear sheet is not.
  - account-equity-9: daily rows are fixed; the tolerance shadow is not.
  - fills-ledger-12: the misleading copy is fixed, but the mixed-market grouping the finding objected to is kept.
- Four are left untouched as owner decisions: vaults-9 and portfolio-metrics-5, -8 and -9.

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
| 2be2154a5 | vol-range-plan-3, -13, -15 |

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

## Owner decisions left open

- vaults-9: the deposit modal's lock-up days come from the follower window, so a repeat depositor sees holding time plus lock-up. The alternative is the policy value. Existing tests pin the current behaviour.
- portfolio-metrics-5: `max(prev.av, 1)` in the cash-flow screen lets dust balances record huge period returns. This is deliberate and encoded in the Lean model.
- portfolio-metrics-8: window returns start from the last row before the boundary, however old it is. QuantStats parity pins the boundary rule.
- portfolio-metrics-9: the fee-schedule popover adds the maker rebate after market scaling, while the ticket scales it. Hyperliquid's own behaviour has not been checked.
- account-equity-9 tolerance shadow: interest on a row whose balance is below the tolerance is kept.
- portfolio-metrics-6 tear sheet: a never-falling series shows max drawdown as unavailable, not 0%.
- trading-core-3:
  - the default market slippage (5% sent, 8% on Hyperliquid);
  - an estimate measured from the mid price against a bound measured from the best price.
- trading-core-9: whether a 100% spot market buy fails because the venue holds size × the slippage-raised IOC price. Only float slack was fixed.
- opt-history-13: the shock is in equity-weight units with gross preserved. A cash-funded or gross-scaled shock are the alternatives.
- vol-range-plan-3: perp USDC reservations are still pooled across coins and dexes. This fails closed by over-reserving.
- fills-ledger-12: mixed-market consolidation is kept, as the toast ExecPlan designs it.

## Follow-ups noted, not done

- `utils/parse` `escape-regexp-literal` never strips a "." group separator, so de-DE "1.234,56" is rejected.
- fills-ledger-3: in the reverse race, a REST page replacing `[:orders :fills]` drops websocket rows that arrived during the request.
- `state/batch-coverage` and the slice's `:batch-available-pools` are unused in src.

## Validation

- `npm run gates` and `npm run test:vol-range` were run on the final tree.
- `npm run gates`: 34/34 pass (9,629 tests). `npm run test:vol-range`: 1,663 tests, 0 failures.
- Browser, read-only spectate on the dev build:
  - The market ticket shows "Est 0.0035% / Max 5.00%".
  - A HYPE/USDC spot ticket on an account with a HYPE perp short shows "Current position 0.0000 @107"; before the fix it showed the perp short.
- Not browser-checked: fill toasts, funding modals, the vault deposit modal, the margin-rec batch panel, the TP/SL modal and Earn ledger signs. Unit tests only.
- Playwright was not run. A stray `node_modules/node_modules` symlink in the main checkout, pointing at another worktree, makes Playwright load a second copy. Removing it needs the maintainer.
