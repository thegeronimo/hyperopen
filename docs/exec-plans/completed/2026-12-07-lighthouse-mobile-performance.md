# Raise the Lighthouse performance score of hyperopen.xyz on mobile and desktop

This ExecPlan is a living document. The sections `Progress`, `Surprises & Discoveries`, `Decision Log`, and `Outcomes & Retrospective` must be kept up to date as work proceeds. It must be maintained in accordance with `/hyperopen/.agents/PLANS.md` and the public planning contract in `/hyperopen/docs/PLANS.md`.

## Purpose / Big Picture

Lighthouse 13 (the engine behind PageSpeed Insights) scored https://hyperopen.xyz/ at 24 to 63 on mobile and 54 on desktop on 2026-12-07. The mobile score swings between runs because of a race: when `main.js` finishes downloading before Chrome produces its first frame, the static route shell in `#app` is never painted, so First Contentful Paint and Largest Contentful Paint wait for the 4.17MB script to evaluate and the app to render. When the shell does paint first, the page still loses most of its score to Total Blocking Time, which Lighthouse builds from long main-thread tasks during boot.

After this plan, a cold visit paints the static shell immediately on every run, the boot no longer contains multi-hundred-millisecond tasks, and the scores rise substantially on both form factors. To see it, build the release (`npm run build`), serve `out/release-public`, and run Lighthouse 13 against it in mobile and desktop modes; or run PageSpeed Insights against the deployed site.

## Context References

- Direct user request, 2026-12-07: "according to lighthouse performance metrics (https://developer.chrome.com/docs/lighthouse/performance/performance-scoring) make this site 100x more performant."
- Parent plan: `/hyperopen/docs/exec-plans/active/2026-06-11-pagespeed-desktop-performance-90.md` (bundle budget, preloads, spec stripping, perp-only bootstrap). Its bundle diet has since regressed: release `main` grew from 2.9MB to 4.17MB raw.

## How the score is built

Lighthouse 13 weights: Total Blocking Time 30%, Largest Contentful Paint 25%, Cumulative Layout Shift 25%, First Contentful Paint 10%, Speed Index 10%. Scores are simulated (Lantern): Lighthouse records an unthrottled trace, then replays its dependency graph under a slow-4G network and a 4x CPU slowdown on mobile (1x CPU on desktop). Consequences that drive this plan:

- FCP and LCP only include network requests and CPU tasks that happened before the observed paint. If the shell paints before `main.js` evaluates, the 1MB transfer and its evaluation drop out of FCP and LCP entirely.
- TBT sums the part of each simulated main-thread task beyond 50ms between FCP and Time to Interactive. On mobile every real millisecond of a long task costs four, so a 200ms real task contributes about 750ms.

## Baseline evidence (2026-12-07)

Live runs with `npx lighthouse@13`: mobile 24, 25, 63; desktop 54. A run with the Cloudflare beacon blocked scored 65 and a run with `main.js` blocked scored 100, which isolated the problem to the app's own JavaScript and the paint race.

A local release build served with brotli (`out/release-public`) scored mobile 65 and desktop 71. A 4x-throttled Chrome trace with V8 sampling, attributed through release sourcemaps, showed one 3.3s task after the full market catalog arrived. Eighty percent of it was two store watchers comparing the old and new app state with deep `=`: the render loop in `src/hyperopen/runtime/bootstrap.cljs` (`(not= old-state new-state)`) and the selector cache watcher in `src/hyperopen/startup/watchers.cljs` (`(not= old-markets new-markets)`). The full-phase catalog is rebuilt from the same data as the bootstrap catalog, so the two catalogs are equal but not identical and `=` walked every market. The rest of that task was `build-market-state` itself. Smaller costs: `hyperopen.i18n.locale/normalize-locale` called `Intl.NumberFormat.supportedLocalesOf` on every number format, the selector cache persist ran a 215ms idle task, and evaluating `main.js` plus `start!` took 280-360ms throttled.

Sourcemap breakdown of release `main.js` (raw bytes): views 862K (views/trade 287K, of which views/trade/vol_range 127K), vol_range 437K, portfolio 335K (optimizer 244K), cljs.core 247K, funding 243K, websocket 211K, api 201K, schema 144K, account 128K, asset_selector 119K.

## Plan of work

1. Remove the deep-equality watcher work (done in the main worktree, see Progress).
2. Guarantee the shell paints before `main.js` runs, in the release artifacts.
3. Slice or cheapen the full-phase market catalog build and the selector cache persist.
4. Move Vol Range out of the `:main` module.
5. Remove the layout shifts on the trade route.
6. Re-measure, then take the next levers from the remaining long-task list.

## Progress

- [x] (2026-12-07) Measured live and local baselines, isolated the paint race and the watcher cost with traces and sourcemap attribution.
- [x] (2026-12-07) Render loop and selector cache watchers compare by identity; locale validation memoized per candidate. Local release build: desktop 71 → 96 (TBT 806ms → 159ms), mobile TBT 3420ms → 1010ms.
- [x] (2026-12-07) Shell-first boot loader: release HTML preloads `main.js` and a content-hashed `/js/boot.<HASH>.js` inserts it after the first paint is reported (largest-contentful-paint or paint observer, rAF fallback, 500ms timeout, immediate when hidden). `verify_deployment_headers` and the release smoke read main from the boot tag.
- [x] (2026-12-07) Market catalog build runs as a sliced work plan (`hyperopen.utils.work-plan`, `asset-selector/market-state`) yielding between ~8ms slices; concurrent full loads for the same asset share one flight; the selector cache persist is sliced; a shared result is applied once but every caller's success hook still runs (review fix).
- [x] (2026-12-07) Vol Range moved to a lazy `:vol_range` module (648KB raw out of `main`); an eager shim buffers account-stream taps and loads the module when an account is known or Vol Range UI is opened; failed loads retry on a backoff timer (review fix).
- [x] (2026-12-07) Layout shifts: chart mount waits for the candle snapshot instead of mounting an empty chart; reserved space for the loading shells and the mobile price column; the trades stream no longer creates an empty candle slot before the snapshot answers (review fix). The desktop stat-strip scrollbar stays visible (review: hiding it regressed the laptop-fit decision).
- [x] (2026-12-07) Combined local release build, Lighthouse 13, two runs each: mobile 87/87 (FCP 1.07s, LCP 1.07s, TBT ~400ms, CLS 0.000, SI 4.5s), desktop 98/98.
- [x] (2026-12-07) `start!` evaluates main in one task and runs runtime registration plus startup in the next. A first version also yielded between registration and startup; that let a frame render the unrestored default store, and the active-asset row then shrank by 42px (mobile CLS 0.172 on every run). Registration and startup now share a task again, and a test asserts it.
- [x] (2026-12-07) Inter ships as a 133KB Latin subset (`tools/fonts/subset_inter_variable.py`, `InterVariable-latin.woff2`), the only preloaded font. The full 352KB font is a second face whose `unicode-range` lists only the codepoints the subset lacks. The JetBrains Mono preload is gone: no route uses it at boot. Measured on mobile: main's long task starts about 1.45s earlier in the simulation (≈6950ms vs ≈8410ms) and Time to Interactive drops from ≈9.3s to ≈7.9s.
- [x] (2026-12-07) The boot loader initializes ICU locale data (`Intl.NumberFormat.supportedLocalesOf`) right before it inserts main. The first `Intl` call costs ~28ms at 4x CPU whichever API makes it, and it used to land inside main's evaluation (22% of the evaluation samples).
- [x] (2026-12-07) Release tooling boots a chain of modules: `resolveBootModuleChain` orders main's transitive `depends-on` from `manifest.json`; the boot tag lists every chain script (main last); each gets a preload; the boot loader inserts them in order (`async = false`); the shadow loader runtime patch targets the chain's root module; `verify_deployment_headers` checks each; the bundle budget sums each module's gzip; the dev `index.html` loads the chain from the manifest. With a single `:main` module all of this behaves as before.
- [x] (2026-12-07) Most of the portfolio optimizer moved out of `main` into the lazy `portfolio_route` module (about 250KB raw down to 47KB in `main`). Its store watchers now install when that module loads, replaying what changed since boot from recorded baselines. An installer that throws is logged and skipped, so the route module always finishes loading (review fix). Forty-five optimizer action-adapter vars moved to `runtime.action-adapters.portfolio-optimizer`. Thirteen optimizer effect-adapter vars and four vault handoff vars on `vaults.actions` were removed; only tests used them.
- [x] (2026-12-07) The funding workflow moved into the lazy `funding_modal` module (about 226KB raw out of `main`). Before the module loads, an opener action returns one effect that loads the module and dispatches the same action again. Workflow effects load the module first. Repay stays eager. Only a failed load shows the "Couldn't load funding" toast. An error from the redispatched action, or a rejected submit, now propagates instead of being reported as a load failure (review fix).
- [x] (2026-12-07) Release builds boot a chain of six modules: `boot_lib` → `boot_infra` → `boot_streams` → `boot_runtime` → `boot_views` → `main`. Each module is defined by a few root namespaces, chosen from the require graph by layer: libraries; api, schema, domain and state; websocket; runtime adapters and collaborators; views. The chain sits under the `:app` build's `:release` key, so dev builds keep one `main`.
- [x] (2026-12-07) Measured on the local release build with Lighthouse 13 in interleaved runs.
  - Six-module chain, final tree: mobile 89, 91, 94, 96, 97, 97 over six runs (median 95; TBT 176-388ms, Speed Index 3.0-3.6s, TTI about 7.6s, CLS 0; the weaker runs coincided with machine load averages of 100-280); desktop 100, 100, 100 (TBT 0, CLS 0.023).
  - Five-module chain, same code: mobile 93-97 (TBT 156-263ms, Speed Index 2.7-3.6s); desktop 99-100 (TBT 1-6ms, CLS 0.023).
  - Single `main`, same code: mobile 86-89 (TBT 376-466ms, Speed Index 4.1-4.6s, TTI about 12s); desktop 99.
- [x] (2026-12-07) Checks on the six-module build:
  - Release smoke under the release CSP: the boot chain, funding modal, Vol Range on Scale, portfolio (in-app and direct), the optimizer and vaults all load, with no page errors or CSP violations.
  - The dev build boots through `index.html`.
  - All 8 funding Playwright regressions pass.
  - Five `@smoke` tests and the HyperEVM transfer spec's live `activeAssetData` guard fail identically on the untouched base commit; those failures predate this plan.

## Surprises & Discoveries

- The mobile score is bimodal on the live site because of the paint race, not because of network variance. Blocking only the Cloudflare beacon happened to win the race in one run; the beacon is not the cause.
- `cljs.core/=` short-circuits on identical subtrees, so deep comparisons are cheap until two equal-but-rebuilt structures meet. The full catalog phase is exactly that case.

- Lighthouse 13 mobile Speed Index is `1.4 × observed SI + 0.4 × layout SI`, where layout SI is the log2(duration)-weighted average simulated end time of every CPU task that runs Layout. Observed SI is ~0.4-0.7s here, so about 80% of the 4.5s comes from app layouts. They cannot start until `main.js` has downloaded on slow 4G and evaluated (~8.4s simulated). Bytes that share the network with `main.js` (fonts, preloaded modules) therefore move Speed Index more than CPU work does.
- In the simulated long-task list, nearly all remaining mobile TBT is one task: evaluating `main.js` (~370-410ms at 4x). The DevTools-throttled traces show render tasks much longer than Lantern simulates them, so rank levers by the Lighthouse `long-tasks` audit, not by those traces.
- Splitting `main` into chained shadow modules makes each module evaluate in its own task (verified in a trace): `cljs.core` and libraries 58ms, the domain layer 180ms, views and wiring only 38ms. Views are cheap to evaluate; the top-level work is in the domain namespaces.

- Environmental test failures seen at load averages of 250-440, none caused by this work: `coordinated_signing_test` built its order expiry (now + 30s) when the namespace loaded, so a slow suite reached it after expiry (fixed: it builds fresh options per test); several effect-adapter tests make real requests to api.hyperliquid.xyz, and a remote TLS close surfaces as an unhandled `TypeError: terminated` that ends the run; the optimizer worker's 5s runaway budget trips under load.

- Closure's cross-module code motion moves a function definition into the first module that calls it. With the chain, `main` still holds 1.8MB of mostly function definitions while the early modules keep the top-level work. So module bytes say little about evaluation time; measure each script's evaluation task in the trace instead.
- Splitting `main` into a chain cut simulated Time to Interactive from about 12s to about 7.3s and Speed Index by about 1s on mobile. Lantern fetches the six preloaded scripts in parallel, and each evaluates as soon as it and its predecessors arrive, instead of one 3MB download followed by one long evaluation.
- In dev builds the `:devtools` preloads (`hyperopen.telemetry.console-preload` requires `system`, views, and websocket code) are placed in the root module. That pulls a later module's entry down into `boot_lib`, and shadow-cljs refuses with "Module Entry ... was moved out of module". So the chain is release-only.
- The wave-2 lazy-module patches pass the full suite (8691 tests, 0 failures) once the real-network tests are kept from killing the run.

## Decision Log

- Decision: keep the module and font preloads with the boot loader. Rationale: dropping module preloads raised mobile SI from ~4.5s to ~6.2s; dropping font preloads changed nothing measurable. Date: 2026-12-07.
- Decision: the chart area stays empty until the candle snapshot answers rather than mounting an empty chart that resizes. Rationale: the empty chart's price axis and legend grew when data arrived, which was the largest mobile layout shift. Date: 2026-12-07.

- Decision: the render-loop watcher schedules a frame for any non-identical state, even when the new state is equal to the old. Rationale: a redundant Replicant render is a no-op diff and costs far less than walking the whole app state on every `swap!`; identical states (no-op swaps) still skip the frame. Date: 2026-12-07.
- Decision: the selector cache watcher checks the cheap `loaded-at-ms` stamp first and treats an identical market vector as unchanged. A rebuilt but equal catalog is persisted again, on idle. Date: 2026-12-07.

- Decision: do not integrate the first-render split (staged reveal of the trade view over several frames). Rationale: Lighthouse's long-tasks audit put the remaining mobile TBT in script evaluation, not rendering. Its mobile measurements were inconclusive and were taken on a base with CLS 0.172. It also adds a blank main area on every route, and a 5-second blank if startup throws. Date: 2026-12-07.
- Decision: define each boot module by a few root namespaces, not by listing every namespace. Rationale: a namespace lands in the first module whose roots require it, so new code finds its layer automatically. A namespace no root reaches stays in `main`, which costs a little performance but is never incorrect. Date: 2026-12-07.
- Decision: keep `boot_views` as a sixth module. Rationale: it cut main's evaluation task from about 170ms to about 137ms in every interleaved run. Total TBT moved within noise, and the extra module costs about 13KB of gzip. Date: 2026-12-07.
- Decision: leave the soft bundle budget at 640,000 bytes. It now measures the whole boot chain: 758,027 bytes gzip, against 856,895 for `main` alone before wave 2. Rationale: it is advisory, and it remains the target for the bundle diet. Date: 2026-12-07.

## Outcomes & Retrospective

On the local release build, the mobile Lighthouse score rose from 65 to a median of 95 (89-97) and desktop from 71 to 100. The live site had scored 24-63 on mobile and 54 on desktop. The score no longer depends on the paint race: the shell paints first on every run.

Levers by size, mobile:
- Identity checks in the render-loop and selector-cache watchers: TBT 3420ms to 1010ms.
- The shell-first boot loader: fixed FCP and LCP at about 1.1s.
- Vol Range, the optimizer, and funding moved out of `main`.
- The six-module boot chain: TBT about 400ms to about 200ms, TTI 12s to 7.3s.
- The Latin font subset: main's task starts about 1.45s earlier.

What remains:
- Main's evaluation task, about 140ms at 4x CPU.
- `boot_infra`'s evaluation, about 90ms.
- The trading chart module's first render, about 60ms.
- An unattributed startup task of about 60-70ms.
- Desktop CLS of 0.023 from the chart pane's container, present before the chain too.

Further ideas:
- Move top-level work out of the domain namespaces.
- Prefetch `funding_modal` on idle.
- Move the Cloudflare analytics beacon setting off the double beacon (a dashboard setting).

## Validation and Acceptance

- `npm run check`, `npm test`, `npm run test:websocket` pass.
- `npm run build` succeeds and `out/release-public` serves a page that boots the trade view.
- Lighthouse 13 against the local release build, three runs per form factor, records the scores in this plan.
