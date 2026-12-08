# Turn every historical bug fix into a property-based regression test

This ExecPlan is a living document. The sections `Progress`, `Surprises & Discoveries`, `Decision Log`, and `Outcomes & Retrospective` must be kept up to date as work proceeds. It must be maintained in accordance with `.agents/PLANS.md` (repository root).

## Purpose / Big Picture

Hyperopen has fixed several hundred bugs since July 2025. Most fixes shipped with an example test that pins the one input that broke, which guards that exact input but not its neighbours. This change revisits every bug-fix commit in the history and, wherever the wrong behaviour can be reached from a node test, adds a `clojure.test.check` property that quantifies over the input space the bug lived in. Each property is proven to fail with its bug put back and to pass at HEAD.

After this change, `npm test` runs one `*-regression-properties-test` namespace per fixed source namespace, and the ledger at the end of this plan accounts for every candidate commit: the property that covers it, or the reason none can.

## Context References

Public refs:
- Direct user request (2026-12-07, this session): "turn every bug we've ever fixed into a property test". No GitHub issue.

Repo artifacts:
- Existing test.check suites used as the house style: `test/hyperopen/vaults/domain/transfer_policy_properties_test.cljs`, `test/hyperopen/vol_range/domain/report_matching_test.cljs`, `test/hyperopen/asset_selector/actions_property_test.cljs`.
- `tools/generate-test-runner.mjs` picks up every `test/hyperopen/**/*_test.cljs`, so new namespaces join `npm test` without registration.

Local scratch refs (non-authoritative):
- Triage records, group briefs and per-group agent reports were kept in the session scratchpad and are summarised in the ledger below.

## Context and Orientation

A candidate is any non-merge commit whose subject starts with "fix", or mentions fix, bug, regress, revert, broken, crash, wrong or incorrect: 642 commits from 2025-07-14 to 2026-12-05.

Each candidate was triaged from its diff and the code at HEAD into testable, not-testable (with a category), not-a-bug, code-gone or duplicate. A second, independent pass challenged every non-testable verdict and flipped 14 to testable.

Testable commits were grouped by the HEAD namespace holding the logic. For source namespace `hyperopen.x.y`, the properties live in `test/hyperopen/x/y_regression_properties_test.cljs` (ns `hyperopen.x.y-regression-properties-test`). A commit whose fix spans namespaces keeps its properties in its primary namespace's file.

## Plan of Work

1. Triage all 642 candidates, then challenge every rejection.
2. Per group, a writer agent in an isolated worktree writes the properties, runs them three times at HEAD, puts each bug back, preferring `git apply -R` of the fix's own `src` hunks, confirms failure, and restores `src`.
3. An independent verifier repeats the reintroduction, the whole fix and each behavioural part on its own. It rejects properties whose oracle restates the implementation, whose generator cannot reach the failing input, that are vacuous, or that are slow or flaky.
4. Rejected properties get one repair round and a re-verify.
5. The main session copies the verified files in, regenerates the runner, runs the new namespaces repeatedly for seed flakiness, and runs the required gates.

A property that fails at HEAD is a live bug. It is recorded as a finding and left out of the suite; `src` is not changed by this plan.

## Validation and Acceptance

- Every new namespace passes `npm test` and passes on at least five consecutive focused runs with fresh seeds.
- Every commit marked covered in the ledger has a verifier record showing its property failing under reintroduction of the bug.
- `npm run check`, `npm test` and `npm run test:websocket` pass.
- The ledger lists all 642 candidates.

## Progress

- [x] (2026-12-07) Candidate list built: 642 commits.
- [x] (2026-12-07) Triage: 398 testable, 173 not-testable, 46 not-a-bug, 19 code-gone, 6 duplicate.
- [x] (2026-12-07) Rejection challenge: 228 agreed, 14 flipped to testable, 2 re-categorised.
- [x] (2026-12-07) Pilot on two groups (portfolio fee schedule and actions; order signing msgpack) validated the writer/verifier loop.
- [x] (2026-12-08) Wrote and verified all 98 groups: 356 agents, one repair round with re-verify. Final verdicts: 342 confirmed, 60 rejected, 9 live-bug, 1 infeasible.
- [x] (2026-12-08) Integrated 310 new test namespaces and one support namespace plus one property added to `dev/hiccup_lint_test.clj`, and regenerated the runner.
- [x] (2026-12-08) Flake check with fresh seeds: 30 runs of the 306 namespaces matching `regression-properties` and 30 runs of the 4 whose names break that pattern. Four properties failed at HEAD on some seeds and were fixed (see Surprises); 40 more runs of every edited namespace passed. Three deftests that were not properties were removed.
- [x] (2026-12-08) Reproduced the eight live defects at HEAD in the main session or in an independent agent (see Live defects).
- [x] (2026-12-08) Ledger complete: 642 rows.
- [x] (2026-12-08) Made `npm test` hermetic against real network requests (see Decision Log).
- [x] (2026-12-08) Required gates: `npm run gates` 34/34 PASS (11,315 tests); full `npm test` passed 3 more times with real network access (10,402 tests, 0 failures); `npm run test:vol-range` passed (1,825 tests); `npm run lint:test` passed. Under `TZ=UTC`, the main suite (also with `HYPEROPEN_OPTIMIZER_WORKER_SOLVER=quadprog`, as CI coverage runs it), `vol-range-test` and `ws-test` passed. Not run: CI's Node 22 (only Node 24 is installed locally) and `coverage:check`.
- [x] Fix live defects L1 and L3 to L8 in source, each with a failing-first property. (2026-12-08)
- [x] Second repair round for the 65 partial commits: 52 confirmed by an independent verifier, 2 repairer-proven, 11 still partial. (2026-12-08)
- [ ] Close the 11 commits still partial, and live defects L2, L11 and L12, each in its own change.

## Surprises & Discoveries

- Pilot writers twice claimed `git apply -R` of the fix did not apply when it did; the verifier caught it. Writers now must quote git's error.
- The pilot verifier first marked partially covered bugs as confirmed. Verification now also reverses each behavioural part of a fix on its own, and any part that stays green is a rejection.
- A guard in the pilot compared against `"-0%"` while the buggy output is `"-0.000%"`, so it could never fire. Mutation-proving each property is what exposed it.
- The per-part reversal rule rejected about half the first-round properties, almost all for partial coverage. One repair round brought confirmed commits from 191 to 342.
- `git apply -R` of the original fix almost never applies at HEAD, because the code has moved. Nearly every reintroduction was a hand edit of the fix's behavioural parts.
- Three verifiers ran the suite repeatedly at HEAD and found flaky properties that had passed three runs: a gross floor exactly at capacity that differs by 1 ulp after re-summation, an r2 oracle that ignored the undefined single-interval case, and a lane oracle that ignored candidate de-duplication. The 30-run flake check found a fourth: a 1-ulp tie between risk modes. Fixes: keep the floor strictly inside capacity, expect `:suppressed` when r2 is nil, drop the lane property (it also restated the implementation), and compare risk modes with a relative tolerance of 1e-9.
- Several "live-bug" verdicts were really separate defects found next to a fix that is itself covered. The ledger records the commit as covered or partial and lists the defect separately.
- Two chart visible-range properties passed every isolated run but failed in the full suite. `load-persisted-visible-range!` also reads IndexedDB, and earlier tests leave a fake IndexedDB with records in it. Both properties now inject a loader that reads local storage only.
- The full suite crashed with an uncaught `TypeError: terminated` in 4 of 4 runs with real network access, while the baseline suite passed. Existing effect tests (`portfolio-optimizer-execution-test`, `portfolio-optimizer-scenarios-test`, `startup.runtime-test` and others) leave requests queued in the shared info client. Those requests reached the real Hyperliquid API, price-history and stats-data servers while later tests ran: about 14 per suite run, including a perpDexs fan-out over every perp dex. The baseline suite makes the same requests. One of them aborted mid-body and killed the run. Why only the longer suite hits the abort was not proven.

## Decision Log

- Property tests per source namespace, not per commit: keeps ~270 files instead of ~400 and keeps related invariants together. (2026-12-07)
- Live bugs found at HEAD are reported, not fixed here, so this change stays test-only. (2026-12-07)
- Repair round 2 ran in three batches under a 14M-token cap and used about 9.6M agent tokens, 1.4M of it lost to a false start: agent worktrees are cut from an old base commit, so agents must fast-forward to the working commit first. (2026-12-08)
- Superseded on 2026-12-08: the user asked for quick fixes to the live defects. L1 and L3 to L8 are fixed in source in a follow-up commit, each with a property that failed before the fix. L2 stays open: nothing in the app produces alias ids, and an honest fix needs one alias rule shared by the constraint encoder, the display frontier and the engine context. `sell-room` was tightened instead of loosening `sell-margin-errors`, so no plan that was refused is now accepted. (2026-12-08)
- A view fix counts as testable when the bug shows in the returned hiccup data (text, structure, attributes, a class token chosen by a rule); pure CSS or literal styling does not. (2026-12-07)
- Properties a verifier rejected for partial coverage stay in the suite: they pass at HEAD and catch the parts they cover. The ledger marks such a commit `partial` and does not count it as covered. (2026-12-08)
- Deftests that were not properties (a fixed example list, one fixed scenario, or an assertion the bug could not change) were removed rather than counted. (2026-12-08)
- `npm test` is now hermetic: `hyperopen.test-support.node-env` replaces `fetch` so any http(s) request logs "Blocked network request in tests: <url>" and returns a promise that never settles. Other URLs still pass through; the bundled solver loads its wasm from a `data:` URL. A rejecting fetch was tried first and crashed the vault-index path on an unhandled rejection. The leaking tests are left as they are and reported. This is the one change outside the new property files. (2026-12-08)
- Only one repair round was run. A second round for the 65 partial commits is left to the user's call, because the first full run took about 14 hours of agent time. (2026-12-08)

## Outcomes & Retrospective

Of 642 candidate commits, 412 were judged testable.
- 346 are covered: a property fails when the bug is put back and passes at HEAD. 342 were confirmed by an independent verifier. For 2 more (396038cd6e, 53c4831e71) the verifier put back every part of the fix and saw a failure, but recorded not-applicable because the writer had filed a separate live defect. 2 (13da433554, f7770d15d1) were proven by their writer only.
- 65 are partial: their properties are in the suite, but at least one behavioural part of the fix can be put back without any property failing, or the verifier judged a property unsound (oracle restates the code, generator cannot reach the failing input, vacuous, or flaky).
- 1 is not covered: 6c0765e236 was deliberately reversed by 4e901d864, so the old behaviour is now the specified one.
- The other 230 commits were not testable from node (164), not bugs (43), fixed code that no longer exists (17), or duplicates (6).

The change adds 310 test namespaces and one support namespace, and takes `npm test` from 8,624 to 10,402 tests. The new namespaces take about 105 s of the full run's 144 s.

After repair round 2 (2026-12-08): 400 of the 412 testable commits are covered (394 verifier-confirmed, 2 caught by the verifier but recorded not-applicable, 4 writer-proven only), 11 are partial and 1 is not covered. The counts earlier in this section describe the state before round 2. What remains: the 11 partial commits and live defects L2, L11 and L12.

## Live defects found at HEAD

Each was reproduced at HEAD 0e0554cfc with a concrete input, outside the agent that first reported it. L1 and L3 to L8 were fixed on 2026-12-08; the text below describes the behaviour before the fix. L2 is still live. The fixes are pinned by `domain.trading.market-live-defect-regression-properties-test`, `portfolio.optimizer.domain.live-defect-regression-properties-test` and the two `vol-range.application.plan-margin*` regression namespaces.

How each was fixed: L1, `floor-scaled` snaps to the nearest integer only when the value is within float noise of it, and floors otherwise. L3, the id collapse repeats to a fixed point and the canonical entry wins whatever the key order. L4, a percentage net band now caps the gross reach, both reaches round down to four decimals, and `fit-level` tolerates 1e-6. L5, an implausible return condemns the return before it as well as the one after. L6, a percent size that truncates to zero lots clears the size. L7, a blank dex name reads as the plain perps account. L8, `sell-room` budgets the quote fee on the whole sell, so the shortcut is slightly smaller and always plans.

- L1. Integer order prices go out above the input. `hyperopen.domain.trading.market/floor-scaled` (market.cljs:216-220) adds |scaled|·1e-12 before flooring. Once price·10^decimals reaches about 1e12, that pushes the floor up one unit. Integer inputs skip the sig-fig pass, so `canonical-order-price-string` returns "1000000.000001" for a perp with szDecimals 0 at 1000000, "999939.000001" at 999939, and "10000.00000001" for a spot market with szDecimals 0 at 10000. The exchange rejects such a price: more than 5 significant figures, above the user's limit. Only very high prices on low-szDecimals markets reach it.
- L2. Optimizer allowlist ignores alias ids. `domain/constraints.cljs:75` and `application/display_frontier.cljs:6-16` match `:instrument-id` exactly, while `engine/context.cljs` is alias-aware. Universe [hl:perp:BTC, hl:perp:ETH] with allowlist ["hl:perp:BTC"] encodes no instruments and ends in `:constraint-presolve`. Universe [hl:perp:BTC, perp:ETH] with allowlist ["perp:BTC"] throws "No item 0 in vector of length 0" from objectives via display_frontier.cljs:129. Latent: no app flow found puts "hl:" ids into `:instrument-id`; only fixtures do.
- L3. Doubled-dex migration edge cases. `contracts/migrations.cljs` `canonicalize-id-keyed-map` keeps the doubled entry when its key iterates first ({"perp:a:a:A" :doubled, "perp:a:A" :canonical} gives {"perp:a:A" :doubled}), which contradicts its docstring. `canonical-doubled-dex-id` is not idempotent on triple-prefixed ids ("perp:X:X:X:a" becomes "perp:X:X:a", then "perp:X:a"); that input is contrived.
- L4. Exposure-map drag ratchet with a percentage net band. `domain/exposure_policy.cljs:294-301`. With `:net-band-pct 0.29`, holding the pointer at the low-gross corner re-fits the axis on every drag, {3,2} to {5,3} to {10,5} to {20,10}, because round4(2/1.29) = 1.5504 and 1.5504·1.29 > 2. With `:net-band-pct 0.51` at zoom 2, a top-edge drag overflows the net extent, because net reach is floored at 0 while gross stays at the axis maximum, and the axis grows 10 to 20 to 40 to overflow. Both break the "dragging never re-fits" contract.
- L5. A downward price spike still poisons point-level returns. `domain/return_plausibility.cljs:82` `contaminated-return-indices` condemns only the implausible return and the one after it. For returns [49 -0.98 0 0 -0.98 49 0], `calendar/point-return-map` keeps the -98% return into the corrupt close at index 4. `simple-return-series` uses the two-sided `contaminated-pair-indices` and handles it.
- L6. Percent sizing shows a false "Not enough USDC" after the ask moves. `domain/trading/market.cljs:500` returns the old form (`:else normalized-form`) when the re-derived percent size truncates to zero lots. A 60% spot buy with 14 USDC and szDecimals 2 is valid at 744.69. After a tick to 1400.0172 and `reconcile-active-order-form`, it keeps size 0.01 and shows `:spot/insufficient-usdc`. A 100% buy at 1399 that ticks to 1401 does the same. Any balance under two lots can hit it.
- L7. Whitespace-only dex in the vol-range margin message. `vol_range/application/plan_margin.cljs:25` tests `(seq dex)`, so dex " " gives "No margin in your   perps account." Cosmetic, and only if a blank dex name reaches the scope.
- L8. Vol-range sell shortcut refused at its own quantity. A perp long of 8 with withdrawable 2, leverage 5 and protected core -10 has `sellable-excess` "8.11". A plan at 8.11 is refused with `:plan/insufficient-margin` (required 10.01043448, available 10); 8.1 is ready. `sell-margin-errors` (plan_margin.cljs:70) reserves the quote fee on the whole sell, closing part included, while `sell-room` (plan_margin.cljs:90) budgets it only on the short part.

### Found in repair round 2

- L4, residual, fixed. The first fix held in `point->targets` but a drag through `set-portfolio-optimizer-exposure-point` still re-fitted the axis: the stored policy rounds the gross midpoint and band to four decimals, which pushed the net need up to 1e-4 past the axis. Constraints {:gross-max 3.6 :gross-min 0 :net-band-pct 0.47} with the pointer at the low-gross corner went from axis {5,3} to {10,5}. `fit-level` now tolerates 2e-4, and the drag property covers percentage bands through the action.
- L9, fixed. The infeasible panel's Set gross floor button wrote a floor one ulp above capacity (0.87 against three 0.29 caps summing to 0.8699999999999999) and the encoder rejected it with `:gross-floor-exceeds-capacity`. The capacity comparison in `domain/constraints.cljs` now tolerates 1e-9.
- L10, fixed. Vault deposit MAX read one cent low for about 6.6% of exact-cent balances (withdrawable 0.29 gave 0.28) because `vaults/detail/transfer.cljs` floored `float * 100` without forgiving float error.
- L11, open, reported by a repair agent and not reproduced by the main session. `portfolio/metrics/builder/window.cljs` `window-cagr-from-cumulative` passes rows shaped {:time-ms :percent :factor} to `history/cumulative-rows->irregular-intervals`, whose parser reads only :value, :pnl and account-value keys, so the 3, 5 and 10 year annualised returns are always nil.
- L12, open, reported by a repair agent and not reproduced by the main session. `portfolio/metrics/builder/core.cljs` `calmar` calls `drawdown/calmar` without :years, so the pipeline Calmar annualises by sample count, which is what c17b3499c7 removed elsewhere.

## Ledger

All 642 candidate commits, oldest first. Test namespaces are given without the `hyperopen.` prefix and the `-regression-properties-test` suffix. States: covered 346, not testable 164, partial 65, not a bug 43, code gone 17, duplicate 6, not covered 1.

`covered` means an independent verifier put the bug back and saw the property fail, unless the note says writer-proven. `partial` means the properties pass at HEAD and catch some of the fix, but the verifier could put back at least one part of the fix without any property failing, or found a soundness problem with the named reason.

| Date | Commit | Subject | State | Properties | Note |
| --- | --- | --- | --- | --- | --- |
| 2025-07-14 | `1c251f303f` | fix: update event handler syntax for Replicant and clean up welcome message | code gone |  | Early demo page in core.cljs (:onclick -> :on {:click}); that welcome view no longer exists and the DOM handler wiring needs a real Replicant render. |
| 2025-07-14 | `3748482cb7` | Revert "fix hot reloading" | not a bug |  | Pure revert of 878fb32f6f; dev-time hot-reload behaviour only. |
| 2025-07-14 | `878fb32f6f` | fix hot reloading | not a bug |  | Dev hot-reload tweak in core.cljs, reverted by 3748482cb7 (state should persist between reloads); no behavioural rule to assert. |
| 2025-07-17 | `3daa7cf401` | fix: 24h change color indicator now properly shows green for positive values | covered | `views.active-asset.row` |  |
| 2025-07-17 | `b08ae33953` | fix: resolve websocket data flow and nested render issues | code gone |  | Ad-hoc setTimeout/store-swap handler in core.cljs and old :ctx extraction were replaced by the market_live_projection / market_projection_runtime p... |
| 2025-07-18 | `0ebd570c7b` | fix: make asset selector layout inline instead of stacked | not testable |  | css-or-visual-only: Layout/padding change from stacked to inline rows; correctness is visual. |
| 2025-07-18 | `1454e9852d` | fix ask sort | covered | `websocket.orderbook-policy` |  |
| 2025-07-18 | `520158b3d6` | fix: correct spread calculation by using last asks for best ask price | covered | `websocket.orderbook-policy` |  |
| 2025-07-18 | `76a2871d08` | fix: resolve orderbook UI data display issues | covered | `websocket.orderbook-policy` |  |
| 2025-07-18 | `8cd3b37970` | fix: correct orderbook cumulative totals calculation and display order | covered | `websocket.orderbook-policy` |  |
| 2025-07-18 | `b91678756f` | fix: register missing subscribe-orderbook effect | covered | `asset-selector.actions` |  |
| 2025-07-18 | `eb2283168b` | fix: convert space-separated class strings to collections for Replicant compatib | covered | `views.active-asset.row` |  |
| 2025-07-18 | `fac4b97c0b` | fix: improve order book bar contrast by using neutral row backgrounds | not testable |  | css-or-visual-only: Row background and bar colour class changes; correctness is visual contrast. |
| 2025-07-18 | `fec633a756` | fix: correct asset price extraction from funding data | covered | `asset-selector.market-live-projection` |  |
| 2025-07-19 | `9d4bdfedfa` | fix: implement proper numeric sorting in asset selector dropdown | covered | `asset-selector.query` |  |
| 2025-07-20 | `1a7b5d94d8` | fix: align asset selector dropdown with active asset panel | not testable |  | css-or-visual-only: Dropdown positioning via Tailwind classes (left-0 right-0, relative). |
| 2025-07-20 | `2ba010e9fc` | fix: align orderbook bars to left side for both asks and bids | not testable |  | css-or-visual-only: Bar alignment is a justify-start class choice; visual only. |
| 2025-07-20 | `7a31610298` | fix: simplify webdata2 data storage structure | not a bug |  | Refactor of storage shape (drop address nesting), not a defect; webdata2 handler was since rewritten (stores :webdata2 directly, filters by active... |
| 2025-07-25 | `2ba256ee26` | fix: unify chart background colors to rgb(30, 41, 55) | not testable |  | css-or-visual-only: Colour literal unification. |
| 2025-07-25 | `98bb091325` | fix: improve chart menu bar alignment | not testable |  | css-or-visual-only: Flex layout class change. |
| 2025-07-25 | `a7607210a9` | fix: make chart menu and canvas responsive with consistent widths | not testable |  | css-or-visual-only: Replaced fixed px width/height with Tailwind classes. |
| 2025-07-28 | `07204237a7` | fix: convert space-separated class strings to vectors in chart type dropdown | covered | `views.trading-chart.chart-type-dropdown` |  |
| 2025-07-29 | `7cc89dfd1f` | fix: improve active asset view spacing with CSS Grid layout | not testable |  | css-or-visual-only: Grid/gap classes only. |
| 2025-07-30 | `45c5fb540a` | fix: correct header brand text to "HyperOpen" with proper styling | not testable |  | config-or-data-constant: Literal brand string and styling; no generalisable rule. |
| 2025-07-30 | `5e30d32578` | fix: use active-asset key for orderbook lookup in app view | code gone |  | app_view no longer computes orderbook lookup; replaced by views/trade/* and active_asset/vm which read [:orderbooks (:active-asset state)] directly... |
| 2025-07-30 | `80398365c5` | fix: show only active asset row in active asset view | code gone |  | active-asset-list iteration over all contexts was replaced by active-asset/vm resolving a single active market; panel renders one row or the select... |
| 2025-07-30 | `bb7b4cf1bb` | fix: prevent UI jumping when switching active assets | covered | `views.active-asset.row` |  |
| 2025-09-19 | `e71d96752d` | fix: resolve WebData2 subscription race condition with WebSocket connection | covered | `wallet.address-watcher` |  |
| 2025-09-22 | `d82e60759e` | fix: display funding fees as costs with negative values | covered | `views.account-info.positions-vm` |  |
| 2026-02-04 | `c0c31913f4` | Fix balances tab with perps and spot data | not a bug |  | Feature work: it replaces hard-coded sample balance rows with real perps and spot data, adds spot meta fetching and a hide-small toggle. No prior w... |
| 2026-02-04 | `c1d8ec8d8c` | Fix build errors in order submission | not testable |  | tooling-build-ci-docs: Compile fix: paren and if-not to cond restructuring plus a signature destructure, with no behaviour change a property could... |
| 2026-02-04 | `eeb8be8386` | Fix balances calculations and sorting | partial | `views.account-info.projections.balances` | oracle restates the implementation; still partial after repair round 2 |
| 2026-02-04 | `fbca1c2a35` | Fix Replicant class warnings | not testable |  | other: Converted space-separated :class strings to vectors to silence a Replicant runtime warning. The touched hiccup (old account_info_view open-o... |
| 2026-02-05 | `68f1801aaf` | fix asset selector dropdown opacity layering | not testable |  | css-or-visual-only: Only background and z-index utility classes and inline styles changed to fix visual layering. Correctness is visual. |
| 2026-02-05 | `7b05c37e23` | fix spot symbol display and missing icons | covered | `asset-selector.markets` |  |
| 2026-02-06 | `026f460079` | Add adaptive app shell gutters and spacing regression tests | not testable |  | css-or-visual-only: Swaps a padding utility for a new CSS gutter class with media queries. The added test only asserts the class name is present. |
| 2026-02-06 | `28b02c2735` | Fix order value sizing quantization and midpoint pricing | covered | `domain.trading.market` | confirmed in repair round 2 (2026-12-08) |
| 2026-02-06 | `3683b45eef` | Fix asset selection UX and active-asset symbol fallback | covered | `asset-selector.actions` | confirmed in repair round 2 (2026-12-08) |
| 2026-02-06 | `5f3f3eaa10` | Fix spot asset resolution and active bar rendering | covered | `asset-selector.markets` |  |
| 2026-02-06 | `6c0eec21d0` | Fix chart indicator series interop infer warning | not testable |  | tooling-build-ci-docs: Added ^js type hints to silence a shadow-cljs infer warning on JS interop. No behaviour change, and the code (now views/trad... |
| 2026-02-07 | `23a16a6ed4` | Fix chart dropdown layering and enforce single-open menu behavior | covered | `chart.actions` |  |
| 2026-02-07 | `4e986675c2` | Fix order book resize depth and viewport fill | covered | `websocket.orderbook-policy` | confirmed in repair round 2 (2026-12-08) |
| 2026-02-07 | `77f38e3e39` | Fix orderbook/trades panel resize regression | not testable |  | css-or-visual-only: Tailwind flex/grid height classes (h-full, min-h-0, grid-rows); resize behaviour needs real layout. |
| 2026-02-07 | `8a760e9939` | Fix TP/SL toggle hit area and add regression test | covered | `views.trade.order-form-component-primitives` |  |
| 2026-02-07 | `8fa7a90923` | Fix trade toggle checkbox colors and focus styling | not testable |  | css-or-visual-only: Moved checkbox colour and focus styling to a new CSS class; its test only asserts class-name presence. |
| 2026-02-07 | `ded6fa9de7` | Make footer sticky/opaque with layering regression tests | not testable |  | css-or-visual-only: Only changed footer class list (sticky/z-40/isolate); correctness is visual layering. |
| 2026-02-08 | `3d4ef52ad9` | Fix account info panel height and localize tab scrolling | not testable |  | css-or-visual-only: Overflow/flex/min-h class changes on app root, trade view and account info panel; scroll localisation is layout behaviour. |
| 2026-02-08 | `5ae281b30b` | Fix order history coin symbol mapping for spot ids | covered | `views.account-info.projections.coins` |  |
| 2026-02-08 | `c0eeff13f4` | Fix order book size/total text color to white | covered | `views.l2-orderbook.depth` |  |
| 2026-02-09 | `09b809c60d` | Fix limit ticket input alignment and persistent labels | not testable |  | css-or-visual-only: Moves placeholder into a persistent overlay label span and adjusts padding classes; label/aria-label echo is trivial and the re... |
| 2026-02-09 | `20504b1e42` | Fix funding history coin chips and size symbol formatting | covered | `views.account-info.tabs.funding-history` |  |
| 2026-02-09 | `2d5a661601` | Add trade history tx explorer links and fix time column layout | covered | `views.account-info.tabs.trade-history` |  |
| 2026-02-09 | `9868e896f7` | Fix trade history direction parity and tooltip affordance | covered | `views.account-info.tabs.trade-history.shared` |  |
| 2026-02-09 | `ca5052330b` | Fix Replicant style key warning and add style key lint | covered | `dev.hiccup-lint-test` |  |
| 2026-02-09 | `d65f390227` | Fix freshness cue toggle to mount and unmount surface indicators | covered | `websocket.diagnostics-actions` |  |
| 2026-02-09 | `e5ecbbab15` | Fix order history columns to left alignment | not testable |  | css-or-visual-only: Swapped text-right/num-right classes for text-left; pure alignment. |
| 2026-02-10 | `81f8043269` | Fix agent wallet signing flow and order submission wiring | partial | `wallet.agent-session` | some behavioural parts of the fix are not caught; still partial after repair round 2 |
| 2026-02-11 | `04dabe0249` | Add icon SW cache and prevent broken icon flashes | not a bug |  | Feature work: new service worker (sw.js, browser-only) plus new loaded-icons state; no prior defect with a failing input. The loaded/missing disjoi... |
| 2026-02-11 | `211a06e8a9` | Fix active market symbol resize priority | not testable |  | css-or-visual-only: Fix is a Tailwind grid-template literal and min-w-fit class; correctness only visible in browser layout, test just asserts the... |
| 2026-02-11 | `4526e979b2` | Fix API wallet signing parity and session handling | covered | `utils.hl-signing` |  |
| 2026-02-11 | `61a9ecf906` | Fix asset selector progressive loading and footer controls | covered | `asset-selector.actions` | confirmed in repair round 2 (2026-12-08) |
| 2026-02-11 | `77e6b06ae0` | Commit api changes from selector loading fix series | covered | `api.projections.asset-selector` |  |
| 2026-02-11 | `84ba8a198e` | Fix stale open-orders state after successful cancel | covered | `order.effects` |  |
| 2026-02-11 | `d849ec65ba` | Fix active-asset startup display with cached active-market metadata | covered | `asset-selector.active-market-cache` |  |
| 2026-02-11 | `e1b69a0031` | Fix limit price input focus lock and reset on asset switch | partial | `asset-selector.actions` | some behavioural parts of the fix are not caught; still partial after repair round 2 |
| 2026-02-13 | `39efda3b40` | Fix unified available-to-trade and USDC value parity | covered | `domain.trading.market` |  |
| 2026-02-13 | `4df9bc2987` | Fix balances P&L population with spot pricing fallbacks | covered | `views.account-info.projections.balances` |  |
| 2026-02-13 | `7964f09d77` | Fix funding history ingestion and add flow/telemetry guards | covered | `domain.funding-history` |  |
| 2026-02-13 | `a9017a4b26` | Fix balances contract IDs and persist spot meta in market load path | covered | `views.account-info.projections.balances-contract-id` |  |
| 2026-02-13 | `bfaececb18` | Fix USDC valuation fallback in balances and unified summary | covered | `views.account-info.projections.balances` |  |
| 2026-02-14 | `852ca20849` | Fix asset symbol icons rendering regression | code gone |  | The 'hidden' class gated on loaded-icons was removed; icon rendering was since rewritten in views/active_asset/icon_button.cljs (show-loaded-icon?/... |
| 2026-02-14 | `d3684b820a` | Fix chart crosshair pointer alignment and cursor | not testable |  | config-or-data-constant: Adds a literal :crosshair {:mode 0}, a host CSS class and CSS rules; no rule to generalise over inputs. |
| 2026-02-14 | `f1724b18f1` | Fix asset selector column alignment to left | not testable |  | css-or-visual-only: Swaps text-right/num-right classes for text-left; correctness is visual alignment. |
| 2026-02-14 | `fc55c594b4` | Fix Williams Fractal marker style and orientation | covered | `views.trading-chart.utils.indicators` | confirmed in repair round 2 (2026-12-08) |
| 2026-02-15 | `40867c3ebb` | extract trend regression calculators into semantic namespace | not a bug |  | Pure refactor moving three regression calculators to trend/regression.cljs; no behavior change or bug fix. |
| 2026-02-15 | `5d5796db09` | fix: restore alphabetical indicator catalog order | covered | `views.trading-chart.utils.indicator-catalog` |  |
| 2026-02-16 | `9fe9d97804` | Optimize chart render derivations and fix indicator mount regression | covered | `schema.chart-interop-contracts` |  |
| 2026-02-18 | `aac0243b33` | Fix balances available tooltip visibility and positioning | covered | `views.account-info.tabs.balances.shared` |  |
| 2026-02-18 | `ef39d54c94` | ci: fix coverage badge for private repos | not testable |  | tooling-build-ci-docs: Changes a CI workflow, a node badge script and README badge. |
| 2026-02-18 | `f9efaa7fbb` | Fix CI float precision and market coalescing timing | covered | `views.trading-chart.utils.chart-interop.price-format` |  |
| 2026-02-19 | `1cf1ab732a` | Fix HIP3 strict-mode selector parity | covered | `asset-selector.query` |  |
| 2026-02-19 | `81c825a662` | Fix HIP3 open orders visibility after submit | covered | `order.effects` |  |
| 2026-02-19 | `9c69b079b8` | Fix asset icon rendering and add component icon regressions | covered | `views.asset-icon` |  |
| 2026-02-19 | `9ce431786b` | Fix asset selector scroll exhaustiveness regression | covered | `asset-selector.actions` |  |
| 2026-02-19 | `b5fea85a97` | fix: make size unit dropdown click-toggle and top-layer overlay | covered | `order.actions` |  |
| 2026-02-19 | `cd6db1fa8c` | Fix portfolio chart y-axis readability and add regression test | covered | `views.portfolio.format` | confirmed in repair round 2 (2026-12-08) |
| 2026-02-19 | `d5486fe4fd` | Fix size-unit dropdown layering above order form controls | not testable |  | css-or-visual-only: Swaps Tailwind positioning classes (top-1/2 translate vs inset-y-0 flex items-center) on the accessory wrapper; correctness is... |
| 2026-02-19 | `d81b07ef2c` | fix: add cross-dex asset icon aliases and coverage | not testable |  | config-or-data-constant: Adds a literal alias table (cross-dex key -> canonical icon key); no rule generalises beyond restating the table. |
| 2026-02-19 | `f8ebe3bbe7` | Fix asset selector virtual scroll behavior and anchoring | covered | `asset-selector.actions` |  |
| 2026-02-23 | `c1448b543e` | Add websocket runtime flight recorder v1 with replay and debug APIs | not a bug |  | New feature (flight recorder, replay, debug APIs), not a bug fix. |
| 2026-02-23 | `c834d30490` | Fix Open Orders column layout and enforce left alignment | not testable |  | css-or-visual-only: Changes grid template and text-left/text-right alignment classes; only visual. |
| 2026-02-24 | `011b1ceacb` | Fix market order execution parity and submit-status handling | covered | `domain.trading.market` | confirmed in repair round 2 (2026-12-08) |
| 2026-02-24 | `2ecb0cfea8` | fix(startup): normalize stage-b dex payloads for account bootstrap | covered | `account.surface-service` |  |
| 2026-02-24 | `396038cd6e` | Fix position TP/SL exchange payload semantics and price canonicalization | covered | `api.gateway.orders.commands` | verifier caught every part by hand edit; separate price-precision defect found and fixed 2026-12-08 (L1) |
| 2026-02-24 | `3fc9e8db50` | Fix TP/SL input parity and custom unit dropdown styling | covered | `trading.order-form-tpsl-policy` |  |
| 2026-02-24 | `5c07123e2b` | Fix TP/SL position display and keep TP/SL cell on one line | covered | `views.account-info.vm` |  |
| 2026-02-24 | `6c40865d4d` | Fix chart viewport defaults on asset switch | covered | `views.trading-chart.utils.chart-interop.visible-range-persistence` |  |
| 2026-02-24 | `6f580266ba` | Fix TP/SL loss unit control and preserve typed gain/loss offsets | covered | `trading.order-form-tpsl-policy` |  |
| 2026-02-24 | `9578ff68e1` | Fix market order price precision and exchange text-error parsing | covered | `api.trading.http` |  |
| 2026-02-24 | `a880865c9d` | Fix TP/SL expected loss visibility and neutral input focus styling | covered | `views.account-info.position-tpsl-modal` |  |
| 2026-02-24 | `b665d35f6c` | Fix TP/SL gain/loss zero input selection behavior | covered | `views.account-info.position-tpsl-modal` |  |
| 2026-02-24 | `ced90fe946` | Fix positions TP/SL column clipping by rebalancing widths | not testable |  | css-or-visual-only: Only grid-template / min-width Tailwind class strings changed; correctness is visual clipping. |
| 2026-02-24 | `e9b6a12732` | Fix asset selector search reset on asset select | covered | `asset-selector.actions` |  |
| 2026-02-24 | `f5d33ec2d6` | Fix TP/SL modal input handling and enable editable gain/loss | covered | `account.history.position-tpsl` |  |
| 2026-02-25 | `616c87e622` | Fix account info tab hover/active text color parity | not testable |  | css-or-visual-only: Swapped Tailwind colour classes (text-primary -> text-trading-text); correctness is visual parity with a reference UI, no gener... |
| 2026-02-25 | `8da73603d2` | Fix position reduce limit-close submit pipeline | covered | `account.history.position-reduce` |  |
| 2026-02-25 | `915d92a782` | Fix spot balance asset selection canonicalization | covered | `asset-selector.markets` |  |
| 2026-02-25 | `b421f0e923` | Fix TP/SL unit tooltip hover behavior and positioning | not testable |  | css-or-visual-only: Replaced native title with a group-hover opacity tooltip; correctness is hover/positioning behaviour that needs a real browser. |
| 2026-02-25 | `bad9017ba9` | Fix reduce popover MID button to autofill limit price | covered | `account.history.position-reduce` | confirmed in repair round 2 (2026-12-08) |
| 2026-02-25 | `bbc8fcfc5d` | Fix websocket freshness cue health sync gating | covered | `websocket.health-projection` |  |
| 2026-02-25 | `cd8680ee19` | Fix spot asset icon key resolution for indexed markets | covered | `views.asset-icon` |  |
| 2026-02-25 | `da6e67288d` | Fix TP/SL unit dropdown opening in market mode | covered |  | existing property trading.order-form-transitions-test/transition-state-machine-generative-model-invariants-test |
| 2026-02-25 | `de2376a449` | Fix funding history header action text color | not testable |  | css-or-visual-only: Only colour class names changed on three buttons. |
| 2026-02-25 | `ee6e590e3e` | Fix account filter button press/focus styling | not testable |  | css-or-visual-only: Adds focus/outline classes and a CSS variable style to filter buttons; the only possible assertion is presence of class strings... |
| 2026-02-25 | `fc1788ef47` | Fix order history canceled tooltip sizing and alignment | not testable |  | css-or-visual-only: Tooltip width/position Tailwind classes (w-56 -> w-max, left-1/2 -translate-x-1/2); needs real layout to judge. |
| 2026-02-26 | `1ad1a04226` | Fix vault list navigation via direct links | covered | `views.vaults.list-view.rows` |  |
| 2026-02-26 | `3bb3bed6c2` | Fix vault page-size menu close and overflow behavior | covered | `vaults.application.list-commands` | confirmed in repair round 2 (2026-12-08) |
| 2026-02-26 | `99881a809b` | Fix market projection store IDs rendering as atom objects | covered | `websocket.market-projection-runtime` |  |
| 2026-02-26 | `c17b3499c7` | Fix portfolio CAGR to respect selected range window | partial | `portfolio.metrics.returns` | flaky or slow; still partial after repair round 2 |
| 2026-02-26 | `c1c205a73e` | Fix post-submit account surfaces refresh for positions and open orders | code gone |  | Refresh orchestration was moved into hyperopen.account.surface-service/refresh-after-order-mutation! with a different (stream-liveness-gated) polic... |
| 2026-02-26 | `ec09c33e35` | Fix vaults header overlay corner rounding | not testable |  | css-or-visual-only: One Tailwind class changed (rounded-[24px] -> rounded-b-[24px]); purely visual. |
| 2026-02-27 | `03a79c5aad` | Vault detail activity sort/filter parity and typography fixes | not a bug |  | Feature work (new activity sort, direction filter, filter dropdown state, 800-line diff plus ExecPlan) with typography tweaks; no defect with a fai... |
| 2026-02-27 | `3d12dff65e` | Fix performance metrics column alignment in portfolio and vault views | not testable |  | css-or-visual-only: Grid column widths and text alignment classes; correctness is visual alignment. |
| 2026-02-27 | `9022341bac` | Persist vault/portfolio ranges across reloads and fix vault detail selector bind | partial | `vaults.infrastructure.persistence` | some behavioural parts of the fix are not caught; still partial after repair round 2 |
| 2026-02-27 | `956672d9a0` | Fix vault timeframe parity and long-range chart windows | covered | `vaults.detail.performance` |  |
| 2026-02-27 | `d3024c91c4` | Fix vault detail title flash on initial load | covered | `views.vaults.detail.format` |  |
| 2026-02-27 | `db698570bf` | Fix portfolio benchmark bootstrap on route navigation | covered | `runtime.action-adapters.navigation` |  |
| 2026-02-28 | `08f5cb0eb9` | Fix vault detail activity semantics and VM table config wiring | covered | `vaults.adapters.webdata` |  |
| 2026-02-28 | `0a65574285` | Implement editable position margin modal and fix slider notch overlap | not a bug |  | 1459-line feature commit (new margin modal, effects, docs); the only bug part is a slider notch overlap, which is CSS/layout. |
| 2026-02-28 | `860c961b52` | Fix positions funding sign convention | covered | `views.account-info.positions-vm` |  |
| 2026-02-28 | `963a445fd1` | Fix portfolio metrics loading flicker on background recompute | covered | `portfolio.application.metrics-bridge` |  |
| 2026-02-28 | `c685eef150` | Smooth portfolio chart lines and add regressions | covered | `views.portfolio.vm.chart-math` |  |
| 2026-02-28 | `c7bc829c9c` | Fix asset icon fallback without hiding available icons | code gone |  | asset-icon in active_asset_view was rewritten; replaced by views/active_asset/icon_button.cljs icon-source (HL icon, then Entropy fallback, then mo... |
| 2026-02-28 | `e4fb0b5fe6` | Fix positions liquidation price overflow formatting | covered | `views.account-info.tabs.positions.shared` |  |
| 2026-03-01 | `26184b57ee` | Fix funding comparison arb sort/filter parity | covered | `views.funding-comparison.vm` |  |
| 2026-03-01 | `43cb8da778` | Fix funding cache sync and annualize predictability display | covered | `funding.history-cache` |  |
| 2026-03-01 | `fb6db5ea7e` | Fix positions mark price fallback to market mark | covered | `views.account-info.projections.positions` |  |
| 2026-03-02 | `08c2642b3f` | Fix HyperUnit routing fallback and local proxy for deposits | covered | `api.gateway.funding-hyperunit` |  |
| 2026-03-02 | `597919088a` | Fix HyperUnit deposit chain matching and fee unit display | covered | `funding.domain.hyperunit` |  |
| 2026-03-02 | `62a1290e9b` | Fix deposit asset icon edge rendering | not testable |  | css-or-visual-only: Swaps a text badge for an img with overflow/rounded/object-cover classes; correctness is visual clipping at the circle edge. |
| 2026-03-02 | `73f790b6b6` | Fix deposit asset selection step transition | covered | `funding.application.modal-commands` |  |
| 2026-03-02 | `9525418c0e` | Fix hypothetical negative value handling for short funding estimates | covered | `asset-selector.funding-drafts` |  |
| 2026-03-02 | `e3841f6e85` | Fix hypothetical value sign reset recalculation | code gone |  | The sign derivation from current size was removed here then superseded: HEAD funding_drafts.cljs uses side-preserving-input (unsigned typing keeps... |
| 2026-03-03 | `0db81932b4` | Fix vault snapshot sparkline range fallback | covered | `vaults.application.list-vm.rows` |  |
| 2026-03-03 | `35074406fd` | Fix funding comparison descending sort with favorites | covered | `views.funding-comparison.vm` |  |
| 2026-03-03 | `5820400149` | Fix PnL overlay line rendering on chart | code gone |  | The bug was hiding the PnL line when the time span was under 24px. The code was rewritten into position_overlays/rows.cljs patch-pnl-row!, which ta... |
| 2026-03-03 | `97c49b7fbb` | Fix unit test compile warnings in portfolio VM | not testable |  | tooling-build-ci-docs: Replaced .-type / .-payload with gobj/get to silence compiler warnings on the worker message, with no behavioural change. Th... |
| 2026-03-04 | `06578acf6a` | fix(ghost-mode): allow zero-arg modal start/watchlist actions | covered | `schema.contracts` |  |
| 2026-03-04 | `15ab4ec521` | fix(ghost-mode): hide action buttons while spectating | covered | `views.account-equity-view` |  |
| 2026-03-04 | `17ca347ac2` | fix(funding): reverse rate history plot axis to newest-to-oldest | code gone |  | funding_rate_plot.cljs no longer exists. Its replacement, views/active_asset/funding_history_chart.cljs, renders days oldest to newest, so the fixe... |
| 2026-03-04 | `79c0a1c181` | Fix ghost icon regressions and increase icon size | not testable |  | css-or-visual-only: Swaps an SVG glyph/stroke/size classes; correctness is visual only. |
| 2026-03-04 | `95dd6a340a` | fix(funding): switch predictability stats from hourly to daily extrapolation | covered | `funding.predictability` |  |
| 2026-03-04 | `b848a3a21f` | Fix ghost mode spectate stale address state races | covered | `websocket.user-runtime.handlers` |  |
| 2026-03-04 | `e1dcb06aed` | fix(ghost-mode): render watchlist rows as ul children | covered | `views.spectate-mode-modal` |  |
| 2026-03-04 | `e96a82c64a` | Fix unified vs standard account-value parity | covered | `api.endpoints.account.portfolio` |  |
| 2026-03-05 | `2edf137fa7` | Fix ghost watchlist label/address truncation behavior | covered | `views.spectate-mode-modal.watchlist` |  |
| 2026-03-05 | `7fd68f6649` | Update spot fanout hotfix plan completion | not testable |  | tooling-build-ci-docs: Edits one line of an ExecPlan markdown doc; no source change. |
| 2026-03-05 | `82671bc47a` | Add dev debug action dispatch API | not a bug |  | New dev-console HYPEROPEN_DEBUG.dispatch feature, not a bug fix; it is also a browser console preload. |
| 2026-03-05 | `8dba400dad` | Fix WS-first gating for event-driven account streams | covered | `websocket.health-projection` |  |
| 2026-03-06 | `0c193c44d5` | Fix market funding history pagination | covered | `api.endpoints.market` |  |
| 2026-03-06 | `307cf30591` | Fix HYPE/USDC active asset icon parity | not testable |  | css-or-visual-only: One-line removal of the bg-white class on the icon img. |
| 2026-03-06 | `375b84a612` | Add account history regression coverage | not testable |  | test-only-change: Adds regression tests and a dynamic var seam (*build-open-orders-coin-search-index*) for them; no behavioural fix. Its subject ar... |
| 2026-03-06 | `407267b932` | Fix account history table regressions | covered | `views.account-info.tabs.open-orders.sorting` | confirmed in repair round 2 (2026-12-08) |
| 2026-03-06 | `61700c3148` | Fix balances row action hover styling | not testable |  | css-or-visual-only: Replaces DaisyUI btn classes with a transparent-button class list; pure hover/style change. |
| 2026-03-06 | `a2db3fa8a1` | Fix active asset icon fallback regressions | covered | `views.active-asset.icon-button` |  |
| 2026-03-06 | `dd5221f068` | Fix active asset icon parity | code gone |  | The show-icon?/show-monogram? logic it introduced was rewritten by a2db3fa8a1 and later moved to views/active_asset/icon_button.cljs (icon-source,... |
| 2026-03-07 | `292cd8d415` | fix(funding): polish withdraw amount entry | covered | `funding.application.modal-commands` |  |
| 2026-03-07 | `6c26c6f4e2` | fix(funding): remove withdraw quick amounts | not a bug |  | Feature removal (quick-amount buttons deleted from withdraw modal), labelled fix; no defective behaviour to generalise. |
| 2026-03-07 | `94e62f24b6` | fix(funding): align trade funding popover | not testable |  | css-or-visual-only: Popover placement relative to a DOM-measured order-entry panel (document.querySelector bounds); correctness is visual layout, o... |
| 2026-03-07 | `fab4c76400` | fix(funding): restore withdraw modal parity | covered | `funding.domain.availability` |  |
| 2026-03-08 | `302c05296c` | Fix trade desktop layout regression | not testable |  | css-or-visual-only: Tailwind grid placement classes (xl:row-start-1, xl:col-span-2); correctness is visual. |
| 2026-03-08 | `48a5374376` | Fix mobile trades market surface parity | covered | `websocket.diagnostics.view-model` | confirmed in repair round 2 (2026-12-08) |
| 2026-03-08 | `7c8b1af62e` | Fix mobile position edit triggers | covered | `account.history.actions` |  |
| 2026-03-08 | `822fac9db8` | Fix header more menu close on API nav | covered | `views.header.vm` |  |
| 2026-03-08 | `8c1efcdd40` | Fix mobile funding send sheet trigger | covered | `funding.application.modal-actions` |  |
| 2026-03-08 | `8c7dc51da6` | Fix funding tooltip layering | not testable |  | css-or-visual-only: z-index and background colour class changes only. |
| 2026-03-08 | `dc58c868ac` | Fix account history table truncation | not testable |  | css-or-visual-only: Swaps truncate for whitespace-nowrap and tweaks grid column template strings; visual. |
| 2026-03-09 | `0941d192da` | fix(trade): anchor mobile account actions | not testable |  | css-or-visual-only: Adds fill-height?/mt-auto/absolute inset classes to anchor action buttons at the bottom of the mobile account surface; visual l... |
| 2026-03-09 | `3e2278a23b` | fix(trade): split mobile account and markets surfaces | not a bug |  | Mobile layout restructuring/feature (new account surface, show-funding-actions? option) mostly layout and visibility classes; any behavioural slice... |
| 2026-03-09 | `509a0675e6` | Fix dev hot reload runtime rebinding | covered | `app.bootstrap` |  |
| 2026-03-09 | `53580985ef` | Fix route client fetch wrappers and expand coverage | covered | `funding.infrastructure.route-clients` |  |
| 2026-03-09 | `538852e85b` | Fix order history column sizing | not testable |  | config-or-data-constant: Only a grid-template class literal changed and indentation; no rule to generalise. |
| 2026-03-09 | `b8c0666f1f` | Fix portfolio performance metrics tab default | not testable |  | config-or-data-constant: Default portfolio account-info tab constant changed from :balances to :performance-metrics plus tab ordering; a product de... |
| 2026-03-09 | `c31826dc55` | Add API wallets coverage regression tests | not testable |  | test-only-change: Only adds tests and an ExecPlan doc; no src change. |
| 2026-03-10 | `07fb05f375` | Fix open orders row vertical alignment | not testable |  | css-or-visual-only: Adds the items-center class to row grid; purely visual alignment. |
| 2026-03-10 | `2e5bba2d3c` | Fix order cancel dispatch pipeline | covered | `order.actions` |  |
| 2026-03-10 | `82c7dea2f0` | Fix UI workbench viewport padding config | not testable |  | config-or-data-constant: shadow-cljs.edn literal changed from 20 to [20 20 20 20] for the Portfolio workbench; tooling config. |
| 2026-03-10 | `ad63cdf405` | Fix stateful Portfolio scene params | not testable |  | tooling-build-ci-docs: UI workbench scene definitions (:params vector vs bare atom) under portfolio/, dev tooling only, not runtime src. |
| 2026-03-10 | `c7196882d6` | Fix open orders display and hydration | covered | `api.projections.orders` |  |
| 2026-03-11 | `2564db6418` | Fix portfolio route download collision | not testable |  | tooling-build-ci-docs: Dev-http classpath and Portfolio workbench static assets moved to avoid /portfolio route collision; build/tooling only, its... |
| 2026-03-11 | `b330016650` | Fix dex open-order refresh after order submit | covered | `account.surface-service` |  |
| 2026-03-11 | `df536ac5d3` | Fix vault detail metric parity | covered | `api.projections.vaults` |  |
| 2026-03-11 | `f5661b75eb` | Fix TWAP layout and validation messaging | covered | `domain.trading.validation` | confirmed in repair round 2 (2026-12-08) |
| 2026-03-12 | `1ae90853cb` | Fix staking load effect ordering on disconnected route | covered | `staking.actions` |  |
| 2026-03-12 | `3db0bc6a1f` | Fix staking pagination controls and table scroll clipping | covered | `views.staking.vm` | confirmed in repair round 2 (2026-12-08) |
| 2026-03-12 | `46074bbd53` | fix(staking): anchor action popover to live trigger bounds | not testable |  | browser-dom-timing-network: Fix queries document.querySelector + getBoundingClientRect on the live trigger; correctness depends on real DOM layout. |
| 2026-03-12 | `56f4caacba` | fix(router): preserve staking deep links | covered | `router` |  |
| 2026-03-12 | `5fd8e50508` | fix(staking): anchor action popovers and simplify transfer flow toggle | covered | `staking.actions` |  |
| 2026-03-12 | `685d546a14` | Fix positions table overlap for long symbols | not testable |  | css-or-visual-only: Grid template widths and truncate/min-w-0 classes; correctness is visual layout. |
| 2026-03-12 | `8d41c7d939` | Fix active asset hover highlight behavior | not testable |  | css-or-visual-only: Removes a hover:bg-base-300 class. |
| 2026-03-12 | `9d8241d9b2` | Fix staking validator stats parsing for array payload shape | covered | `api.endpoints.account.staking` |  |
| 2026-03-12 | `dc8b747c07` | fix(staking): anchor popover below trigger and use deterministic surface token | covered | `views.staking.popovers` |  |
| 2026-03-13 | `1412c5f286` | Fix unified account summary aggregation | covered | `views.account-equity.unified` | confirmed in repair round 2 (2026-12-08) |
| 2026-03-13 | `e572d35765` | Fix account summary hover render lag | not testable |  | browser-dom-timing-network: Fix is performance memoisation (identical?-keyed cache, hoisting metrics) to avoid hover re-render cost; the 'bug' is l... |
| 2026-03-14 | `56636de9f5` | Fix trade hover lag from market resolution | covered | `asset-selector.markets` |  |
| 2026-03-14 | `93e1219f21` | Fix mutation survivor classification on test failures | not testable |  | tooling-build-ci-docs: Changes the mutation-testing harness and test-runner exit codes (dev/, tools/, test runners), not product code under src/. |
| 2026-03-14 | `a02ac262c3` | Fix desktop trade short-height scrolling | not testable |  | css-or-visual-only: Only tailwind classes (overflow, min-h) were added; correctness is visual scrolling behaviour. |
| 2026-03-15 | `7cebf505f6` | Improve D3 chart hover smoothness and fix vault workbench | covered | `workbench.support.layout` |  |
| 2026-03-16 | `15ba7cbbb3` | Split deferred routes and fix deferred navigation | partial | `runtime.action-adapters.navigation` | some behavioural parts of the fix are not caught; still partial after repair round 2 |
| 2026-03-17 | `578b741295` | Fix orderbook policy mutation coverage | not a bug |  | Refactor to satisfy mutation testing: default decimals 0 moved from destructuring :or into a helper; behaviour unchanged, tests merely pinned exist... |
| 2026-03-18 | `5f2d469b8b` | Fix transfer policy mutation survivor | not a bug |  | Removed a redundant (or ... 0) after the regex guarantees fraction is 1-6 digits padded to 6, so parse-int-value can never return nil; an equivalen... |
| 2026-03-18 | `91f7dec236` | Optimize vault benchmark loading and fix vault range menu | covered | `views.vaults.list-view.controls` |  |
| 2026-03-18 | `cc9f7028ce` | Fix vault detail performance metrics scrolling | not testable |  | css-or-visual-only: Changes flex/overflow/max-h classes and adds tabindex/aria attrs on a scroll region; correctness is scroll layout, only verifia... |
| 2026-03-19 | `5ba7a1ba4c` | Fix broken cljs test redefs | not testable |  | test-only-change: Only test files and test support macros changed. |
| 2026-03-19 | `c420b53a0f` | Fix shared browser QA route debt | not testable |  | css-or-visual-only: Class changes, a DOM focus border style on the volume overlay (needs real DOM events), and browser-inspection tooling. |
| 2026-03-19 | `c5ec1cae4c` | Fix trade route browser QA overflows | not testable |  | css-or-visual-only: Overflow/min-w class changes on trade view and chart host found by browser QA. |
| 2026-03-19 | `e1149d44d8` | Fix portfolio metrics panel scrolling | not testable |  | css-or-visual-only: Panel height/overflow classes plus a tooltip restructure; scrolling is browser layout. |
| 2026-03-20 | `901bcfa13e` | Fix desktop trade shell proportions | not testable |  | css-or-visual-only: Grid proportion/class tweak in trade_view. |
| 2026-03-20 | `b543ca951e` | Fix trade layout shell regressions | not testable |  | css-or-visual-only: Mainly layout/overflow classes and viewport-dependent (js/globalThis.innerWidth) mobile-vs-desktop overlay placement, plus a be... |
| 2026-03-21 | `26351ae614` | Archive funding tooltip regression ExecPlan | not testable |  | tooling-build-ci-docs: Docs-only move of an ExecPlan. |
| 2026-03-21 | `44d92cc858` | Add funding tooltip regression guards | not testable |  | tooling-build-ci-docs: Adds data-role attrs, scenario runner, ExecPlan and browser scenario; guard tooling not a bug fix. |
| 2026-03-21 | `4db3e6c04e` | Fix funding tooltip layering on trade view | covered | `views.active-asset.vm` | confirmed in repair round 2 (2026-12-08) |
| 2026-03-22 | `171aab681e` | Fix stale balances gap contract tests | not testable |  | test-only-change: Updates stale assertions in table_contract_test and adds an ExecPlan; no src change. |
| 2026-03-24 | `0b6f6cd1d3` | Fix browser inspection design review blockers | not testable |  | tooling-build-ci-docs: Changes only the Node browser-inspection tool and its config, not ClojureScript src. |
| 2026-03-24 | `502d5d8693` | fix: use github workflow badge in readme | not testable |  | tooling-build-ci-docs: README badge URL change only. |
| 2026-03-24 | `c1d7a5ded5` | Fix portfolio order history footer clearance | covered | `views.account-info-view` | confirmed in repair round 2 (2026-12-08) |
| 2026-03-26 | `1e430ae9db` | Fix vault-to-trade rate limit regression | partial | `runtime.app-effects` | some behavioural parts of the fix are not caught; still partial after repair round 2 |
| 2026-03-26 | `9dfdd9efb4` | Fix trading settings confirmation toggles | covered | `views.header.vm` |  |
| 2026-03-26 | `acf6c02757` | Fix HIP3 fill toast symbols | covered | `websocket.user-runtime.fills` |  |
| 2026-03-26 | `ba015414d4` | fix: align toast typography with scale contract | not testable |  | css-or-visual-only: Swaps typography class names to satisfy a style-scale gate; no data-level rule. |
| 2026-03-30 | `395402988a` | Fix vault route bootstrap interaction lag | covered | `api.projections.vaults-index` | confirmed in repair round 2 (2026-12-08) |
| 2026-03-30 | `648b018db8` | docs: close vault startup preview regression plan | not testable |  | tooling-build-ci-docs: Moves and edits an ExecPlan markdown file; no source change. |
| 2026-03-30 | `66a4743b74` | Fix chart interop series fallback test | not testable |  | test-only-change: Only rewrites an existing test assertion to dodge a compiled generated-symbol issue; no src change. |
| 2026-03-30 | `8627c1dd1b` | Document vault detail TVL fix | covered | `views.vaults.detail-vm.context` |  |
| 2026-03-30 | `dd6f533b7a` | Fix vault detail TVL fallback | covered | `vaults.application.route-loading` |  |
| 2026-03-31 | `75079979c8` | Fix release artifact SEO basics | covered | `api-wallets.actions` |  |
| 2026-03-31 | `784e4617be` | fix: close benchmark overlays after chart selection | covered | `portfolio.actions` |  |
| 2026-03-31 | `896759e6f5` | Fix active asset icon loaded-state transition | covered | `asset-selector.icon-status-runtime` |  |
| 2026-04-01 | `4b1426f91c` | Fix asset selector keyboard focus | covered | `views.asset-selector.controls` |  |
| 2026-04-02 | `1ddd77c542` | Fix funding tooltip live position resolution | covered | `active-asset.funding-policy` | confirmed in repair round 2 (2026-12-08) |
| 2026-04-02 | `349d59927f` | Fix stale footer gate expectation | not testable |  | test-only-change: Only edits footer_view_test.cljs assertions. |
| 2026-04-02 | `576e822a50` | Fix lazy loader CI regressions | covered | `trading-indicators-modules` |  |
| 2026-04-02 | `d96751559d` | Fix rebase fallout on footer and namespace sizes | not testable |  | test-only-change: Only touches footer_view_test.cljs and a namespace-size exception file; no src change. |
| 2026-04-03 | `cb10388093` | Fix active asset leverage on startup | covered | `asset-selector.markets-cache` |  |
| 2026-04-03 | `fbe0731c1f` | Fix visible cancel for named-dex open orders | covered | `views.account-info.projections.orders` |  |
| 2026-04-04 | `2717a35289` | Fix disconnected spectate reset state | covered | `startup.runtime.account-state` |  |
| 2026-04-04 | `6d94423d29` | Fix funding modal opener dispatch | covered | `views.portfolio.header` |  |
| 2026-04-04 | `b0fdb0926b` | Fix funding modal focus restore regression | covered | `funding.application.modal-state` |  |
| 2026-04-05 | `158e90a058` | fix: reset stale order size on asset switch | covered | `asset-selector.actions` |  |
| 2026-04-07 | `042fd31034` | Fix release module loading under CSP | not testable |  | tooling-build-ci-docs: Node release-asset build script (.mjs) regex-patching minified shadow-cljs output with the mangled name Tca; lives outside t... |
| 2026-04-07 | `548834b4f4` | Refine Playwright regression coverage | not a bug |  | Largely reverses a23cdcae2b (removes the release Playwright config, globals installer and row data attributes) and refines Playwright specs; no pro... |
| 2026-04-07 | `a23cdcae2b` | Fix Playwright CI test routing | not testable |  | tooling-build-ci-docs: Playwright config, package scripts and debug-global installer plus data-attribute additions for browser selectors; all brows... |
| 2026-04-08 | `842e7b6ec5` | Fix passkey unlock on locked trade submit | covered | `order.actions` |  |
| 2026-04-08 | `97ffe9ddbf` | Fix passkey trading session recovery flow | covered | `wallet.agent-session` | confirmed in repair round 2 (2026-12-08) |
| 2026-04-09 | `7eb7363187` | Fix Playwright CI stability | not testable |  | tooling-build-ci-docs: Playwright config, CI runner scripts, docs and release-asset tooling. |
| 2026-04-09 | `ba1b0e098a` | Fix trading settings tooltip behavior | covered | `views.header.vm` |  |
| 2026-04-09 | `d172425ba9` | fix: update test badge on CI failure | not testable |  | tooling-build-ci-docs: GitHub workflow and badge-writing node script only. |
| 2026-04-09 | `fafe15519c` | Fix disabled trading settings tooltip opacity | code gone |  | Moves opacity-60 class from row wrapper to icon/title so tooltip is not dimmed; pure styling. |
| 2026-04-12 | `f4f5e13cad` | Fix mobile active-asset funding sheet presentation | not testable |  | css-or-visual-only: Adds a mobile bottom-sheet presentation (class lists, fixed overlay, safe-area padding); the only data-level logic (pin/dismiss... |
| 2026-04-13 | `b76b8a2c92` | Fix mobile balances viewport clipping | not testable |  | css-or-visual-only: Same bottom-padding class change for balances cards (plus reformatting of tooltip class lists). |
| 2026-04-13 | `fa970b4eec` | Fix mobile positions viewport clipping | not testable |  | css-or-visual-only: Padding class change (pb-[calc(6rem+env(safe-area-inset-bottom))]) to stop last card clipping; verified only in a real viewport. |
| 2026-04-14 | `2e01da3d9a` | Fix portfolio benchmark chart path semantics | covered | `views.portfolio.vm.chart-math` | confirmed in repair round 2 (2026-12-08) |
| 2026-04-14 | `62b6ef4f3c` | Fix portfolio returns window source regression | covered | `views.portfolio.vm.summary` |  |
| 2026-04-14 | `b355a8cc60` | Fix portfolio benchmark anchor semantics | covered | `views.portfolio.vm.history` |  |
| 2026-04-15 | `92a2afc67a` | Fix vault detail returns chart path | covered | `vaults.detail.benchmarks` |  |
| 2026-04-16 | `01d8ea38f0` | Fix vault shared link hydration | covered | `app.startup` |  |
| 2026-04-16 | `b3700173f3` | Fix positions margin funding spacing | not testable |  | css-or-visual-only: Changes grid template widths and overflow/min-w utility classes; correctness is visual layout. |
| 2026-04-16 | `f2b0e9c717` | Fix position funding display | covered | `views.account-info.positions-vm` |  |
| 2026-04-17 | `1811589b3f` | Stabilize Playwright regression expectations | not testable |  | tooling-build-ci-docs: Only edits Playwright spec files; no src change. |
| 2026-04-17 | `276c0722b5` | Fix fee schedule HIP-3 previews | covered | `portfolio.fee-schedule` | confirmed in repair round 2 (2026-12-08) |
| 2026-04-17 | `9bd4e12d88` | Fix fee schedule popover stacking | not testable |  | css-or-visual-only: Only z-index and pointer-events utility classes changed; stacking is a browser layout concern. |
| 2026-04-17 | `bee22eef60` | Fix fee schedule maker rebate math | covered | `portfolio.fee-schedule` |  |
| 2026-04-17 | `c99f5ecb2a` | Fix trade toast expand clicks | not testable |  | css-or-visual-only: Adds pointer-events-auto utility class so clicks reach toasts; only a class-presence check, no data rule to generalise. |
| 2026-04-17 | `ff0fe4c650` | Fix diagnostics popover follow-ups | covered | `websocket.diagnostics.view-model` |  |
| 2026-04-19 | `1ca6f31378` | fix: show fill blotter net flow in dollars | covered | `views.trade-confirmation-toasts` |  |
| 2026-04-19 | `2fb7a1ac52` | test: isolate release metadata env fixtures | not testable |  | test-only-change: Only adds env save/restore in a node test file. |
| 2026-04-20 | `02a2bc2971` | test: harden browser QA debug bridge | not testable |  | tooling-build-ci-docs: Refactors the debug exchange simulator (browser QA bridge) into its own ns and hardens Playwright support; test tooling, not... |
| 2026-04-20 | `10e8a26d19` | Fix vault all-time return wipeout | covered | `portfolio.metrics.history` |  |
| 2026-04-20 | `65cccaed2c` | fix(release): serve portfolio without slash redirect | not testable |  | tooling-build-ci-docs: Change is in the Node release-asset generator (.mjs) and static server, outside the CLJS test.check surface; also a build/de... |
| 2026-04-20 | `83a0e648f8` | fix: restore trade lazy surface loading | covered | `router` |  |
| 2026-04-20 | `8ed9ea6876` | Fix stale open orders after cancel | covered | `order.cancel-guard` |  |
| 2026-04-20 | `9f07365338` | Fix vault trade history direction labels | covered | `vaults.adapters.fill-direction` |  |
| 2026-04-20 | `a1c3317c44` | Fix passkey cancel for named-dex open orders | covered | `api.trading.cancel-request` |  |
| 2026-04-20 | `eaec738f15` | fix: keep volume history popover near trigger | not testable |  | config-or-data-constant: Only changed estimated-height-px from 560 to 520 (a calibrated visual estimate of rendered popover height); no rule to gen... |
| 2026-04-21 | `3b67b3875e` | test: cover debug exchange simulator | not a bug |  | Adds tests for debug exchange simulator only; no src change. |
| 2026-04-23 | `7992b1ecbd` | fix: load named-dex metadata before reduce close | covered | `account.history.position-overlay-actions` |  |
| 2026-04-23 | `80cf8d3384` | Add optimizer solver fixture parity coverage | not a bug |  | Adds solver adapter parity tests and a plan doc update; no src change. |
| 2026-04-23 | `e3af11ef80` | fix: rebalance desktop trade shell rows | not testable |  | css-or-visual-only: Changed CSS clamp()/rem row-height literals in the desktop grid style; correctness is visual layout. |
| 2026-04-24 | `0a556accac` | fix trade chart zoom clipping | not testable |  | css-or-visual-only: Introduces CSS custom properties and min-height calc strings for the grid; clipping is only observable in a real browser layout... |
| 2026-04-24 | `5c5d040f05` | Fix portfolio route render crash | covered | `wallet.core` |  |
| 2026-04-25 | `5931b3d165` | Fix optimizer browser QA issues | not testable |  | other: Replaced single-option selects with option chips in the execution assumptions panel and added a dev script (package.json); design/interactio... |
| 2026-04-25 | `7577429bdc` | Fix optimizer worker wire enum normalization | covered | `portfolio.optimizer.instrument-keyed-codec` |  |
| 2026-04-25 | `b8298bab9c` | Fix optimizer default minimum variance exposure | covered | `portfolio.optimizer.application.engine` |  |
| 2026-04-27 | `69e8e3725d` | fix: expose optimizer weights after run | covered | `portfolio.optimizer.application.view-model.scenario` | confirmed in repair round 2 (2026-12-08) |
| 2026-04-27 | `9e423e2146` | Align optimizer results view and fix stale runs | covered | `portfolio.optimizer.application.run-bridge-workflow` |  |
| 2026-04-27 | `c50e673bb8` | Fix optimizer universe rail clipping | not testable |  | css-or-visual-only: Layout/clipping fix in setup_v4_universe plus a Playwright spec; correctness is visual. |
| 2026-04-28 | `01aab46de0` | test: add optimizer fixture builders | not a bug |  | Adds test fixture builders and plan doc; no src change. |
| 2026-04-28 | `624bca2259` | Fix optimizer route frame background | not testable |  | css-or-visual-only: Background colour / padding / frame class change; the added test just pins literal style values (no rule to generalise). |
| 2026-04-28 | `6e17c01d71` | test: add minimal optimizer run fixtures | not a bug |  | Adds minimal run fixtures in tests; no src change. |
| 2026-04-28 | `73d34f4c9e` | test: migrate optimizer tests to fixture builders | not a bug |  | Test refactor to use fixtures; no src change. |
| 2026-04-28 | `8284d46928` | Fix frontier callout tooltip overflow | covered | `views.portfolio.optimize.frontier-callout` |  |
| 2026-04-29 | `0bb0c6071d` | Fix optimizer vault history alignment | covered | `portfolio.optimizer.application.history-loader.alignment` |  |
| 2026-04-29 | `889d9d644f` | Fix optimizer vault frontier markers | covered | `portfolio.optimizer.application.instrument-labels` | confirmed in repair round 2 (2026-12-08) |
| 2026-04-29 | `af22f27b31` | Fix efficient frontier controls | not testable |  | css-or-visual-only: Control styling in frontier_chart plus main.css and a Playwright spec; visual/interaction layout. |
| 2026-04-30 | `1b1d6aa7cd` | Fix optimizer empty-search vault jank | covered | `portfolio.optimizer.application.view-model.universe` |  |
| 2026-04-30 | `37ab30466a` | Fix frontier tooltip layering | covered | `views.portfolio.optimize.frontier-chart-layers` |  |
| 2026-04-30 | `706c97e3a2` | Fix vault frontier hover highlight | covered | `views.portfolio.optimize.frontier-overlay-markers` |  |
| 2026-04-30 | `8b7619e3c2` | fix: expand optimizer display frontier sweeps | covered | `portfolio.optimizer.domain.objectives` |  |
| 2026-04-30 | `9d305c3d2e` | Fix optimizer draft vault labels | covered | `portfolio.optimizer.application.view-model.results` |  |
| 2026-04-30 | `b6402b7b32` | Fix optimizer vault one-year returns | covered | `portfolio.optimizer.domain.returns` |  |
| 2026-04-30 | `b693765190` | Fix optimizer vault search latency | covered | `portfolio.optimizer.application.universe-candidates` |  |
| 2026-04-30 | `dc6cf2c9a8` | Fix optimizer vault result labels | covered | `views.portfolio.optimize.frontier-callout` |  |
| 2026-04-30 | `f967e0b27b` | Fix optimizer callout title wrapping | covered | `views.portfolio.optimize.frontier-callout` | confirmed in repair round 2 (2026-12-08) |
| 2026-05-01 | `9f097a863c` | fix(release): harden shadow loader rewrite | not testable |  | tooling-build-ci-docs: Node .mjs release-asset tooling (minified shadow-cljs loader regex rewrite), covered by node:test, not CLJS/test.check code. |
| 2026-05-02 | `07be4c7342` | Fix outcome tooltip payout footer | code gone |  | vm outcome-tooltip footer was replaced by outcome-header-vm/tooltip-model whose footer is a fixed 'Payouts are in USDC. Venue: ...' string; the quo... |
| 2026-05-02 | `26cc19cdae` | Fix outcome size unit labels | covered | `views.trade.order-form-vm` |  |
| 2026-05-02 | `2829e86230` | Fix outcome details hover behavior | not testable |  | css-or-visual-only: Change only adds Tailwind hover/focus opacity and pointer-events classes; correctness is visual. |
| 2026-05-02 | `577dc8244a` | Fix outcome asset selector row layout | not testable |  | css-or-visual-only: Swaps grid column Tailwind classes and removes an OUTCOME chip; correctness is visual layout. |
| 2026-05-02 | `58e63c4abe` | Fix outcome open interest hydration | covered | `views.active-asset.vm` |  |
| 2026-05-02 | `619c14cc69` | Fix outcome market row selection | covered | `asset-selector.actions` |  |
| 2026-05-02 | `87b281994c` | Fix optimizer vault ordering and dev cleanup | covered | `portfolio.optimizer.application.universe-candidates` |  |
| 2026-05-02 | `ad2f370b46` | Fix account outcome enrichment | covered | `views.account-info.projections.outcomes` |  |
| 2026-05-02 | `d4cc7bbfdd` | Fix outcome header countdown | code gone |  | format-outcome-countdown was removed; outcome countdown now comes from outcome-header-vm/header-model :clock-label via market-clock and a clock vie... |
| 2026-05-02 | `d8f4499051` | Fix account outcome row data sources | covered | `views.account-info.projections.outcome-contexts` |  |
| 2026-05-02 | `dd8589f338` | Fix outcome order form parity | covered | `views.trade.order-form-vm` |  |
| 2026-05-03 | `1f34eb5c96` | Fix vault expected return history source | covered | `portfolio.optimizer.domain.returns` |  |
| 2026-05-03 | `45945b6242` | Fix optimizer vault history alignment | covered | `portfolio.optimizer.application.history-loader.alignment` | confirmed in repair round 2 (2026-12-08) |
| 2026-05-03 | `5b77e6bfb2` | Fix outcome close order wire shape | covered | `api.gateway.orders.commands` |  |
| 2026-05-03 | `5ecad21784` | fix: hide optimizer search history chip | code gone |  | The v4 candidate row (history chip plus grid column) no longer exists. setup_universe.cljs has no candidate-row fn and the by-exception history col... |
| 2026-05-03 | `7b0101ce0b` | fix: correct optimizer universe history chips | covered | `portfolio.optimizer.application.view-model.universe` | confirmed in repair round 2 (2026-12-08) |
| 2026-05-03 | `7fd3a9347c` | Fix outcome position refresh after fills | covered | `order.effects.spot-refresh` |  |
| 2026-05-03 | `b138d50791` | Fix optimizer market hydration on portfolio routes | covered | `portfolio.optimizer.actions.run` |  |
| 2026-05-03 | `be22f354b8` | Fix outcome primary coin titles | covered | `views.account-info.projections.outcomes` |  |
| 2026-05-03 | `d3034fd019` | Fix outcome no orderbook subscriptions | covered | `websocket.trades` |  |
| 2026-05-05 | `149e008b8a` | Fix BTC Black-Litterman return prefill | covered | `portfolio.optimizer.application.return-inputs` |  |
| 2026-05-05 | `a49deb9fa2` | Fix optimizer vault search cache bootstrap | covered | `portfolio.optimizer.actions.common` |  |
| 2026-05-05 | `b35271a12a` | Fix Black-Litterman return prefills | covered | `portfolio.optimizer.application.return-inputs` |  |
| 2026-05-05 | `f78c325aa8` | Fix mobile performance metrics header scroll | not testable |  | css-or-visual-only: Adds min-w-full and w-max classes and restructures the container so the header scrolls horizontally with the rows on mobile. Th... |
| 2026-05-07 | `a5d6369cd5` | Fix Black-Litterman posterior return calibration | covered | `portfolio.optimizer.domain.black-litterman` | confirmed in repair round 2 (2026-12-08) |
| 2026-05-08 | `88a8b78aa3` | Fix Black-Litterman worker view weights | covered | `portfolio.optimizer.instrument-keyed-codec` |  |
| 2026-05-08 | `c298c763ac` | Fix Black-Litterman pending view runs | covered | `portfolio.optimizer.application.request-builder` |  |
| 2026-05-10 | `68145eaf70` | Fix optimizer completed-run results link | duplicate |  | of e9b5ef049e |
| 2026-05-10 | `dff5c07741` | Fix optimizer view weights route | code gone |  | retained-result-path in views/.../workspace_view.cljs was moved to application/view_model/workspace.cljs and at HEAD ignores state and always retur... |
| 2026-05-10 | `e9b5ef049e` | Fix optimizer results stale frontier guard | covered | `portfolio.optimizer.application.run-identity` |  |
| 2026-05-11 | `341fa253c1` | test: harden optimizer contract regressions | duplicate |  | of 4c2748f90c |
| 2026-05-11 | `42f102adae` | test: harden optimizer view model regression coverage | not testable |  | test-only-change: Only adds view_model_test cases and a Playwright smoke spec; no src change. |
| 2026-05-11 | `4c2748f90c` | test: harden optimizer contract regressions | not testable |  | test-only-change: Only test fixtures, contracts_test, a package.json script and a tools/ path-check script changed; no src/ behaviour fix. |
| 2026-05-11 | `bfaac7eab7` | test: harden optimizer view model regression coverage | not a bug |  | Adds tests and a Playwright spec only; no src change, no bug fixed. |
| 2026-05-11 | `d574642ce0` | Add optimizer normalization regression coverage | not testable |  | test-only-change: Adds only example tests to instrument_keyed_codec_test and query_state_test; no src change, so no bug to reintroduce. |
| 2026-05-11 | `d922375ad2` | Fix optimizer allocation label overflow | covered | `views.portfolio.optimize.frontier-callout-blended` |  |
| 2026-05-11 | `ed544200e8` | Add optimizer normalization regression coverage | duplicate |  | of d574642ce0 |
| 2026-05-13 | `f514a31e8c` | Fix named-dex close position metadata load | covered | `account.history.position-overlay-actions` |  |
| 2026-05-16 | `3a23d92430` | Fix optimizer vault overlay labels | covered | `portfolio.optimizer.application.view-model.results` |  |
| 2026-05-17 | `c70768e55c` | Fix optimizer worker mixed-frequency wire keys | covered | `portfolio.optimizer.instrument-keyed-codec` |  |
| 2026-05-18 | `4d1e7d4f9b` | Fix optimizer KPI delta color semantics | covered | `views.portfolio.optimize.scenario-kpi-strip` |  |
| 2026-05-18 | `b65e847f65` | Fix optimizer spot asset labels | covered | `portfolio.optimizer.application.instrument-labels` |  |
| 2026-05-18 | `be0a81bdfe` | fix: plot current portfolio on optimizer frontier | not a bug |  | 23-file feature adding a current-portfolio point to the frontier (new payload, history workflow, chart layer, ExecPlans); feature work labelled fix... |
| 2026-05-18 | `fe297b1de6` | fix dev server shadow startup | not testable |  | tooling-build-ci-docs: package.json npm scripts only (shadow:stop before watch). |
| 2026-05-20 | `13da433554` | Fix optimizer exclusion ID aliasing | covered | `portfolio.optimizer.actions.universe` | writer-proven only (verifier did not mutate); separate live allowlist-alias defect found (L2) |
| 2026-05-20 | `9cdde25afc` | Fix optimizer worker freeze on draft asset add | covered | `portfolio.optimizer.infrastructure.run-bridge` |  |
| 2026-05-20 | `f327f82899` | Fix draft add asset keyboard navigation | not testable |  | browser-dom-timing-network: Changes input type text->search and adds a CSS active-row style; keyboard navigation behaviour needs real browser focus... |
| 2026-05-21 | `6e1d048949` | Fix optimizer return input focus stepping | covered | `views.portfolio.optimize.return-views-panel` |  |
| 2026-05-21 | `86d5f30df1` | fix: tighten optimizer confidence controls | not testable |  | css-or-visual-only: Spacing/size/label restyling of confidence buttons; test asserts literal tooltip/aria strings. |
| 2026-05-21 | `9b1deff1af` | fix: reuse optimizer asset icons in views popover | covered | `views.portfolio.optimize.return-views-panel` |  |
| 2026-05-21 | `bb004737a3` | fix: anchor optimizer objective selector | not testable |  | css-or-visual-only: Reworks the objective menu from a backdrop modal into an anchored popover (class, role/aria attrs, CSS); correctness is layout/... |
| 2026-05-21 | `e987676d2f` | fix: align optimizer return percent suffix | not testable |  | css-or-visual-only: Percent suffix alignment via padding and wrapper shell classes; visual only. |
| 2026-05-22 | `429a092965` | Fix optimizer current portfolio view returns | covered | `portfolio.optimizer.application.engine.context` |  |
| 2026-05-22 | `6c0765e236` | Fix objective switch from Use my views | not covered |  | fix was deliberately reversed by 4e901d864; old behaviour is now specified |
| 2026-05-22 | `f8c50a7aa1` | Fix optimizer views draft popover | covered | `portfolio.optimizer.application.view-model.scenario` |  |
| 2026-05-23 | `34f0492b76` | fix: show current to target sharpe KPI | covered | `views.portfolio.optimize.scenario-kpi-strip` |  |
| 2026-05-23 | `bc83bf1c84` | Fix optimizer draft rebalance preview state | covered | `portfolio.optimizer.application.rebalance-preview` | confirmed in repair round 2 (2026-12-08) |
| 2026-05-24 | `37dd5ce150` | fix: retain stale optimizer scenario output | covered | `views.portfolio.optimize.scenario-detail-view` |  |
| 2026-05-24 | `6ebc149c0d` | fix: restore wallet from authorized provider | covered | `wallet.core` |  |
| 2026-05-24 | `9cfa8d141a` | fix: preserve optimizer scenario address on resave | covered | `portfolio.optimizer.application.scenario-state` |  |
| 2026-05-24 | `ed6fe45965` | Fix optimizer scenario IndexedDB persistence | covered | `portfolio.optimizer.infrastructure.persistence` |  |
| 2026-05-24 | `f8de65739a` | fix: auto recompute stale optimizer scenarios | covered | `portfolio.optimizer.actions.run` |  |
| 2026-05-25 | `17a32b0e27` | Fix portfolio benchmark relative metrics | covered | `portfolio.metrics.builder.benchmark` | confirmed in repair round 2 (2026-12-08) |
| 2026-05-25 | `213abfdb79` | Fix trader benchmark return clipping | covered | `views.portfolio.vm.benchmarks.computation` |  |
| 2026-05-25 | `8e3cceb133` | Fix portfolio staking account HYPE | covered | `views.portfolio.vm.equity` |  |
| 2026-05-25 | `bf8fc6a750` | Fix portfolio trader benchmark returns | covered | `portfolio.actions` |  |
| 2026-05-26 | `8e3e2d19de` | Fix optimizer stale rerun loop | covered | `portfolio.optimizer.application.run-identity` |  |
| 2026-05-26 | `d26eb8525c` | Fix optimizer HIP-3 history identity | covered | `portfolio.optimizer.application.history-loader.api-v2.discovery` | confirmed in repair round 2 (2026-12-08) |
| 2026-06-01 | `650081d3fb` | Fix optimizer asset icons | covered | `views.asset-icon-optimizer` |  |
| 2026-06-01 | `807b34d1ba` | Fix optimizer frontier layout at desktop widths | not testable |  | css-or-visual-only: Only Tailwind grid classes and wrapper layout changed; correctness is visual at 1280px and covered by a Playwright spec. |
| 2026-06-03 | `27ffb99da2` | Fix subaccount create input width | not testable |  | css-or-visual-only: Single class change (h-8 to h-10, add w-full); no data behavior. |
| 2026-06-03 | `945a0c9997` | Fix subaccount transfer flow arrow | not testable |  | css-or-visual-only: Glyph literal and grid/button sizing tweak for visual rendering of the arrow; the only assertions are literal strings with no g... |
| 2026-06-04 | `88693db9c1` | fix: align unified subaccount sendAsset transfers | covered | `subaccounts.effects` |  |
| 2026-06-04 | `c9fc678cc5` | Fix subaccount market order context | covered | `state.trading` |  |
| 2026-06-05 | `0baa27861d` | fix: keep one-year monte carlo horizon selectable | covered | `views.portfolio.montecarlo.controls` |  |
| 2026-06-05 | `b9434ee577` | fix: show and transfer HIP-3 named-DEX USDC collateral in balances | covered | `views.account-info.projections.balances-named-dex` |  |
| 2026-06-07 | `1949d22a8e` | fix: route sub-account transfers by master mode; keep rows during load | covered | `account.context` |  |
| 2026-06-07 | `237d7077b4` | fix: load spectated master subaccounts read-only | covered | `subaccounts.actions` |  |
| 2026-06-07 | `3f10a6d517` | fix: route named-DEX/subaccount/pooled USDC transfers via sendAsset | covered | `funding.domain.preview` |  |
| 2026-06-07 | `cf5c6699ba` | fix: validate pooled named-DEX transfer max against default perps | covered | `funding.domain.availability` |  |
| 2026-06-07 | `df2a90c508` | fix: recover Sub-Accounts page stuck at Loading after a transfer | covered | `subaccounts.actions` |  |
| 2026-06-07 | `f336f0e3f4` | Fix subaccount owner mode scoping | covered | `account.context` |  |
| 2026-06-08 | `3a65c29f54` | Fix outcome sub-market selection routing | covered | `asset-selector.actions` |  |
| 2026-06-08 | `5a16e39609` | Fix spectated referral rewards | covered | `referrals.vm` |  |
| 2026-06-08 | `b8eb2b5ed5` | Fix referrals route export | not testable |  | tooling-build-ci-docs: Bug is a missing ^:export/goog.exportSymbol surviving advanced compilation of a lazy route module; there is no input space a... |
| 2026-06-08 | `dbafb78eab` | Fix referral row field rendering | covered | `views.referrals-view` |  |
| 2026-06-08 | `f2d08215a2` | Fix outcome option dropdown layering | not testable |  | css-or-visual-only: Z-index, relative positioning, background colour and DOM region nesting for hover layering; correctness depends on real browser... |
| 2026-06-08 | `f5d69b85de` | Fix subaccount master snapshot transfer max | covered | `views.subaccounts-view` | confirmed in repair round 2 (2026-12-08) |
| 2026-06-08 | `ffa0d29196` | Fix close-position market IOC pricing | covered | `account.history.position-reduce-pricing` |  |
| 2026-06-09 | `059126fb80` | Fix optimizer remove button aria label | covered | `views.portfolio.optimize.setup-universe` |  |
| 2026-06-09 | `3e8aa7fc8c` | Fix outcome tooltip duplicate scrolling | covered | `views.active-asset.outcome-tooltip` |  |
| 2026-06-09 | `68f2e6a531` | Fix optimizer short side button colors | covered | `views.portfolio.optimize.setup-universe` |  |
| 2026-06-09 | `79eb0f1e91` | Fix mutation test runner completion | not testable |  | tooling-build-ci-docs: Fix switches the shadow-cljs :test target to a node-script runner that exits explicitly after cljs.test completes (a hang-on... |
| 2026-06-09 | `e13f8d5eaf` | Fix outcome submarket selector menu | not a bug |  | Mislabeled feature work: adds sortable columns, search and restyled menu (grid/width/background styles) with no prior incorrect behaviour to regres... |
| 2026-06-10 | `d595ffe51b` | Fix outcome side market switching | covered | `order.actions` |  |
| 2026-06-10 | `f34806d54c` | feat: add fill sounds, live leverage taunts, massive buy/sell, layout fixes | not a bug |  | Feature commit (WebAudio sfx, degen-theme leverage tiers, stacked side selectors, layout tweaks) labelled feat; nothing in it corrects previously w... |
| 2026-06-11 | `33cbcb72bc` | Redesign optimizer advanced overrides and fix dead controls | covered | `portfolio.optimizer.actions.draft` |  |
| 2026-06-11 | `4c82471efa` | Fix nightly mobile trade spectate fixture | not testable |  | tooling-build-ci-docs: Swaps a spectate address inside browser-inspection nightly scenario JSON fixtures (and a node test for that tooling); no src... |
| 2026-06-11 | `53dee3e31b` | Fix optimizer allocation change colors | not testable |  | css-or-visual-only: Adds a hook class name to the change cell so a CSS rule can colour it; correctness is the stylesheet rendering, no data rule. |
| 2026-06-11 | `5d718d8b23` | Fix optimizer pipeline timeout for large universes (>100 assets) | covered | `portfolio.optimizer.infrastructure.history-api-v2-client` |  |
| 2026-06-11 | `7cb205f13b` | Fix spectate modal watchlist search | duplicate |  | of cbcc37c5a5 |
| 2026-06-11 | `96db473816` | Fix optimizer allocation change colors | duplicate |  | of  |
| 2026-06-11 | `cbcc37c5a5` | Fix spectate modal watchlist search | covered | `views.spectate-mode-modal.search` |  |
| 2026-06-11 | `dca10a6685` | Redesign optimizer advanced overrides and fix dead controls | covered | `portfolio.optimizer.actions.draft` |  |
| 2026-06-11 | `f2bf6adfcf` | Fix optimizer pipeline timeout for large universes (>100 assets) | covered | `portfolio.optimizer.infrastructure.history-api-v2-client` |  |
| 2026-06-11 | `f3b83c0b6e` | Memoize optimizer snapshot and history alignment to fix checkbox lag | covered | `portfolio.optimizer.application.current-portfolio` |  |
| 2026-06-11 | `ff71c31499` | Memoize optimizer snapshot and history alignment to fix checkbox lag | not testable |  | other: A performance fix (volatile! memos at current_portfolio.cljs:153/171/418, request_builder.cljs:510, setup_readiness.cljs:62). The bug is mai... |
| 2026-06-12 | `2886d7f9c1` | Fix optimizer HIP-3 icon rendering | covered | `views.asset-icon-optimizer` |  |
| 2026-06-12 | `35d78273fc` | Reuse in-memory optimizer history across runs; fix progress step order | covered | `portfolio.optimizer.application.setup-readiness-current-history` |  |
| 2026-06-12 | `6a1b8505fd` | Fix optimizer progress bars freezing then jumping to completion | covered | `portfolio.optimizer.application.progress` |  |
| 2026-06-12 | `c7ffbc3006` | Fix optimizer progress bars freezing then jumping to completion | covered | `portfolio.optimizer.application.progress` |  |
| 2026-06-12 | `cc18ad019e` | Fix optimizer HIP-3 icon rendering | covered | `views.asset-icon-optimizer` |  |
| 2026-06-12 | `dcae62754a` | Reuse in-memory optimizer history across runs; fix progress step order | covered | `portfolio.optimizer.application.setup-readiness-current-history` |  |
| 2026-06-15 | `0a24b72109` | fix(perf): make main.js bundle budget a soft advisory, not a build gate | not testable |  | tooling-build-ci-docs: Changes a JS tooling script, a budget JSON value and a CI workflow. It is not ClojureScript logic, and the budget value is a... |
| 2026-06-15 | `53c4831e71` | Fix false spot "Not enough USDC" by re-projecting size on book ticks | covered | `trading.order-form-context-sync` | verifier caught both parts by hand edit (quote sizing); separate percent-sizing defect found and fixed 2026-12-08 (L6) |
| 2026-06-15 | `81654b69e0` | Fix spectate watchlist prefilter | covered | `account.spectate-mode-actions` |  |
| 2026-06-15 | `db7ee904c1` | fix(perf): re-ratchet main.js bundle budget and gate it in PR CI | not testable |  | tooling-build-ci-docs: Raises a bundle-size ceiling constant in a JSON file and adds a CI workflow step. |
| 2026-06-15 | `dff8855545` | Fix spectate start prefill flag | covered | `account.spectate-mode-actions` |  |
| 2026-06-15 | `e7bc0b4c07` | docs: fix lint:docs CI gate | not testable |  | tooling-build-ci-docs: Only edits markdown exec plans and a doc front-matter date to satisfy the docs lint. |
| 2026-06-19 | `3d0677dde9` | fix(account-info): resolve spot coin names in account tables (@230 -> USDH) | covered | `startup.route-refresh` |  |
| 2026-06-19 | `801b8c7238` | fix(test): make outcome/referral date assertions timezone-agnostic | not testable |  | test-only-change: Only edits test expectations (EDT literals to local getters) plus a docs date; no src change. |
| 2026-06-20 | `7b1d3dde26` | fix(account-tabs): align active-tab indicator and focus ring | not testable |  | browser-dom-timing-network: Fix reads real offsetLeft/offsetWidth in a :replicant/on-render hook plus CSS focus ring; needs real DOM layout. |
| 2026-06-21 | `0fa1a8d668` | fix(optimizer): show spot token symbols instead of @<index> on rebalance preview | covered | `portfolio.optimizer.application.spot-token-labels` | confirmed in repair round 2 (2026-12-08) |
| 2026-06-22 | `2da80dd5e1` | fix(optimizer): draw long/short reference frontier so the recommendation sits on | covered | `portfolio.optimizer.application.display-frontier` |  |
| 2026-06-22 | `cdf5bb2bb1` | fix(optimizer): reword v4 CSS comments to satisfy canonical-naming guard | not testable |  | tooling-build-ci-docs: Comment wording in results.css to satisfy a node lint script; no behaviour. |
| 2026-06-23 | `9c00237edc` | fix(optimizer): rebalance-preview fidelity — kill phantom legs, honest fees, siz | covered | `portfolio.optimizer.domain.rebalance-execution-view` |  |
| 2026-06-24 | `9f41878d7d` | test: harden funding-comparison and optimizer regression tests | not a bug |  | Changes only Playwright specs, a frontier chart test, tracker spreadsheet and ExecPlan; no src fix. |
| 2026-06-25 | `0cf182fb1c` | Fix stale open orders after fills | covered | `account.surface-service` |  |
| 2026-06-25 | `4c98688fd4` | fix(optimizer): safelist arbitrary grid-cols so the Tailwind JIT can't drop them | not testable |  | tooling-build-ci-docs: tailwind.config.js safelist only; same JIT bug class as e73c15bcba (config/build). |
| 2026-06-25 | `e73c15bcba` | fix(optimizer): restore universe panel grid via static CSS column tracks | not testable |  | css-or-visual-only: Moves grid column tracks from Tailwind arbitrary classes to static CSS to avoid JIT dropping them; layout only. |
| 2026-06-28 | `0126d77b37` | fix(optimizer): treat below-minimum blocked rows as exclusions, not a halted run | covered | `portfolio.optimizer.application.execution` |  |
| 2026-06-28 | `16d07008eb` | fix(optimizer): rest passive orders instead of crossing; reprice post-only on re | covered | `portfolio.optimizer.application.execution` |  |
| 2026-06-28 | `6230a7c8c3` | fix(optimizer): price execution against the native mark, not the proxy close | covered | `portfolio.optimizer.application.setup-readiness` |  |
| 2026-06-28 | `cd0aed5ad5` | fix(optimizer): show resting orders as open, not filled; scale realized slippage | covered | `portfolio.optimizer.application.execution` | confirmed in repair round 2 (2026-12-08) |
| 2026-06-28 | `dd9aec057c` | fix(optimizer): make execution orders submittable and prompt unlock when locked | covered | `portfolio.optimizer.application.execution` |  |
| 2026-06-29 | `2352affec7` | fix(ci): stabilize coverage gate | not testable |  | tooling-build-ci-docs: CI/coverage script change plus an env-var switch (HYPEROPEN_OPTIMIZER_WORKER_SOLVER) choosing between two fixed solver fns;... |
| 2026-06-29 | `51743d1a4b` | fix(optimizer): plot Current frontier marker on the selected-universe basis | covered | `portfolio.optimizer.application.engine` |  |
| 2026-06-29 | `b1e84c6edf` | fix(optimizer): reframe the execution margin figure as account leverage + headro | covered | `portfolio.optimizer.domain.rebalance-execution-view` |  |
| 2026-06-29 | `f6f7f02d98` | fix(optimizer): consolidate the duplicate "Load my holdings" affordance | not a bug |  | UX dedupe of two buttons and a label rename; not a defect with an input-dependent failure. |
| 2026-06-30 | `8b5ce53f4e` | fix(optimizer): harden execution — block stale recommendations + reflect live fi | covered | `portfolio.optimizer.actions.execution` |  |
| 2026-06-30 | `b92840b26c` | fix(optimizer): show the deciphered exchange error in the execution Detail, not  | covered | `portfolio.optimizer.application.execution-workflow` |  |
| 2026-07-01 | `47112e579e` | fix(ci): unstick namespace and websocket gates | not testable |  | test-only-change: Only changes websocket runtime_test.cljs to make a timing-based coalescing test deterministic with a manual scheduler; no src cha... |
| 2026-07-01 | `9c3adc60dd` | fix(optimizer): compact constraints panel with fixed-scale exposure pad + sticky | partial | `portfolio.optimizer.domain.exposure-policy` | same patch as a39f8c9de0; percent net bands fixed 2026-12-08 (L4); still partial after repair round 2 |
| 2026-07-01 | `a39f8c9de0` | fix(optimizer): compact constraints panel with fixed-scale exposure pad + sticky | partial | `portfolio.optimizer.domain.exposure-policy` | absolute net bands covered (writer-proven); percent net bands fixed 2026-12-08 (L4); still partial after repair round 2 |
| 2026-07-01 | `a3e9c8f851` | fix(optimizer): keep policy pickers visible for Black-Litterman + refresh Playwr | code gone |  | The branch that replaced the whole pane with the BL workspace was removed; policy-pane at HEAD always renders objective/constraints/model sections... |
| 2026-07-01 | `ffbffb1164` | fix(vaults): tolerate unavailable index cache storage | covered | `vaults.infrastructure.list-cache` |  |
| 2026-07-02 | `053a6dc36f` | fix(optimizer): declutter universe rows, clarify return-view confidence | not testable |  | css-or-visual-only: Removes per-row chips, resizes buttons and relabels a control; correctness is presentational with no generalisable rule. |
| 2026-07-02 | `2a5d70547f` | fix(optimizer): raise setup type scale, add visible holdings-loading state | covered | `portfolio.optimizer.application.view-model.workspace` |  |
| 2026-07-02 | `36c1d4e357` | fix(optimizer): consolidate Risk-adjusted/Use-my-views into Maximum Sharpe with  | not a bug |  | Large feature/refactor (preset consolidation, new return-views rail, view library, persistence) labelled fix; the stated defect (every asset seeded... |
| 2026-07-02 | `4e901d8649` | fix(optimizer): consolidate Risk-adjusted/Use-my-views into Maximum Sharpe with  | covered | `portfolio.optimizer.application.return-views-run-gate` | confirmed in repair round 2 (2026-12-08) |
| 2026-07-02 | `86643eea94` | fix(optimizer): send canonical backend id for history-bundle requests | covered | `portfolio.optimizer.infrastructure.history-api-v2-client` |  |
| 2026-07-02 | `8728eaba17` | fix(optimizer): default the setup page to holdings, auto-reveal results, fix spo | covered | `asset-selector.markets` |  |
| 2026-07-02 | `9f841dfa3e` | fix(optimizer): declutter universe rows, clarify return-view confidence | not a bug |  | UI declutter and relabel (removed chips, 'Med' to 'Medium', button size); product/visual redesign, no defect with a general invariant. |
| 2026-07-02 | `bb1f6998da` | fix(optimizer): raise setup type scale, add visible holdings-loading state | not a bug |  | Typography/visual redesign plus a new derived loading state (feature work labelled fix); no pre-existing wrong behaviour with an input-dependent fa... |
| 2026-07-02 | `c3aef882e4` | fix(optimizer): default the setup page to holdings, auto-reveal results, fix spo | covered | `asset-selector.markets` |  |
| 2026-07-02 | `cfd0a38d96` | fix(optimizer): send canonical backend id for history-bundle requests | covered | `portfolio.optimizer.infrastructure.history-api-v2-client` |  |
| 2026-07-03 | `0b605451bb` | fix(optimizer): disclose holdings-seeded constraints + plan close-out (journey-i | covered | `views.portfolio.optimize.setup-constraint-controls` |  |
| 2026-07-03 | `19ebe99386` | fix(optimizer): unwedge the post-save draft workspace (journey-integrity M1) | covered | `portfolio.optimizer.application.view-model.scenario` |  |
| 2026-07-03 | `24cee45931` | fix(optimizer): reorder draft page around review-and-act, not tune-the-solver | not testable |  | css-or-visual-only: Page-layout redesign (CTA placement, disclosure collapse, rail order) plus a footer-padding CSS fix and a Replicant keyed-sibli... |
| 2026-07-03 | `26a15f9a8b` | fix(optimizer): seed/restore reliability + no-op feedback (journey-integrity M3) | covered | `portfolio.optimizer.infrastructure.draft-autosave` |  |
| 2026-07-03 | `3f87171f62` | fix(optimizer): unwedge the post-save draft workspace (journey-integrity M1) | covered | `portfolio.optimizer.application.view-model.scenario` |  |
| 2026-07-03 | `61d4a6a566` | fix(optimizer): honest diagnostics and grouped warnings (journey-integrity M4) | covered | `views.portfolio.optimize.results-diagnostics-rail` |  |
| 2026-07-03 | `6ec0b8ff52` | fix(optimizer): reconcile execution commit-point numbers (journey-integrity M2) | covered | `views.portfolio.optimize.execution-tab` |  |
| 2026-07-03 | `751e9fc068` | fix(optimizer): reconcile execution commit-point numbers (journey-integrity M2) | covered | `views.portfolio.optimize.scenario-kpi-strip` |  |
| 2026-07-03 | `873602fc9a` | fix(optimizer): reorder draft page around review-and-act, not tune-the-solver | not a bug |  | Layout/IA redesign mislabeled fix; the two incidental defects (footer eclipse = CSS/layout, details state reset = Replicant key reconciliation in a... |
| 2026-07-03 | `a270a6d12d` | fix(optimizer): honest diagnostics and grouped warnings (journey-integrity M4) | covered | `views.portfolio.optimize.results-diagnostics-rail` |  |
| 2026-07-03 | `c5088f2365` | fix(optimizer): seed/restore reliability + no-op feedback (journey-integrity M3) | covered | `portfolio.optimizer.infrastructure.draft-autosave` |  |
| 2026-07-03 | `c5677beb43` | fix: retire dead refinement open/close plumbing, fix footer eclipse on page-scro | not testable |  | css-or-visual-only: Half is dead-code removal (actions deleted, nothing to assert); the real fix is flex height/padding classes (h-full removal, sh... |
| 2026-07-03 | `cc65769d42` | fix(optimizer): disclose holdings-seeded constraints + plan close-out (journey-i | covered | `views.portfolio.optimize.setup-header` | confirmed in repair round 2 (2026-12-08) |
| 2026-07-03 | `fe4a99fa55` | fix: retire dead refinement open/close plumbing, fix footer eclipse on page-scro | not testable |  | revert-or-mislabeled: Dead-code removal of never-dispatched actions plus CSS height/padding changes for the footer; no behavioral bug to regress in... |
| 2026-07-04 | `40ee85ae1d` | fix(optimizer): expand return views by default for Maximum Sharpe | covered | `portfolio.optimizer.application.return-views` |  |
| 2026-07-04 | `410a49d8e7` | fix(optimizer): right rail becomes a decision aid, not a status panel | not a bug |  | Feature-scale right-rail redesign (new Data health verdict, relabels, collapses); severity ranking and verdict logic it introduced are covered by t... |
| 2026-07-04 | `5cb32c91da` | fix(optimizer): consolidate duplicate goal/preset controls into one | not a bug |  | UI restructure (removes a duplicate control row); the one footgun mentioned is wiring of a card click, not a generalisable rule. |
| 2026-07-04 | `7872a91b2e` | fix(optimizer): memoize by-instrument return inputs to stop drag jank | covered | `portfolio.optimizer.application.engine.context` |  |
| 2026-07-04 | `886bff4dac` | fix(optimizer): reduce duplicated copy on setup screen, surface drag hint | not a bug |  | Copy diet and element repositioning (hint above pad, summaries hidden while open); visual/copy redesign. |
| 2026-07-04 | `9817520e0f` | fix(optimizer): consolidate duplicate goal/preset controls into one | not a bug |  | UI consolidation removing a duplicate control row; layout/IA change, no defect with a generalisable invariant. |
| 2026-07-04 | `98c2b04640` | fix(optimizer): read every open-order source for stale-order recognition + refre | covered | `portfolio.optimizer.application.execution-carryover` |  |
| 2026-07-04 | `98fa0fb9f2` | fix(optimizer): grow rail return-views editor and add scroll affordance | not testable |  | css-or-visual-only: Only setup.css height clamp and scrollbar styling changed. |
| 2026-07-04 | `a73cf81364` | fix(optimizer): reduce duplicated copy on setup screen, surface drag hint | not a bug |  | Copy diet and element relocation; visual/layout refactor labelled fix. |
| 2026-07-04 | `aa3b933d3c` | fix(optimizer): memoize by-instrument return inputs to stop drag jank | covered | `portfolio.optimizer.application.engine.context` |  |
| 2026-07-04 | `c8a801c584` | fix(optimizer): right rail becomes a decision aid, not a status panel | not a bug |  | Feature/redesign of rail layout and copy (label renames, collapsed sections); no defect with a generalisable oracle. |
| 2026-07-04 | `d442daacae` | fix(optimizer): demote non-actionable data-health warnings to notes | covered | `portfolio.optimizer.application.view-model.setup` |  |
| 2026-07-04 | `e88d6cfe74` | fix(optimizer): demote non-actionable data-health warnings to notes | covered | `portfolio.optimizer.application.view-model.setup` |  |
| 2026-07-04 | `ea4369e388` | fix(optimizer): expand return views by default for Maximum Sharpe | covered | `portfolio.optimizer.application.return-views` |  |
| 2026-07-04 | `ec26990970` | fix(optimizer): grow rail return-views editor and add scroll affordance | not testable |  | css-or-visual-only: Only CSS (clamp height, scrollbar styling) changed. |
| 2026-07-04 | `fc3f4a8fbf` | fix(optimizer): read every open-order source for stale-order recognition + refre | covered | `portfolio.optimizer.application.execution-carryover` |  |
| 2026-07-05 | `0a47955f25` | fix(optimizer): price market orders to cross + surface row rejections | covered | `portfolio.optimizer.application.execution` |  |
| 2026-07-05 | `0ee84338a4` | fix(optimizer): stop @tailwindcss/forms padding from clipping proxy select text | not testable |  | css-or-visual-only: Adds py-0/leading-none classes to fix computed-style clipping; only visible in a real browser. |
| 2026-07-05 | `2298d69fc3` | fix(optimizer): stop doubling the dex prefix on named-DEX position ids | covered | `portfolio.optimizer.contracts.migrations` |  |
| 2026-07-05 | `558f95f821` | fix(optimizer): report the covariance window on proxy cards, not the overlap | covered | `portfolio.optimizer.application.view-model.setup-history-assumption-cards` |  |
| 2026-07-05 | `68a6ad69a4` | fix(optimizer): report the covariance window on proxy cards, not the overlap | covered | `portfolio.optimizer.application.view-model.setup-history-assumption-exposure` |  |
| 2026-07-05 | `7cbbb27052` | fix(optimizer): recompute alignment calendars poisoned by the fetch superset | covered | `portfolio.optimizer.application.history-loader.api-v2.alignment` |  |
| 2026-07-05 | `867f957fea` | fix(optimizer): make reference-only catalog proxies actually load | covered | `portfolio.optimizer.application.history-workflow` |  |
| 2026-07-05 | `9cafd13feb` | fix(optimizer): keep named-DEX working orders live on the Execution tab | covered | `portfolio.optimizer.infrastructure.working-order-refresh` |  |
| 2026-07-05 | `a3a729df5a` | fix(optimizer): stop @tailwindcss/forms padding from clipping proxy select text | not testable |  | css-or-visual-only: Added py-0/leading-none classes to fix visual clipping. |
| 2026-07-05 | `aad70ae534` | fix(optimizer): make reference-only catalog proxies actually load | covered | `portfolio.optimizer.application.history-prefetch` |  |
| 2026-07-05 | `af063444f0` | fix(optimizer): give proxy picker its own row, drop BETA chip | not testable |  | css-or-visual-only: Layout move to avoid clipped width; correctness is visual. |
| 2026-07-05 | `b5a6ca6291` | fix(optimizer): keep named-DEX working orders live on the Execution tab | covered | `portfolio.optimizer.infrastructure.working-order-refresh` |  |
| 2026-07-05 | `cddccdf472` | fix(optimizer): price market orders to cross + surface row rejections | covered | `portfolio.optimizer.application.execution` |  |
| 2026-07-05 | `cea7a67941` | fix(optimizer): recompute alignment calendars poisoned by the fetch superset | covered | `portfolio.optimizer.application.history-loader.api-v2.alignment` |  |
| 2026-07-05 | `e7f01a2d40` | fix(optimizer): give proxy picker its own row, drop BETA chip | not testable |  | css-or-visual-only: Layout move of a dropdown (clipped width) and removal of a chip; correctness is visual. |
| 2026-07-05 | `f7770d15d1` | fix(optimizer): stop doubling the dex prefix on named-DEX position ids | covered | `portfolio.optimizer.application.current-portfolio` | writer-proven only (verifier did not mutate); separate id-migration defects found and fixed 2026-12-08 (L3) |
| 2026-07-06 | `221186547d` | fix(optimizer): render workspace runs of saved scenarios on the draft alias | covered | `portfolio.optimizer.application.view-model.scenario` |  |
| 2026-07-06 | `64e2faf708` | fix(optimizer): make the Modeled/Conservative chip tooltip appear instantly | not testable |  | css-or-visual-only: Replaces native title with CSS hover-card; timing and group-hover are visual/browser behaviour. |
| 2026-07-06 | `67b2dadf1a` | fix(optimizer): make the Modeled/Conservative chip tooltip appear instantly | not testable |  | css-or-visual-only: Replaces native title with a group-hover CSS card; the fix is about hover timing/transition, only observable in a browser. |
| 2026-07-06 | `93d4b6697d` | fix(optimizer): reconcile gross vs venue leverage lenses, stop implying they're  | not a bug |  | Label rename, tooltip copy and a new venue-leverage figure added; feature/clarification, no defect in prior math. |
| 2026-07-06 | `c53efeeb8a` | fix(optimizer): reconcile gross vs venue leverage lenses, stop implying they're  | not a bug |  | Labelled fix but it is a rename plus a new projected venue-leverage feature and tooltip copy; the original numbers were not computed wrongly. |
| 2026-07-06 | `c9b128b065` | fix(optimizer): remembered return views survive removing an asset from the unive | covered | `portfolio.optimizer.application.view-library` |  |
| 2026-07-06 | `dfc30130ab` | fix(optimizer): render workspace runs of saved scenarios on the draft alias | covered | `portfolio.optimizer.application.view-model.scenario` |  |
| 2026-07-06 | `e120ab61ae` | fix(optimizer): remembered return views survive removing an asset from the unive | covered | `portfolio.optimizer.application.view-library` |  |
| 2026-07-07 | `57121b55c8` | fix(optimizer): don't hard-exclude assets whose failed proxy was only a lookback | covered | `portfolio.optimizer.application.history-warning-policy` |  |
| 2026-07-07 | `8c4cc5d3fd` | fix(optimizer): resolve agent-written proxy refs leniently on import | covered | `portfolio.optimizer.application.history-assumptions-io` |  |
| 2026-07-07 | `eae8094b5a` | fix(optimizer): re-decorate draft instruments from discovery at read time | covered | `portfolio.optimizer.application.draft-enrichment` |  |
| 2026-07-08 | `10c47f4604` | Fix vault cache test isolation | not testable |  | test-only-change: Adds opts passthrough to IndexedDB cache functions so tests can inject a store; isolation/infrastructure fix, no behavioural bug... |
| 2026-07-08 | `28dbcf4729` | fix(optimizer): eliminate multi-second setup render stalls from history alignmen | not testable |  | other: Pure performance fix (lazy legacy series, memo key/capacity); outputs unchanged, only detectable by invocation counting, not a value propert... |
| 2026-07-08 | `4bf1a69bf9` | Fix optimizer draft restore runtime registration | covered | `app.actions` |  |
| 2026-07-08 | `971f178d6c` | fix(optimizer): stop re-estimating covariance on objective switch and bucket rol | covered | `portfolio.optimizer.application.engine.context` |  |
| 2026-07-08 | `97c1790d86` | fix(optimizer): eliminate redundant full-universe history double-fetch | covered | `portfolio.optimizer.application.history-merge` |  |
| 2026-07-08 | `a0a75d85fa` | fix(optimizer): forgiven proxy-extension warnings must not badge an aligned asse | covered | `portfolio.optimizer.application.history-warning-policy` |  |
| 2026-07-08 | `a712ba3fcb` | fix(optimizer): stop one thin-history asset from collapsing the whole universe | covered | `portfolio.optimizer.application.history-loader.calendar` |  |
| 2026-07-08 | `b8fee2cb3a` | Fix main bundle budget regression | not testable |  | tooling-build-ci-docs: Moves contract/spec code out of the main bundle to meet a size budget; build-size concern with no behavioural defect. |
| 2026-07-08 | `cf82a95d58` | fix(optimizer): stop setup-grid columns stretching into blank scroll voids | not testable |  | css-or-visual-only: Fix is grid align-items/sticky CSS plus an overflow-capped wrapper class; correctness is a layout concern verified by Playwrigh... |
| 2026-07-08 | `f54cd87a2e` | fix(optimizer): make exposure band changes visible at any pad zoom | not testable |  | css-or-visual-only: Full-length stripe rendering to make bands visible is a visual/layout fix; the only test added is a Playwright spec. |
| 2026-07-09 | `3549d388fc` | fix(optimizer): stop stale proxy-reference-instruments from evicting universe as | covered | `portfolio.optimizer.application.request-builder-reference` |  |
| 2026-07-09 | `6daacf2773` | fix(optimizer): distinguish zero-floor from weight-cap and surface stale-calenda | covered | `portfolio.optimizer.domain.diagnostics` |  |
| 2026-07-10 | `4cb3dec7e0` | fix(workbench): compose exposure scenes from the exported pieces | not testable |  | tooling-build-ci-docs: Workbench scene referenced a removed var, producing a compile warning; no runtime logic. |
| 2026-07-10 | `5bc197f7c9` | fix(optimizer): align the exposure cards column with the pad | not testable |  | css-or-visual-only: Pure layout/alignment tweak (flex, rem cap). |
| 2026-07-10 | `ed62654470` | fix(optimizer): drop the exposure-policy warning from the Run summary | not a bug |  | Product decision to remove a noisy warning (feature removal), not a defect with a failing input; run-verdict is simply back to readiness-only. |
| 2026-07-11 | `0065bef580` | fix(optimizer): fit balance-chart scale to bars, clamp off-scale currents | covered | `views.portfolio.optimize.risk-contributions-card` |  |
| 2026-07-11 | `3f9756f147` | fix(optimizer): balance the zero origin when the book mixes signs | covered | `views.portfolio.optimize.risk-contributions-card` |  |
| 2026-07-11 | `7c3776c220` | fix(workbench): point recommendation scenes at the moved recommendation-deltas | not testable |  | tooling-build-ci-docs: Workbench require pointed at a moved namespace; compile-warning only. |
| 2026-07-11 | `b0d6311ca1` | Fix optimizer mixed-cadence calendar alignment | covered | `portfolio.optimizer.application.history-loader.api-v2.alignment` | confirmed in repair round 2 (2026-12-08) |
| 2026-07-11 | `b1ac41641c` | fix(optimizer): explain the diversification bar color coding in the all-assets b | not testable |  | css-or-visual-only: Legend copy and swatch colours explaining a visual colour coding; the added assertions only pin static legend strings, no gener... |
| 2026-07-12 | `1278646b46` | fix(margin): accept the raw bounds placeholder in the toggle-panel arg spec | covered | `schema.contracts.action-args` |  |
| 2026-07-12 | `1f723a8d1d` | fix(margin): coalesce an order's partial fills when inferring the horizon | covered | `margin-rec.episodes` |  |
| 2026-07-12 | `2a1250dbd9` | fix(optimizer): held assets excluded from optimization no longer sell to zero | covered | `portfolio.optimizer.domain.rebalance` |  |
| 2026-07-12 | `32e892a9dd` | fix(margin): estimate a thin position's horizon from per-market medians | covered | `margin-rec.episodes` |  |
| 2026-07-12 | `383d981b58` | fix(margin): keep coin strings out of :effects/save paths in margin-rec-sync | covered | `margin-rec.actions` |  |
| 2026-07-12 | `71ee426891` | fix(margin): make risk-mode selection update the recommendation instantly | covered | `margin-rec.recommend` |  |
| 2026-07-12 | `f32b3d55e8` | fix(optimizer): bound depth-extrapolated slippage and price TWAP as sliced execu | covered | `portfolio.optimizer.domain.rebalance-execution-view` | confirmed in repair round 2 (2026-12-08) |
| 2026-07-13 | `74cb71d1a3` | fix(margin): use the app's instant styled tooltips instead of native title | not testable |  | css-or-visual-only: Tooltip styling/overflow/focus-within layout rework plus a new helper; correctness is visual hover behaviour, not data. |
| 2026-07-13 | `775e93b0c0` | fix(margin): match the recommended-margin cell background to its neighbors | not testable |  | css-or-visual-only: Single Tailwind background class change for visual consistency; no behavioural rule to generalise. |
| 2026-07-13 | `8e247a4019` | fix(optimizer): kebab-case SVG presentation attrs so Replicant applies them | covered | `views.portfolio.optimize.frontier-chart` | confirmed in repair round 2 (2026-12-08) |
| 2026-07-13 | `98f5ab5586` | fix(margin): unlock-and-replay for batch top-up instead of erroring | covered | `margin-rec.actions` |  |
| 2026-07-13 | `aa918feb9d` | fix(optimizer): don't show "halted" while resting orders are still live | covered | `portfolio.optimizer.application.view-model.execution` |  |
| 2026-07-13 | `b67950300a` | fix(margin): show the new liquidation price to a fixed 2 decimal places | covered | `views.account-info.margin-recommendation-panel` |  |
| 2026-07-13 | `f620ed14b7` | fix(optimizer): net band direct-entry field matches text-input convention | covered | `views.portfolio.optimize.setup-exposure-map` |  |
| 2026-07-14 | `063fa125ad` | fix(positions): restore base-dex book after Hyperliquid dropped webData2 | covered | `websocket.acl.subscription-errors-surfaces` | confirmed in repair round 2 (2026-12-08) |
| 2026-07-15 | `24ebdc79da` | fix(chart): stop cutoff view on symbol load and stale pan/zoom memory | covered | `views.trading-chart.utils.chart-interop.visible-range-persistence` |  |
| 2026-07-15 | `607303385e` | fix(api): migrate REST webData2 call sites to supported endpoints | covered | `api.endpoints.vaults.details` | confirmed in repair round 2 (2026-12-08) |
| 2026-07-26 | `d9ac16cb19` | fix: harden nightly UI QA classification | not testable |  | tooling-build-ci-docs: Changes only tools/browser-inspection .mjs nightly QA scripts and package-lock; not ClojureScript runtime code and outside c... |
| 2026-07-27 | `0b0f154335` | fix(optimizer): count real orderbook contexts as book data in the health rail | covered | `views.portfolio.optimize.execution-tab` |  |
| 2026-07-27 | `6b1dda36d5` | fix(optimizer): charge the maker fee in the worker-built rebalance preview | covered | `portfolio.optimizer.domain.rebalance-execution-view` | confirmed in repair round 2 (2026-12-08) |
| 2026-07-27 | `edf0ff02c3` | fix(optimizer): re-price the execution plan on tab entry, not only after a run | covered | `portfolio.optimizer.actions.execution-restage` | confirmed in repair round 2 (2026-12-08) |
| 2026-08-05 | `fb63d2b243` | fix(optimizer): render the execution order list into stable slots so Resume cann | covered | `views.portfolio.optimize.execution-order-table` |  |
| 2026-08-14 | `8872709635` | fix(staking): correct the ExecPlan record and fix a popover clamp browser QA exp | not testable |  | css-or-visual-only: Main change is ExecPlan/QA docs; the code fix is popover pixel-height estimate constants (460/490) and removing an embedded pan... |
| 2026-08-19 | `57679be386` | fix(trade): make the TWAP browser spec deterministic and guard the write-clobber | not testable |  | test-only-change: Only a Playwright boot-helper retry and an already-existing-test guard (no-handler-emits-two-order-form-writes-test) are added; n... |
| 2026-08-20 | `5c1558de42` | fix(subaccounts): send any spot token from a unified master to a sub-account | covered | `funding.domain.spot-tokens` |  |
| 2026-08-20 | `d4144be733` | fix(trade): count isolated positions in the unified account summary | covered | `views.account-equity.metrics` |  |
| 2026-08-21 | `68cf8ff1b0` | fix(trade): match the venue's unified account leverage and maintenance margin | covered | `views.account-equity.unified` | confirmed in repair round 2 (2026-12-08) |
| 2026-08-21 | `737199193c` | fix(trade): derive the classic Account Equity panel from every dex | covered | `views.account-equity.pricing` |  |
| 2026-08-21 | `d446572189` | fix(trade): repaint the account panel when its lazy tab chunk arrives | covered | `views.trade-view` | confirmed in repair round 2 (2026-12-08) |
| 2026-08-21 | `da7bbf8669` | fix(trade): refresh the L2 order book from Hyperliquid's incremental feed | covered | `websocket.orderbook-l2` |  |
| 2026-08-21 | `dbbc5a3293` | fix(dev): serve the coin-icon route from the dev server, and stop the phantom 80 | not testable |  | tooling-build-ci-docs: Dev-server config and a Clojure dev handler (dev/icon_proxy.clj), not shipped src and not run under cljs node tests. |
| 2026-08-21 | `df3e46cb46` | fix(subaccounts): populate spotMeta so Send Tokens can name spot tokens | covered | `startup.route-refresh` |  |
| 2026-08-21 | `ed4cb6602c` | fix(trade): stop the share glyph crowding Liq. Price, and tidy the card chrome | not testable |  | css-or-visual-only: Pixel column track widths and overflow classes; correctness is measured layout in a browser. |
| 2026-08-22 | `85736c4e51` | feat(portfolio): break Account Activity into sub-tabs and fix transfer direction | covered | `domain.account-ledger` |  |
| 2026-08-22 | `cfbd3cbca1` | fix(trade): group the share card's on-by-default toggles above the opt-in ones | not a bug |  | Cosmetic reordering of a fixed list of toggles; no behavioural defect to generalise over inputs. |
| 2026-08-23 | `6681b97b8b` | fix(optimizer): vendor osqp with its per-solve heap leak fixed | not testable |  | external-api-or-wasm-runtime: WASM heap leak inside a vendored Emscripten package; only observable by running real solves against a 16 MiB heap, no... |
| 2026-08-23 | `841ce8853d` | fix(portfolio): reject impossible returns and stop the covariance collapsing sil | covered | `portfolio.optimizer.domain.history-series` | confirmed in repair round 2 (2026-12-08) |
| 2026-08-23 | `91972686aa` | fix(optimizer): unblock the bundled WASM solver and surface its fallback | not testable |  | external-api-or-wasm-runtime: Bug is a CSP header string in tools/release-assets/security_headers.mjs blocking WebAssembly in a real browser; the s... |
| 2026-08-24 | `99c18e36d4` | fix(optimizer): fix the four defects found while doing the perf work | covered | `portfolio.optimizer.domain.closed-form-support` |  |
| 2026-08-25 | `17f762d213` | fix(optimizer): admit long-but-sparse vaults natively via an off-calendar lane | covered | `portfolio.optimizer.application.history-loader.api-v2.sparse-lane` | confirmed in repair round 2 (2026-12-08) |
| 2026-08-25 | `58eda5a4cb` | fix(portfolio): stop the candle-error write from throwing, skip the dead render  | covered | `api.projections.market` |  |
| 2026-08-25 | `be9cd6cd1a` | fix(portfolio): stop the stale badge blinking on ordinary data refreshes | covered | `views.portfolio.vm.performance` |  |
| 2026-08-25 | `fae67ae1da` | fix(optimizer): honest status and failure semantics for the history load | covered | `portfolio.optimizer.application.setup-readiness-history-load` |  |
| 2026-08-26 | `23b741f154` | fix(views): remove unsupported Replicant fragment tags and guard against new one | covered | `views.footer.links` |  |
| 2026-08-27 | `9369d810cb` | fix(optimizer): diagnose infeasible Minimum risk runs instead of returning an al | partial | `portfolio.optimizer.domain.exposure-reachability` | generator cannot reach the failing input; still partial after repair round 2 |
| 2026-09-12 | `cb1aec170d` | fix: remediate nightly UI QA failures | not a bug |  | A bundle of layout, grid-template and fixed-layer popover work plus new anchor plumbing for the funding tooltip, mostly validated by Playwright. Th... |
| 2026-09-18 | `5c319e427e` | fix(balances): open the spot market when selecting a spot balance row | covered | `asset-selector.markets` |  |
| 2026-09-18 | `64eccaa608` | fix(wallet): sign user actions with the wallet's active chain id | covered | `api.trading.user-actions` |  |
| 2026-10-01 | `7f50bdf9bd` | fix(views): spell tabindex so Replicant writes a real attribute | not testable |  | tooling-build-ci-docs: The defect was an attribute keyword spelling repeated across about 20 static view literals, with no input space to generalis... |
| 2026-10-01 | `9243a6e7ca` | fix(balances): drop the static HyperEVM note under the table | covered | `views.account-info.tabs.balances.location-filter` |  |
| 2026-10-01 | `f3a64573e0` | fix(trade): stop market stats strip scrolling before content overflows | not testable |  | css-or-visual-only: A Tailwind class change (w-max to w-full with a min-content floor) whose correctness is measured scroll width in a real browser... |
| 2026-10-04 | `0b0c00ee96` | fix(trade): resolve bare spot-token markets to their pair coin | covered | `asset-selector.markets-regression-consumers-properties-test; asset-selector.markets` |  |
| 2026-10-04 | `2624da8216` | fix(trade): stop unknown market coins from looping the websocket | covered | `websocket.application.runtime-reducer` |  |
| 2026-10-04 | `4c36181137` | fix(vaults): cap deposit at mode-aware USDC; classic deposits draw from perps | partial | `vaults.domain.transfer-policy` | some behavioural parts of the fix are not caught; still partial after repair round 2 |
| 2026-10-14 | `5ad3180d1c` | fix(spot-balances): refresh spot balances after every fill | covered | `order.effects.spot-refresh` |  |
| 2026-10-16 | `2538ff7550` | fix(optimizer): model vaults from their own history instead of needing a proxy | covered | `portfolio.optimizer.application.history-loader.api-v2.sparse-lane-vault-history` | confirmed in repair round 2 (2026-12-08) |
| 2026-10-16 | `3172fbbda0` | fix(account-equity): drop the redundant Account Equity heading | not a bug |  | Removal of a redundant heading (copy/layout tweak), no defective logic. |
| 2026-10-16 | `8b764fe426` | fix(vaults): stop saved views from silently dropping vaults | covered | `vaults.screener.saved-views` |  |
| 2026-10-17 | `2982a04d20` | fix(vaults): leave vaults closed to deposits out of the screener | covered | `vaults.screener.model` | confirmed in repair round 2 (2026-12-08) |
| 2026-10-17 | `451ecf4cbe` | fix(optimizer): style the tear sheet's profit-share checkbox like the rest of th | not testable |  | css-or-visual-only: Swaps in a shared styled checkbox class; purely visual. |
| 2026-10-17 | `63a3ab9da5` | fix(hyperevm): stop "Checking HyperEVM balances…" from hanging, and animate it | covered | `hyperevm.actions` | confirmed in repair round 2 (2026-12-08) |
| 2026-10-17 | `d323a7b593` | fix(chart): show spot pair names in the chart legend | covered | `views.trading-chart.vm` |  |
| 2026-10-20 | `8d16e3011b` | feat(earn): split Earn contracts, policies and defaults into feature namespaces; | not a bug |  | Namespace-split refactor plus layout; labelled feat, not a bug fix. |
| 2026-10-21 | `178f000bf9` | fix(earn): color-code the account Earn tab and page tables like the design; asse | covered | `views.account-info.tabs.earn` |  |
| 2026-10-21 | `7aa8ec72e7` | style(earn): match the account Earn tab to the design: weights for the system fo | covered | `views.earn.vm` |  |
| 2026-10-21 | `892fda2943` | fix(earn): count lending in Total Account Value, net of borrows; load lending st | covered | `borrow-lend.account` |  |
| 2026-10-21 | `c1999562dd` | test(earn): Playwright spec for the Earn page, modal and account tab; fix Positi | covered | `views.earn.vm` | confirmed in repair round 2 (2026-12-08) |
| 2026-10-22 | `519ac1fd8f` | fix(trading): open order safety is off by default | duplicate |  | of e554f1a626 |
| 2026-10-22 | `90108973db` | fix(chart): refresh an open fill card when its coin label resolves; spot Playwri | covered | `views.trading-chart.utils.chart-interop.trade-layer` |  |
| 2026-10-22 | `9d314abccd` | test(chart): Playwright spec for trades on chart; fix the card on phones and und | covered | `views.trading-chart.utils.chart-interop.trade-layer` |  |
| 2026-10-22 | `e554f1a626` | fix(trading): open order safety is off by default | covered | `trading-settings` |  |
| 2026-10-22 | `e863712a3c` | fix(api): stop amplifying 429 retries and trim background request load | covered | `api.info-client.flow` |  |
| 2026-10-27 | `ef11a624b8` | fix(vol-range): close A0 review findings | covered | `vol-range.contracts` |  |
| 2026-10-28 | `0f1d97914f` | fix(vol-range): merge ladder copies in the store instead of replacing them | covered | `vol-range.application.grid-store` |  |
| 2026-10-28 | `aed99752ea` | fix(vol-range): review fixes for Repair | covered | `vol-range.application.lifecycle` |  |
| 2026-10-28 | `c3f827df45` | fix(vol-range): review fixes for Live fills | covered | `vol-range.application.grid-store-stream-close` |  |
| 2026-10-28 | `dd19bd749e` | fix(vol-range): create the journal store when another branch took the same datab | covered | `platform.indexed-db` |  |
| 2026-10-28 | `ee7cf93be1` | fix(vol-range): review fixes for Replace | covered | `vol-range.application.replace-state` |  |
| 2026-10-29 | `39a9117096` | fix(vol-range): review fixes for Reporting 1 | covered | `vol-range.application.report-coverage` |  |
| 2026-10-29 | `b0bf449a76` | fix(vol-range): review fixes for Reporting 2 | covered | `vol-range.domain.report-marks` | confirmed in repair round 2 (2026-12-08) |
| 2026-10-29 | `c4d7895ad6` | fix(vol-range): re-check a reviewed ladder at its reviewed anchor | covered | `vol-range.application.revalidation` |  |
| 2026-10-29 | `cca060874d` | fix(portfolio): count vault equity in Total Equity and Total Value | covered | `vaults.application.user-equity` |  |
| 2026-10-29 | `dc2c3b86df` | fix(vol-range): use the 12px text floor in the Vol ladders tab | not testable |  | css-or-visual-only: Only Tailwind font-size classes in dock.cljs/ladders.cljs were changed to meet the typography floor; the existing npm test typo... |
| 2026-11-04 | `2359ed83fb` | fix(vol-range): refetch spot balances after ladder cancel, place and repair | covered | `runtime.effect-adapters.vol-range-execution` |  |
| 2026-11-10 | `cdb3e5c81a` | fix(outcomes): single-action ticket, one chance rule, fees and exits | covered | `trading.submit-policy` |  |
| 2026-11-12 | `3d0ae96512` | fix: say why a volatility range placement is waiting, and label perp reviews | covered | `vol-range.application.monitoring-copy` |  |
| 2026-11-12 | `5c245af7f9` | fix: never ask the venue for fills from a negative start time | covered | `vol-range.infrastructure.executor` |  |
| 2026-11-12 | `7cc7afebe3` | fix: show a HIP-3 ladder's orders in Open Orders without a reload | covered | `runtime.effect-adapters.vol-range-execution` |  |
| 2026-11-12 | `c70216f269` | fix: name the dex account that lacks margin in the volatility range refusal | covered | `vol-range.application.plan-margin` | round 2 found every part caught after the L7/L8 fixes; repairer-proven only |
| 2026-11-14 | `ac8ff89a3b` | fix: size perp vol-range sell shortcuts from the long, not short capacity | covered | `vol-range.application.plan-margin-sell-room` | round 2 found every part caught after the L7/L8 fixes; repairer-proven only |
| 2026-11-25 | `4d13a6be51` | fix(trade): keep the market selector reachable on laptop viewports | covered | `views.trade-view.layout-state` |  |
| 2026-12-04 | `2932ed1301` | fix(pnl-share): make the dollar P&L opt-in on share cards | covered | `views.pnl-share.card-data` |  |
| 2026-12-04 | `55021d5904` | fix: rename the eval local so the release build compiles again | not testable |  | tooling-build-ci-docs: A local binding named eval is rejected only by the Closure release compiler in strict mode; the behaviour is identical in no... |
| 2026-12-04 | `e68fa31582` | fix(pnl-share): keep Solar card artwork full size when fields are ticked | covered | `views.pnl-share.templates.solar-stage` |  |
| 2026-12-05 | `32aa5092d7` | fix: only mark a fill as a liquidation when it liquidated the viewed account | covered | `domain.liquidation-fills` | confirmed in repair round 2 (2026-12-08) |
