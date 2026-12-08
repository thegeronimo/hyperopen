# Strategies section with the weekend relative-reversal strategy

This ExecPlan is a living document. The sections `Progress`, `Surprises & Discoveries`, `Decision Log`, and `Outcomes & Retrospective` must be kept up to date as work proceeds. It is maintained in accordance with `/hyperopen/docs/PLANS.md` and the detailed template in `/hyperopen/.agents/PLANS.md`.

## Purpose / Big Picture

Today HyperOpen lets a user place single orders, run Vol Range ladders on one market, and run the portfolio optimizer as a one-shot allocation. It has no place for a rule that acts on many markets on a schedule. After this change a user can open `/strategies`, add a sleeve (one funded account running one strategy) for the weekend relative-reversal strategy, open its This weekend screen on Saturday at 11:15 ET and see what the sleeve will own at noon, what it will cost, and what could stop it; see the entry fill at 12:00, hold through Sunday, see the exit reach `flat` at 20:00, and read the run's report and the sleeve's record against the backtest in the Portfolio Strategies tab. In paper mode (the first release) everything happens except signing, so the user can compare the signal table with an independent calculation for several weekends before any order is sent. A strategy is a data document the runtime interprets, so a second strategy is one EDN document in the catalog, and a user can import, edit and export their own documents without a deploy; the runtime, screens and evaluation are shared.

The rule itself is simple: at Saturday 11:00 ET compute each market's move since Friday's 16:00 ET close, subtract the average move across the eligible markets, and take a dollar position opposite to that relative move, sized in proportion to it, so longs and shorts are equal in dollars. Close everything at Sunday 20:00 ET.

## Context References

Public refs:
- Direct user request in this session (2026-12-07): design and plan a Strategies sleeve to house the weekend relative-reversal strategy; the user asked for the ExecPlan and product spec.
- Research note supplied by the user: "Weekend relative-reversal strategy on Hyperliquid equity perps: implementation spec", 7 December 2026 (not checked in; its rule, parameters and screens are reproduced in the product spec below).

Repo artifacts:
- Product spec: `/hyperopen/docs/product-specs/strategies-weekend-reversal-spec.md` (HO-SPEC-015 v0.3), the screen, parameter, evaluation and strategy-document contract for this plan.
- A second reviewer's design note (2026-12-07, supplied by the user) whose vocabulary, screen hierarchy, run-state rules, fill-session tagging and isolated-margin stance were merged into v0.2.
- Vol Range spec `/hyperopen/docs/product-specs/vol-range-implementation-spec.md` (HO-SPEC-014), whose execution foundations (journal, nonce coordination, execution gate, watcher) this plan reuses.
- `/hyperopen/src/hyperopen/portfolio/optimizer/BOUNDARY.md`, which says the optimizer stays independent; this plan does not call into it.

Local scratch refs (non-authoritative):
- None.

## Progress

- [x] (2026-12-07) Surveyed the codebase for placement; wrote HO-SPEC-015 and this plan.
- [x] (2026-12-07) Milestone 0: venue facts read from the public API and the Hyperliquid and trade.xyz docs; recorded under Surprises & Discoveries. Still open: Saturday depth (the book read was a weekday evening), the holiday-closure page, and a funded confirmation that a subaccount can hold an xyz balance.
- [x] (2026-12-07) Milestone 1: contract, expression language and evaluator, validator, registry, generic domain (schedule, sizing, orders, risk, evaluation) and the weekend strategy as a catalog document; 8 test namespaces, suite 8,692 tests 0 failures, also under TZ=UTC.
- [x] (2026-12-07) Milestone 2: lazy `strategies_route` module, Strategies nav entry, action and effect contracts, `[:strategies]` state, IndexedDB stores (app DB version 10), Strategies home, This weekend and Sleeve settings screens in paper mode. Browser QA in the dev build: add a sleeve, open it, set allocated capital and parameters (out-of-range value shows the validation message), reload the page directly and the sleeve and its capital are restored from IndexedDB; no console errors from the section. Gates: `npm run check` pass, suite 8,716 tests 0 failures under TZ=UTC, websocket suite 631 tests 0 failures, Playwright `tools/playwright/test/strategies.spec.mjs` (add, edit, direct reload, no section console errors) passes.
- [x] (2026-12-07) Milestone 3: pure cycle state machine (`domain/cycle.cljs`), tick-driven run actions (`run_actions.cljs`) with per-sleeve busy set and a Web Lock in the adapter, paced barrier reads (`infrastructure/reads.cljs`), snapshot records, journal-first commits to `strategies-journal`, reload recovery from the journal, missed-snapshot reconstruction from hourly candles, replay over the last N weekends, This weekend screen with run state, step log, result line, replay table and a debug-only development clock. Browser QA in the dev build against the live xyz dex: an armed $2,500 2x paper sleeve stepped with the dev clock through reference → signal (34 markets priced, targets and sizes shown, three names below minimum) → entry (34 paper fills) → hold → exit → reconcile (net -5.1 bps, -$1.28); a further tick after reconcile leaves the run reconciled; a direct reload restores the run and its step log from the journal; Replay last 8 weekends returns eight replay runs; no section console errors. Gates: suite 8,755 tests 0 failures under TZ=UTC, `npm run check` and the websocket suite recorded below in the commit. Not yet done: the hand check of one replayed signal table against the research notebook (needs the notebook's figures), and the closed-tab reconstruction path was exercised through the dev clock rather than a real tab close.
- [ ] Milestone 4: executor, execution gate, entry approval, entry and exit with child orders and imbalance trim, run-state machine to `flat`, Run detail screen (Release S1, placement off by default).
- [ ] Milestone 5: Sunday exit backstop decided and built; placement enabled on the venue Milestone 0 chooses.
- [ ] Milestone 6: Portfolio Strategies tab, run report decomposition, cross-strategy evaluation views, strategy import, editor and export (Release S2).
- [ ] Milestone 7 (conditional): code-tier strategies through SCI in a lazily loaded module behind its own gate, only if a real strategy cannot be expressed declaratively.
- [ ] Gates, Playwright coverage of the route, owner paper-mode run for several weekends.

## Surprises & Discoveries

- Observation: HyperOpen has no server-side trading code. The only Cloudflare function is `functions/api/coin-icon`. Vol Range's spec states the operating model as client-side monitoring while the application runs.
  Evidence: `ls functions/api` prints `coin-icon`; HO-SPEC-014 section 1.1, row "Operating model".
- Observation: the codebase knows `scheduledCancel` only as an order status string in `src/hyperopen/vol_range/application/lifecycle_evidence.cljs`. No position-level timed close is used anywhere.
  Evidence: `grep -rn scheduledCancel src/hyperopen` returns that one line.
- Observation (Milestone 0, 2026-12-07): all 34 universe markets exist on the xyz dex (153 markets in all). 23 are `onlyIsolated` with `marginMode "noCross"`, 11 are cross, matching the reviewer's count. MSTR has no `growthMode`; the other 33 have it enabled, so the fee check must be per market. Max leverage is 10 for most and 20 for TSLA, GOOGL, AAPL, META, AMZN, MSFT, EWY. `szDecimals` ranges 1 to 4.
  Evidence: `metaAndAssetCtxs` with `dex "xyz"`, e.g. `xyz:NVDA sz 3 lev 10 iso False growth enabled`, `xyz:MSTR sz 3 lev 10 iso True growth None`; counter `{("noCross", True, "enabled"): 22, (null, False, "enabled"): 11, ("noCross", True, None): 1}`.
- Observation (Milestone 0): the venue metadata has no asset-class field, so "never admit index or commodity markets" cannot be enforced from venue data; the universe is an explicit coin list. Other xyz names seen: XYZ100, GOLD, SP500, VIX, EUR, JPY, CL, SILVER.
- Observation (Milestone 0): `l2Book` returns `{coin levels time}` with per-level `{px sz n}` and no last-trade time. `recentTrades` returns the last trades with `time` and both `users`, which is the live staleness source. The hourly candle carries `n` (trade count, e.g. 7671 for NVDA in one hour) for reconstructed snapshots.
- Observation (Milestone 0): `clearinghouseState` accepts `dex "xyz"` and returns `marginSummary`, `crossMarginSummary`, `withdrawable`, `assetPositions`, `time`. `userFillsByTime` is dex-agnostic: for an active xyz trader it returned 764 fills of which 333 had coins prefixed `xyz:` with fields `coin px sz side time startPosition dir closedPnl hash oid crossed fee tid feeToken twapId`; filter by coin prefix. `userFunding` likewise returns every coin (500-row page) with `delta {type coin usdc szi fundingRate}`.
- Observation (Milestone 0): no xyz dex exists on testnet (`perpDexs` there lists test, unit, felix, volmex and others, none xyz). Milestones 4 and 5 are accepted on mainnet at the smallest size above the 10 USDC minimum order value.
- Observation (Milestone 0, docs): the dead man's switch `scheduleCancel` cancels open orders only ("all open orders will be canceled"), minimum 5 seconds ahead, at most 10 triggers a day. No position-level timed close exists, so the Sunday backstop must be an external closer.
- Observation (Milestone 0, docs): "A master account can approve API wallets to sign on behalf of the master account or any of the sub-accounts." No restriction of an API wallet to one subaccount is documented; nonces are per signer. Agent expiry is set through the agent name (`valid_until`), capped at 180 days, and the docs recommend a separate API wallet per subaccount. Consequence: the backstop worker's key can trade the whole owner account; the worker's code is the only limit, so the close-only default stands and the full external runner is not selected.
- Observation (Milestone 0, trade.xyz docs): external pricing for the 24/5 stock perps runs "from Sunday 8:05 PM ET to Friday 8:00 PM ET", confirming the reviewer's 20:05 and placing a 20:00 to 20:10 exit on both sides of the handoff. Discovery bounds restrict the mark to within ±(1/max leverage) of a reference price; during internal sessions the reference starts at the last external price and re-anchors a configured number of times (NVDA ±10% with 1 reset, TSLA ±5% with 2 resets), after which the bound is a hard cap until external pricing resumes. The price-bound control uses this rule.
- Observation (Milestone 0): 25 December 2026 and 1 January 2027 are Fridays. The Friday 16:00 reference falls on a day New York is closed; the clock is kept and such runs are tagged. The holiday-closure page was not read.
- Observation (Milestone 0): the fills-with-dex question is moot since `userFillsByTime` returns all dexes; Saturday depth at 12:00 and 20:00 ET remains unmeasured.
- Observation (Milestone 1): the worked example's published shares (40/10/10/40) are rounded. Exact log-return targets are −39,813, −10,187, +9,811 and +40,189, so B and C sit 1.9% from the round figures; the test asserts the exact values to $0.05 and the published ones to 1% of gross.
- Observation (Milestone 1): a 10 basis point cap on a mid of 102 gives 102.102, six significant figures, which the venue rejects. `legal-limit-price` quantizes toward the mid (buy down, sell up) so the cap is never exceeded; the intent keeps `:raw-limit-px` beside `:limit-px`.
- Observation (Milestone 2): runtime effect contracts require every state path to hold keywords only (`keyword-path?`), so a sleeve id can never be a path segment. Sleeve, draft and error writes replace the whole map under a keyword path. The strategies action tests now assert emitted effects against the runtime contracts so the browser is not the first place such a path fails.
- Observation (Milestone 2): this worktree's `node_modules` held a stray `node_modules/node_modules` symlink into another worktree, so `@playwright/test` resolved a second `playwright` copy and every spec failed with "did not expect test.use() to be called here" and 0 tests found. Removing the symlink fixed it; it is environmental, not a code defect.
- Observation (Milestone 2): nexus placeholders interpolate only in vector form, `[:event.target/value]`; a bare keyword reaches the action as the keyword itself and fails the payload spec.
- Observation (Milestone 2): route loaders in `navigation.cljs` run only on in-app navigation. A direct page load reaches a section through `startup/route_refresh.cljs`, which needed its own `load-strategies-route` branch before a reload restored stored sleeves.
- Observation (Milestone 3): once a cycle's run reached a terminal state, the next tick built a fresh run for the same week under the same deterministic id, found its Friday reference missed, reconstructed it and overwrote the finished run in the projection and journal. `open-or-new-run` and `apply-read` now refuse to create a run whose id already exists; a late read for a finished cycle only releases the sleeve.
- Observation (Milestone 3): `reads.cljs` paces requests (4 in flight, 150 ms apart) but does not account the HL `/info` weight budget (1,200 per minute; `l2Book` costs 2, `metaAndAssetCtxs` and `candleSnapshot` 20). A whole-dex universe of 34 names at a step is about 90 weight; a user who widens the universe to a few hundred names or replays many weeks at once can still be rate limited. A weight-aware queue is Milestone 4 or 5 work.
- Observation (Milestone 3): the first replay over the last eight weekends shows one weekend (2026-W49) at +548 bps against a spread of roughly ±120 bps for the others. Recomputing that run's profit by hand from its journaled fills gives the same $138 on $3,486 gross, so it is not an arithmetic or data fault: the weekend's laggards were the crypto-linked names (MSTR, COIN, CRCL), the rule went long them, and they rallied 8 to 13 percent between the Saturday 11:00 and Sunday 20:00 candles. It is a reminder that the universe's crypto proxies move on weekends when the rest of it cannot.
- Observation (Milestone 3): replay runs shared the week's deterministic run id with the paper or live run, so a replay that included the current week would have overwritten it in the journal, and the finished-cycle guard would have blocked the real run. Replay ids now carry a `replay-` prefix.
- Observation (Milestone 1): `step-at` resets missed steps at Monday 00:00 zone time, so an unfinished Sunday exit is no longer reported as missed once the new week starts. The Milestone 3 watcher must check the previous cycle's run state itself, not only the schedule.
- Observation: the agent session can be passkey-protected locally (`src/hyperopen/platform/webauthn.cljs`, `agent_actions.cljs` `:local-protection-mode :passkey`), so after a reload the session may need the user to unlock it before a scheduled step can sign.

## Decision Log

- Decision (Milestone 3): the cycle is driven by a tick, not by one long timer. `strategies-tick` runs every 20 seconds, on `visibilitychange`, when the stored runs finish loading and whenever the development clock moves; it asks the pure state machine (`domain/cycle.cljs`) which step is due for each armed sleeve and emits one venue read or one journal commit per sleeve.
  Rationale: a timer armed for a step hours away dies with a suspended tab and cannot be exercised by stepping a fake clock; a tick re-derives everything from the clock and the journal, so reload, sleep and the dev-clock acceptance all take the same path.
  Date/Author: 2026-12-07.
- Decision (Milestone 3): the journal is written before the projection. A step's result goes to `strategies-journal` through a committed transaction and only the `run-committed` action publishes it to `[:strategies :runs]`; the sleeve is marked busy from the tick that started the step until the commit or its failure returns. Run ids are `run-<sleeve-id>-<cycle-id>`.
  Rationale: a reload or a second tab must converge on one run per sleeve per week and never repeat a step whose effects were already durable.
  Date/Author: 2026-12-07.
- Decision (Milestone 3): paper fills are the step's mid for the full intended size; the sleeve's assumed round-trip cost parameter is charged at reconciliation. Replay uses the hourly candle open at each step instant with the same machine and the same fill model.
  Rationale: paper mode exists to check the rule and the plumbing against the research note, whose returns are mid-to-mid net of an assumed cost; modelling book depth would invent precision the paper journal cannot verify. Live fills arrive in Milestone 4 from the venue.
  Date/Author: 2026-12-07.
- Decision (Milestone 3): a paper sleeve arms with capital alone; only a live sleeve needs an account address.
  Rationale: paper runs read public data, and the owner's acceptance runs without a wallet connected.
  Date/Author: 2026-12-07.
- Decision: build Strategies as a new top-level route module with its own bounded context under `src/hyperopen/strategies/`, laid out like `src/hyperopen/vol_range/` (contracts, domain, application, infrastructure, action groups).
  Rationale: the rule is cross-market and cycle-driven. The trade ticket is single-market, Vol Range is single-market with no clock, and the optimizer is a one-shot allocation whose boundary doc asks that it stay independent. Vol Range already solved committed intents, nonce coordination, an execution gate, a visibility-aware watcher and reload recovery, so copying its shape is the cheapest correct path.
  Date/Author: 2026-12-07, Claude with the user.
- Decision: the first release is paper mode with no signing. Placement arrives in a later release behind a gate that is off by default.
  Rationale: the research note asks for several paper weekends compared against an independent calculation before going live, and a build without a signable action cannot send by accident.
  Date/Author: 2026-12-07.
- Decision: the strategy runs from a dedicated account that holds nothing else in the universe, chosen in Settings. The preferred form is a subaccount; whether subaccounts can trade the xyz dex is Milestone 0 item 5, and a separate wallet is the fallback.
  Rationale: exit uses reduce-only closes and reconcile checks that the account is flat in the universe. Manual positions in those markets would be closed or would make reconcile fail.
  Date/Author: 2026-12-07.
- Decision: the Sunday exit needs a backstop outside the browser before mainnet placement. The preferred option is a scheduled Cloudflare Worker that only closes positions; an exchange-side position dead-man switch is used instead only if Milestone 0 confirms one exists.
  Rationale: a missed exit leaves positions open into Monday pre-market, which the research note treats as unacceptable, and the browser cannot guarantee it is open and unlocked at 20:00 ET.
  Date/Author: 2026-12-07.
- Decision: no rebalancing during the hold. In-hold actions are limited to the risk controls, and every trade a control causes is tagged so the run report attributes its effect.
  Rationale: the backtest held positions untouched; every in-hold action is an untested deviation and the spec says so on the Settings screen.
  Date/Author: 2026-12-07.
- Decision: strategies are data documents (EDN) interpreted by a generic runtime, not code. Universe, eligibility and targets are written in a closed expression language; everything else in the document is literal. The app ships documents in a catalog and users import, edit, duplicate and export their own, stored in IndexedDB. A code tier through SCI is a later, gated milestone.
  Rationale: the user wants strategies added without a deploy. Ten of the contract's keys were already data; making the remaining three an expression language gives user-defined strategies with no code evaluation (the release build's content-security policy forbids it), full validation and preview before any order, and replay over history. The runtime keeps order policy, risk limits, approval and flatten outside the document, so a wrong strategy is a bad basket inside bounds, not an unbounded agent. SCI is kept as the escape hatch so the expression language can stay small.
  Date/Author: 2026-12-07, after the user's request for dynamic user strategies.
- Decision: the shipped weekend strategy is itself a declarative document, not a privileged code path.
  Rationale: proves the expression language can express the first real strategy, and keeps one code path for shipped and user strategies.
  Date/Author: 2026-12-07.
- Decision: adopt the second reviewer's vocabulary (strategy, sleeve, run), its This weekend screen as the primary surface with the table switching from targets to target-versus-filled after entry, its run-completion rule (`flat` only after fresh exchange data shows no positions and no working orders), recording the oracle session of every fill, modelling isolated-margin markets from the first paper run, and explicit user approval of the basket before the first live entries.
  Rationale: each is a sharper statement of something the first draft left loose, and none changes the milestone order.
  Date/Author: 2026-12-07.
- Decision (Milestone 0 outcome): the Sunday backstop is a close-only external worker; the account is a subaccount (nothing in the docs or API prevents a subaccount trading a named dex, and a separate API wallet per subaccount is the venue's own recommendation); live acceptance runs on mainnet at minimum size; live staleness comes from `recentTrades` and reconstructed staleness from the hourly candle's trade count; the universe is an explicit coin list.
  Rationale: each follows directly from the Milestone 0 observations above.
  Date/Author: 2026-12-07.
- Decision: keep the top-level `/strategies` route rather than `/portfolio/strategies`, and keep the close-only Sunday backstop as the default executor design with the full external runner as the alternative that Milestone 0 item 6 selects.
  Rationale: the optimizer's boundary doc asks that its route family stay independent, and a worker that can only send reduce-only closes is a far smaller signing surface than one that can open baskets while an approved API wallet signs for every subaccount of the owner. If the key can be scoped to one account the runner becomes the better design and this decision is reversed.
  Date/Author: 2026-12-07.

## Outcomes & Retrospective

Not started. To be written at each milestone.

## Context and Orientation

HyperOpen is a ClojureScript single-page app built with shadow-cljs. The browser does everything: it reads market data from Hyperliquid's public info endpoint, signs orders locally with an agent key, and posts them to the exchange endpoint. There is no backend that trades.

A **route module** is a lazily loaded bundle for one top-level page. `shadow-cljs.edn` lists them under `:modules` (for example `:staking_route`), and `src/hyperopen/route_modules.cljs` maps a URL path to a module id, loads it, and resolves its exported view and optional runtime exports. The header nav in `src/hyperopen/views/header/nav.cljs` lists the top-level links.

The **runtime** is the app's action and effect system. Actions are pure functions from state and arguments to new state plus effects; effects are run by adapters that do I/O. Action groups are registered in `src/hyperopen/runtime/collaborators.cljs` (see the three `:vol-range*` groups) and effect adapters under `src/hyperopen/runtime/effect_adapters/`. Adding a new `:actions/*` or `:effects/*` id touches a fixed set of files, and the build fails with a drift error if any is missed: the action or effect implementation and its adapter; the wiring in `src/hyperopen/app/actions.cljs` and `src/hyperopen/app/effects.cljs`; the registration catalog `src/hyperopen/schema/runtime_registration/strategies.cljs` (new, with `action-binding-rows` and `effect-binding-rows`, and `effect-order-policy-required-action-ids` for any action that emits a heavy effect); the argument contracts in `src/hyperopen/schema/contracts/action_args.cljs` and `effect_args.cljs`; and the effect-order policy in `src/hyperopen/runtime/effect_order_contract.cljs`, whose keys must match the required-action ids exactly. The effect-order policy is also modelled in Lean: edit `spec/lean/Hyperopen/Formal/EffectOrderContract.lean`, run `bb tools/formal.clj sync --surface effect-order-contract` (needs Lean on PATH) to regenerate `test/hyperopen/formal/effect_order_contract_vectors.cljs`, and verify with `bb tools/formal.clj verify --surface effect-order-contract`. Namespace sizes are capped by `dev/namespace_size_exceptions.edn`; a new namespace over the default needs an entry.

Terms used below. An **IOC** (immediate-or-cancel) order fills whatever it can against the book at once and cancels the rest, so it never rests. **Reduce-only** marks an order that may only shrink an existing position, never open or flip one. A **nonce** is the strictly increasing timestamp Hyperliquid requires on every signed action; a reused or backward nonce is rejected. A **named dex** is a builder-deployed perp venue on Hyperliquid such as trade.xyz, whose coins are written `xyz:TICKER` and whose requests carry `dex "xyz"`. A **barrier read** is a set of venue reads taken together before a decision so the decision sees one consistent picture.

The **agent path** is how orders get signed. `src/hyperopen/api/trading/agent_actions.cljs` resolves the signing context, reserves a nonce through `src/hyperopen/api/trading/nonce_coordinator.cljs`, signs and posts. Nonces belong to the signer, so every subaccount signed by the same agent shares one sequence. A send whose nonce reservation reports `:coordination :degraded` must be refused by any caller that needs cross-tab guarantees; Vol Range does this and Strategies must too. `:vault-address` in the options targets a subaccount.

A **committed intent** is a journal record written to IndexedDB whose write transaction has completed before any nonce is reserved. `src/hyperopen/vol_range/infrastructure/journal.cljs` implements `commit!` with exactly that guarantee. Strategies uses the same boundary with its own stores.

The **execution gate** in `src/hyperopen/vol_range/infrastructure/execution_gate.cljs` is a build flag plus a localStorage opt-out that decides whether this browser may place orders. Cancel never depends on it.

The **watcher** in `src/hyperopen/vol_range/infrastructure/execution_watcher.cljs` is a timer that re-arms on `visibilitychange` and reconciles state after a reload. Strategies needs a cycle watcher of the same shape driven by a wall clock in US Eastern time.

Named-dex orders (markets on the xyz dex) are built in `src/hyperopen/order/effects.cljs`, which adds `:dex` to the request when the market has one. The optimizer's `src/hyperopen/portfolio/optimizer/application/execution.cljs` documents the pitfalls of IOC orders on thin named-dex books (mark-relative offsets unreliable, touch outside tolerance); read its docstrings before writing the executor.

Market data reads already exist in `src/hyperopen/api/endpoints/market.cljs`: `candleSnapshot`, `l2Book`, `fundingHistory`. `src/hyperopen/api/default.cljs` reads `metaAndAssetCtxs` for a named dex.

Time: the schedule is defined in US Eastern time, which follows daylight saving. Convert with `Intl.DateTimeFormat` using the `America/New_York` zone; do not hard-code an offset. GitHub Actions runs the test suite in UTC while the maintainer's machine is in New York, so a test that asserts a hard-coded local wall-clock string passes locally and fails on CI. Schedule functions must take the instant and compute the ET wall clock explicitly, and tests must reproduce under `TZ=UTC node out/test.js`.

Tests: `npm test` regenerates the runner (`tools/generate-test-runner.mjs` picks up every `*_test.cljs` under `test/`), compiles the `:test` build and runs `node out/test.js`. Vol Range tests run in a separate bundle (`npm run test:vol-range`) selected by an `:ns-regexp` in `shadow-cljs.edn`; Strategies tests stay in the main bundle unless they push it over its time budget, in which case add `hyperopen\.strategies\..*` to that regexp and a `test:strategies` script.

The dev server is `npm run dev` (also the `dev` entry in `.claude/launch.json`), serving `resources/public` on port 8080 from `:dev-http` in `shadow-cljs.edn`.

IndexedDB stores are declared in `src/hyperopen/platform/indexed_db.cljs` as named constants listed in `app-store-names`, and `app-db-version` (currently 9) must be bumped when a store is added, or the new store is never created.

The namespace boundary lint (`npm run lint:namespace-boundaries`) forbids domain namespaces from importing views. Keep `hyperopen.strategies.domain.*` free of view, platform and API imports; I/O lives under `infrastructure`.

## Plan of Work

Create `src/hyperopen/strategies/` with `contracts.cljs`, `domain/`, `application/`, `infrastructure/`, `actions.cljs`, `execution_actions.cljs` and `report_actions.cljs`, plus `src/hyperopen/views/strategies/` and `src/hyperopen/views/portfolio/strategies_report.cljs`. Register the module in `shadow-cljs.edn` as `:strategies_route` depending on `:main`, add `:strategies` to `module-name-by-id`, `exported-view-paths-by-module` and `route-module-id` in `src/hyperopen/route_modules.cljs`, add a `strategies-route?` recogniser in `src/hyperopen/strategies/actions.cljs` modelled on `staking-route?` in `src/hyperopen/staking/actions.cljs`, and add the nav entry. Register action groups and effect adapters the way Vol Range does, with schema entries. Keep every namespace under the size limit enforced by `npm run lint:namespace-sizes`.

Domain first, screens second, I/O third, placement last. Each milestone leaves `npm run gates` green.

## Concrete Steps

All commands run from the repository root. Before any gate in a fresh worktree run `npm run setup:worktree`.

### Milestone 0: verify venue facts

Scope: five questions the design depends on, answered with real responses and recorded in `Surprises & Discoveries`. Use the public info endpoint with curl from the scratchpad; no signing.

1. Does `clearinghouseState` with `dex "xyz"` return positions for a subaccount address? Does `userFillsByTime` and `userFunding` need or accept a dex argument for xyz fills? Record the exact response shapes.
2. Is there any exchange-side timed close for positions? Check the exchange endpoint action list for anything beyond `scheduledCancel` (which cancels orders, not positions). If none, the backstop is the Cloudflare Worker.
3. Read `metaAndAssetCtxs` for `dex "xyz"` and record which of the 34 markets exist, their `szDecimals`, `maxLeverage`, `onlyIsolated` and `growthMode`.
4. Read one `l2Book` for `xyz:NVDA` on a Saturday and record spread and depth within 10 basis points.
5. Confirm the subaccount can hold a balance and trade on the xyz dex (the Transfer dialog reaches a named dex only from that dex's Balances row, per the Vol Range plan). If subaccounts cannot trade xyz, the strategy must run from a separate main wallet instead, and the Decision Log and HO-SPEC-015 section 1.1 are updated.
6. Agent key scope. An agent approved with `approveAgent` signs for the owner and, through `:vault-address`, for every subaccount and vault of that owner; the nonce coordinator's docstring in `src/hyperopen/api/trading/nonce_coordinator.cljs` relies on exactly that. Record whether Hyperliquid offers any way to restrict an agent key to one subaccount, and what expiry the key has. If no restriction exists, the backstop worker's key can trade the whole owner account, and the worker's code must be the only control (reduce-only closes on xyz only, no other action type).
7. Whether a testnet deployment of the xyz dex exists. The app carries a testnet signature chain id in `src/hyperopen/wallet/agent_session.cljs`, but nothing in this survey shows the xyz markets on testnet. If none exists, Milestones 4 and 5 are accepted on mainnet at the smallest size above the minimum order value.
8. Staleness source. `l2Book` carries no last-trade time. Record whether `candleSnapshot` at `1h` gives a trade count (`n`) for the current hour, or whether the trades feed must be sampled, and settle which one the eligibility check reads.

Acceptance: the eight answers are in this plan with response excerpts, and the Decision Log records which backstop will be built and which account holds the strategy.

### Milestone 1: strategy document contract, expression language and generic domain with tests

Scope: the strategy document contract in `hyperopen.strategies.contracts`, the expression language and evaluator in `domain/expressions.cljs`, the validator in `domain/validate.cljs`, the registry, the generic domain namespaces `schedule`, `sizing`, `orders`, `risk` and `evaluation`, and `hyperopen.strategies.catalog.weekend-reversal` as the first document (EDN data, no functions), all pure, with tests under `test/hyperopen/strategies/`.

The contract (HO-SPEC-015 section 13.1) is a map with `:id`, `:name`, `:version`, `:origin`, `:description`, `:schedule`, `:universe`, `:eligibility`, `:targets`, `:order-policy`, `:risk-controls`, `:parameters`, `:expectation` and `:report-fields`, all data. Write a spec for it and a test that every catalog document validates. The expression language (section 13.2) has literals, parameter references, `[:snapshot step field]` and `[:market field]` references, arithmetic, comparison and boolean operators, `ln`, `abs`, `max`, `min`, `clamp`, the cross-sectional transforms `:demean`, `:rank`, `:zscore`, `:winsorize`, and the weighting modes `:proportional`, `:rank`, `:equal` with `:sign` and `:neutral?`. The evaluator takes a document, the per-market snapshot rows and the sleeve parameters, and returns target rows or per-market exclusions; division by zero and missing fields exclude the market rather than throwing. Test the grammar rejects unknown operators, references to undeclared steps, and out-of-bounds parameters with readable messages. Design rule to keep: the generic layer never names a strategy, and a document cannot perform I/O or name a venue endpoint.

`schedule`: given a strategy's declared steps and a UTC instant in milliseconds, return the zone wall clock, the current step, the next step and its instant, and whether a step was missed by more than its window, with the strategy's declared rule for that (reconstruct, skip run, resume). Test the weekend definition on a January and a July weekend so daylight saving is exercised, and on a long weekend to show the cycle still ends Sunday 20:00.

The weekend document's `:targets` is the score `(ln (/ [:snapshot :signal :mid] [:snapshot :reference :mid]))` with transform `:demean`, weighting `:proportional`, `:sign :fade`, `:neutral? true`. Evaluated on the worked example (own moves +2.0%, +0.5%, −0.5%, −2.0%, gross $100,000) it must yield short 40,000, short 10,000, long 10,000, long 40,000. Add a test that the targets sum to zero and absolute targets sum to gross for a random row set. Its `:eligibility` reads an `include-isolated?` parameter and both variants are tested.

`sizing` and `orders`: dollar target to contracts rounded down to `szDecimals`, minimum-notional drop, limit price at the slippage cap from the mid on the correct side, child split when the order exceeds the depth cap, imbalance trim, and reduce-only closes sized from the positions actually held, all parameterised by the strategy's `:order-policy`.

`risk`: loss limit, margin ceiling, net-exposure tolerance, price-bound detection, drawdown stop, each returning a verdict record with a reason and an attribution tag that follows any resulting order into the run record.

`evaluation`: from a vector of run records, per-run and cumulative net return, hit rate, realised cost against assumed, share attributable to risk interventions, and position of the equity curve against the strategy's `:expectation`. Test with hand-built run records.

Acceptance: `npm test` reports the new tests under `test/hyperopen/strategies/` passing, and `TZ=UTC node out/test.js` passes too. The optimizer's `test/hyperopen/portfolio/optimizer/domain/` tests are the style reference.

### Milestone 2: route, state and paper-mode screens (Release S0)

Scope: the page exists, shows the cycle countdown and settings, and renders the signal table from snapshots stored in state. No I/O yet beyond what Milestone 3 adds; use a fixture snapshot in dev.

Add the module and route wiring described in Plan of Work, with routes `/strategies`, `/strategies/:strategy-id` and `/strategies/:strategy-id/runs/:run-id`. Define state under `[:strategies]` in `contracts.cljs`: the registry's definitions, sleeves (account, strategy id, mode, armed, allocated capital, settings), and runs. Sleeve settings are rendered from the document's `:parameters`, so no screen code names a weekend parameter. Documents are stored in a new `strategies-documents` IndexedDB store alongside the journal store (both added in Milestone 3's version bump; until then the registry holds only the catalog). Build `views/strategies/home.cljs` (every strategy and its sleeves, add a sleeve), `current_run.cljs` (the This weekend screen: header with account, mode, armed state, long and short totals, projected margin, runner health, next step and countdown in zone and local time; table with excluded markets visible and a Trade deep-link per row) and `sleeve_settings.cljs` (parameters with their basis label, isolated-margin inclusion, arm and pause, flatten). The header shows the operating-model warning from HO-SPEC-015 section 7 whenever no backstop is configured. Place the nav entry like Optimize on desktop and in the secondary mobile menu (`:placements #{:desktop :mobile-secondary}` in `src/hyperopen/views/header/nav.cljs`).

Acceptance: after `npm run dev` (serves on port 8080), opening `http://localhost:8080/strategies` lists the weekend strategy; adding a paper sleeve and opening it shows the This weekend screen with a countdown in both ET and local time; settings persist across reload through the existing browser-storage boundary (`/hyperopen/docs/BROWSER_STORAGE.md`). The nav shows Strategies.

### Milestone 3: cycle watcher, reads and paper journal

Scope: the page takes real snapshots at the scheduled moments and journals what it would do.

`infrastructure/reads.cljs`: barrier reads of `metaAndAssetCtxs` for xyz, `l2Book` per universe coin, `clearinghouseState` for the subaccount on xyz. `application/snapshots.cljs` turns the books into a snapshot record (mid, best sizes, depth within 10 basis points, staleness from the last trade time). `infrastructure/watcher.cljs` arms a timer for the next step, re-arms on `visibilitychange`, and on start-up asks the cycle state machine whether a step was missed; a missed reference or signal snapshot is reconstructed from the `candleSnapshot` hourly open and marked reconstructed. `infrastructure/journal.cljs` commits snapshot, signal-table and intended-order records to a new `strategies-journal` store declared in `src/hyperopen/platform/indexed_db.cljs`, added to `app-store-names`, with `app-db-version` bumped from 9 to 10. In paper mode the entry step journals the order intents and the exit step journals the intended closes; nothing is signed. `application/replay.cljs` drives the same cycle state machine over `candleSnapshot` hourly opens for a chosen date range, storing runs with provenance `replay`.

Acceptance: with a dev clock override (an action that sets a fake now, dev-only), stepping the clock through a weekend produces journal records for both snapshots, the signal table and the intended orders, visible on the Cycle status and Signal table screens after reload. Closing the tab across the signal time and reopening shows the signal snapshot marked reconstructed. Replaying the weekend definition over the most recent eight weekends produces eight replay runs whose signal tables match an independent calculation from the research notebook for at least one weekend checked by hand.

### Milestone 4: executor and placement screens (Release S1, gated off)

Scope: real orders through the agent path, behind `hyperopen.strategies.execution` gate modelled on Vol Range's, off by default in every build until Milestone 5.

`infrastructure/executor.cljs` sends one IOC limit per order intent: commit the intent record, reserve a nonce, refuse on `:degraded`, sign with the sleeve's account as `:vault-address` when it is a subaccount, post, record the outcome and the oracle session the fill occurred in. A live sleeve's entry waits for the user's explicit approval of the basket shown on This weekend; the exit is automatic. Entry and exit use the child-order schedule from the domain layer across the window; unfilled remainder is cancelled at window end; the imbalance trim runs after entry; the exit widens the cap in steps and sizes each close from the position actually remaining. The run state moves `exit-submitted` to `flat` only when a fresh read shows no positions in the universe and no working orders for the account; a residual stays visible and raises an alert. The in-hold risk controls run on each clearinghouse update and tag any order they cause. Flatten (the kill switch) cancels all open orders for the account on xyz and closes all positions reduce-only, and never depends on the gate.

Screen: `run_detail.cljs`, the finished run's report decomposing paper basket against actual result into missed size, fill prices, fees, funding and risk interventions, with per-order execution quality.

Acceptance: on the venue chosen in Milestone 0 item 7 (testnet if the xyz dex exists there, otherwise mainnet at minimum size) with the gate on, a forced entry (dev action) asks for approval, places the orders, This weekend shows target against filled, and a forced exit reaches `flat` with Run detail showing slippage, fees and oracle session per order. `npm run gates` passes. A unit test proves a degraded nonce reservation refuses the send.

### Milestone 5: Sunday backstop and go-live gating

Scope: the chosen backstop from Milestone 0. The expected path is a separate Cloudflare Worker project with a cron trigger, since Pages Functions (the `functions/` directory this repo deploys) do not run on a schedule. At Sunday 20:05 ET it reads `clearinghouseState` for the strategy account on xyz and sends reduce-only IOC closes for any position in the universe, signed with its own agent key. Milestone 0 item 6 decides how narrowly that key can be scoped; if the venue offers no restriction, the worker's code is the only limit, so it must contain no action type other than reduce-only order placement on xyz and its key must be revocable from the API Wallets page. It never opens positions. Its runs are visible on the Cycle status screen through a small status read. If an exchange-side dead-man switch exists instead, arm it at entry and show its expiry.

Acceptance: with the browser closed at Sunday 20:00 ET on the venue chosen in Milestone 0, the account is flat by 20:10 and the Cycle status screen, when reopened, shows the backstop closed the positions.

### Milestone 6: Portfolio Strategies tab and evaluation (Release S2)

Scope: `views/portfolio/strategies_tab.cljs` as a tab beside Vol Range in `src/hyperopen/views/portfolio/account_tabs.cljs`, reading the journal through `domain/evaluation`. Strategy import, editor and export per HO-SPEC-015 section 13.3: `views/strategies/editor.cljs` renders the document as a form from the contract with inline validation errors and a target preview on the most recent stored snapshots; import reads a file the user picks and shows the whole document before saving; export writes the versioned document; a live sleeve on an imported or edited document requires one completed paper run of that version. Three evaluation views per HO-SPEC-015 section 12: Sleeve report (per run gross return, costs, funding, net return, realised cost against assumed, share from risk interventions, equity curve against the strategy's `:expectation`), Compare (every sleeve, paper, live and replay, on the same axes including the paper-live gap), and Review rule (the user's pause rule per strategy and distance to it). Export as CSV like Vol Range's report export. Nothing in this milestone names the weekend strategy.

Acceptance: after two journaled weekends and one replay the tab shows the sleeve report with two rows and the curve, Compare lists the paper sleeve and the replay sleeve on the same axes, and `npm run gates` passes. Exporting the shipped weekend document, changing its slippage cap in a text editor, importing it back and giving it a paper sleeve produces a new document version that validates, previews targets identical to the shipped one on the same snapshots, and appears on Strategies home as imported.

### Milestone 7 (conditional): code-tier strategies

Scope: only if a real strategy cannot be expressed in the language of section 13.2. Add SCI (the Small Clojure Interpreter) in a lazily loaded shadow module, expose to it exactly the snapshot and market data a declarative document receives and nothing else, run a document's `:universe`, `:eligibility` or `:targets` functions through it with a time budget, and gate the tier separately from declarative placement. Before scheduling it, measure SCI's compressed bundle size against the budget in `tools/release-assets/check_bundle_budget.mjs` and confirm it runs under the release build's content-security policy.

Acceptance: a code document reproducing the weekend rule produces the same targets as the shipped declarative document on the same snapshots, and a code document that attempts I/O fails validation with a readable error.

## Validation and Acceptance

Every milestone: `npm run gates` (check, test, websocket). Milestone 2 onward: the smallest Playwright spec that opens `/strategies/weekend-reversal` and asserts the countdown and Settings render, then broaden. Browser QA follows `/hyperopen/docs/BROWSER_TESTING.md`. Before Release S1 is enabled on mainnet, the owner runs paper mode for at least four weekends and compares the signal table with an independent calculation from the research notebook; the comparison and any discrepancy go in `Surprises & Discoveries`.

## Idempotence and Recovery

All journal writes are keyed by weekend and step, so re-running a step overwrites its own record and never duplicates intents. Reload recovery reads the journal first, then the venue, and treats any intent with an unknown outcome as unresolved until the venue's open orders and fills are read. The kill switch is safe to press at any time.

## Artifacts and Notes

To be filled with response excerpts from Milestone 0 and gate transcripts from each milestone.

## Interfaces and Dependencies

In `src/hyperopen/strategies/domain/expressions.cljs` define `evaluate-targets`, taking a strategy document, a vector of snapshot rows `{:coin string :market map :snapshots {step-name {:mid number ...}}}`, `equity` and the sleeve parameters, returning rows with `:score`, `:transformed`, `:share` and `:target-usd` or `:excluded` with a reason. In `src/hyperopen/strategies/domain/validate.cljs` define `validate-document`, taking a document and returning nil or a vector of `{:path :message}` errors. In `src/hyperopen/strategies/domain/schedule.cljs` define `step-at`, taking `now-ms` and the settings map, returning `{:step keyword :next-step keyword :next-at-ms number :et-wall-clock string}`. In `src/hyperopen/strategies/domain/orders.cljs` define `intents`, taking target rows, entry mids, `szDecimals`, depth and the execution settings, returning order intents `{:coin :side :size :limit-px :reduce-only? :child-index}`. In `src/hyperopen/strategies/infrastructure/executor.cljs` define `send-intent!`, taking the store, the strategy account address and one intent, which commits the intent record through the journal, reserves a nonce, refuses on `:degraded`, and calls `submit-order!` in `src/hyperopen/api/trading/agent_actions.cljs` with `:vault-address` set to the strategy account when it is a subaccount. No library is added; Intl date formatting, the existing IndexedDB boundary and the existing agent path are the only dependencies.

## Remaining risks

- The browser must be open and the agent session unlocked at the scheduled moments until the backstop exists; a passkey-protected session may need the user to unlock after a reload.
- The xyz dex price bounds and Sunday oracle hand-over rules are unverified; a market pinned at its bound may not be closable at a fair price.
- Thin weekend books may not absorb the intended size; realised cost may exceed the 4 basis point assumption. The History tab exists to make this visible.
- The research sample is 55 weekends and the effect rests on the most recent seven months. This plan builds the tool; it does not validate the strategy.
- A reviewer reports the oracle handoff at Sunday 20:05 ET, inside the exit window, and 23 of the 34 markets as isolated-only. Both are unverified until Milestone 0; if true, the exit may fill under two pricing regimes and the isolated setting changes every signal.

## Revision notes

- 2026-12-07: first draft after the placement survey. Revised the same day after review to embed the action/effect contract surface and the timezone rule instead of pointing at private notes, to make the subaccount choice and the testnet acceptance conditional on Milestone 0, to add the agent key scope and staleness-source questions to Milestone 0, to name the IndexedDB version bump, and to add the Artifacts and Interfaces sections the template requires.
- 2026-12-07 (later): merged the second reviewer's design note. Adopted its strategy/sleeve/run vocabulary, This weekend as the primary screen, the run-completion rule, fill oracle-session tagging, isolated-margin modelling from the first paper run and explicit approval before live entry. Added the strategy definition contract, the registry and a catalog namespace so the runtime is generic, a replay mode over historical candles, and the cross-strategy evaluation views. Kept the top-level route and the close-only backstop default, with the full external runner conditional on Milestone 0's key-scoping answer; the Decision Log records why.
- 2026-12-07 (later still): made the contract declarative-first at the user's request for user-added strategies without a deploy. Strategies are EDN documents with a closed expression language for universe, eligibility and targets; the shipped weekend strategy is such a document; import, editor and export join Milestone 6; a conditional Milestone 7 adds a code tier through SCI. The Decision Log records the trust bounds that make user documents acceptable.
