# Position risk and volatility v1.1

## Purpose and scope

Implement the serverless release in the 20 December 2026 HyperOpen Position Risk and Volatility specification, PDF figures 1 and 2 and Markdown §§1–15, against df782f894. Native linear crypto perpetuals only. Keep Standard as the default with its original PNL and share controls. Preserve order entry, signing, margin recommendations and closed-trade exports. Gate position analytics and market volatility independently. Hold GARCH and the selector until the offline validation in §§14–16 passes.

## Context References

Direct user request in this session (2026-12-20) to implement the revised position risk features, with progressive disclosure for novice and advanced traders. See `src/hyperopen/position_risk/` and `test/hyperopen/position_risk/analytics_test.cljs`.

## Progress

- [x] Review both v1.1 artifacts, inspect the terminal, public data contracts, existing storage and request paths.
- [x] Reconcile individual executions to signed size and entry. Implement position segments, coverage, gross and net math, timed observations, forecast and liquidation policies with deterministic tests.
- [x] Connect the read-only request budget, UTC sampling, local checkpoint recovery, browser reminders and context invalidation.
- [x] Integrate Standard details, the sortable Risk view and market statistics on desktop and mobile.
- [x] Run focused scenarios, desktop and 390 px Playwright flows and npm run gates. Record limitations and rollout checks.

## Interface

Keep the dark terminal's compact rows, aligned figures and existing side colors. Lead with the sortable book, then one gross path next to time, costs and a review action. Place EWMA between open interest and funding. Use row expansion, chart inspection and a pinned popover or mobile sheet to reveal detail without leaving the trade.

## Surprises & Discoveries

The current checkout exactly matches the handoff revision. The built-in owner-based market subscription already timestamps raw observations. Existing funding UI state can coordinate the two panels.

## Decision Log

The existing chart can merge time-aggregated fills. Request individual fills in an independent window and invalidate on user fill activity. Reuse the active asset context owner's mark feed and its receipt clock. Never infer continuity from identical snapshots. Prefer missing figures to interpolating through a data gap. Treat historical candles as lower confidence until paired measurements exist. Keep advisory timers local, with no trading effects.

## Validation and acceptance

Exercise P1–8 and H1–3 from the handoff, V2–4 against unrounded calculations, U1–2 across breakpoints and existing funding / position regressions. Include both directions, stale data, missing costs, a flip, a late fill, duplicate timestamps, competing tabs and storage failures. Verify a disconnected wallet can inspect a market. Rollback uses separate Closure defines.

## Files and ownership

- `src/hyperopen/position_risk/` contains trade identity and accounting in `trade.cljs`, observation policies in `history.cljs`, forecasting in `volatility.cljs`, UI policy in `controls.cljs`, and the adapters in `runtime.cljs`, `replay.cljs`, `requests.cljs`, `storage.cljs` and `reminders.cljs`.
- Under `src/hyperopen/`, the launch and action wiring uses `config.cljs`, `core.cljs`, `pnl_share/round_trips.cljs`, `account/history/surface_actions.cljs`, `runtime/collaborators/account_history.cljs`, `schema/contracts/action_args.cljs` and `schema/runtime_registration/trade.cljs`.
- Under `src/hyperopen/views/account_info/`, the positions interface uses `mobile_cards.cljs`, `tab_actions.cljs`, `vm.cljs`, `risk_chart.cljs`, `risk_detail.cljs`, `risk_format.cljs`, `tabs/positions.cljs` and `tabs/positions/{desktop,mobile,risk}.cljs`.
- Under `src/hyperopen/`, the header, layout and notices use `asset_selector/{actions,funding_drafts}.cljs`, `views/active_asset_view.cljs`, `views/active_asset/{funding_tooltip_runtime,row,vm,volatility}.cljs`, `views/trade_view.cljs` and `views/trade_view/layout_state.cljs`.
- Verification uses `test/test_runner_generated.cljs`, `test/hyperopen/position_risk/analytics_test.cljs`, `test/hyperopen/views/account_info/tabs/positions/mobile_test.cljs`, `test/hyperopen/views/active_asset/row_test.cljs`, `tools/playwright/test/{mobile-regressions,position-risk}.spec.mjs` and `tools/position-risk/{calibrate,test_calibrate}.py`.

## Local data and rollout

The independent build switches are `hyperopen.config/POSITION_RISK` and `hyperopen.config/MARKET_VOLATILITY`. Both default to true. Disabling position analytics leaves the standalone header available. Disabling volatility removes the dependent risk columns and details. Browser history uses the versioned `hyperopen-position-risk` IndexedDB. Each hourly prune targets 48 hours of 5-second observations, with at most 4,096 packed chunks (45 MiB) and about 16 MiB of serialized trade data. Browser overhead and interim writes make this a budget estimate. Clearing history in the detail help removes checkpoints and marks across local accounts, leaving reminders intact.

Use `python3 -B tools/position-risk/calibrate.py < pairs.jsonl` on paired replays of the same fills and observation window. Each input line contains an opaque unique `pair_id`, `market`, `liquidity`, `interval` (1m, 3m, 5m or 15m), positive dollar `max_notional` and the two results `marks` and `candles`. Each result carries `mae` and `mfe` in dollars, `underwater_ms` and `coverage`. The tool includes sampled marks matched to estimated candles, counts exclusions, and produces separate market and liquidity summaries. It uses absolute errors, nearest-rank p95 and the handoff's 100-pair and 5 bp thresholds. Use anonymized data without addresses or fill records. The output is advisory and has no automatic effect on the live label.

## Outcomes & Retrospective

The complete `npm run gates` invocation passed all 38 checks with 12,176 tests and 63,570 assertions. The 36 setup, policy, tooling and compile steps passed. `npm test` passed 11,106 tests with 59,630 assertions and `npm run test:websocket` passed 734 tests with 3,609 assertions. The last two popover focus and identity changes landed during that run. After those edits, `npx shadow-cljs --force-spawn compile app` reported zero warnings and `npm run lint:namespace-boundaries`, `npm run lint:hiccup`, `python3 -B -m unittest discover -s tools/position-risk` and `git diff --check` passed.

The browser suite used `npm run css:build`, the compiled app, the static server and `npx playwright test` with one Chromium worker. All five scenarios in `position-risk.spec.mjs` passed in the final rerun. Nine targeted existing-surface scenarios passed across `mobile-regressions.spec.mjs`, `pnl-share-card.spec.mjs` and `trade-regressions.spec.mjs`. They cover mobile layout and permissions, TP/SL, margin, P&L sharing, funding and the market strip. The deterministic BTC example showed $5,000 gross, $7,000 giveback, $4,937 net and 18 minutes to review. After reload in two tabs, both showed 12 minutes overdue and only one alerted after fresh data returned. The market-switch fixture verifies that an unavailable ETH estimate stays blank.

General release requires paired candle and mark measurements by interval and liquidity, the five-trader comprehension study, and privacy-safe aggregate diagnostics. The separate model study needs 90 warm-up days, 90 validation days and at least 365 held-out days per market. A single exchange snapshot cannot justify a model change.
