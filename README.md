<h1 align="center">Hyperopen</h1>

<p align="center">
  The open-source feature-complete <a href="https://hyperliquid.xyz">Hyperliquid</a> trading client
</p>

<p align="center">
  <a href="https://github.com/thegeronimo/hyperopen/actions/workflows/tests.yml">
    <img src=".github/badges/tests-status.svg" alt="Tests Status" />
  </a>
  <a href="https://github.com/thegeronimo/hyperopen/actions/workflows/tests.yml">
    <img src=".github/badges/coverage.svg" alt="Coverage" />
  </a>
  <a href="https://github.com/thegeronimo/hyperopen/actions/workflows/tests.yml">
    <img src=".github/badges/tests-total.svg" alt="Tests Total" />
  </a>
  <a href="https://github.com/thegeronimo/hyperopen/actions/workflows/tests.yml">
    <img src=".github/badges/assertions-total.svg" alt="Assertions Total" />
  </a>
  <a href="https://t.me/hyperopen">
    <img src="https://img.shields.io/badge/Telegram-%40HyperOpen-26A5E4?style=for-the-badge&logo=telegram&logoColor=white" alt="Join HyperOpen on Telegram" />
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-AGPL_v3-blue.svg?style=for-the-badge" alt="License: AGPL v3" />
  </a>
</p>
<p align="center">
  <img src="docs/images/screenshot-trade.png" alt="Hyperopen trading interface" width="100%" />
</p>

<p align="center">
  <em>Trade with full charting, orderbook, and order management in one view.</em>
</p>

<p align="center">
  <img src="docs/images/portfolio-tearsheet.png" alt="Portfolio performance tearsheet" width="100%" />
</p>

<p align="center">
  <em>Generate performance tearsheets for portfolios and vaults. Benchmark against assets like BTC, HYPE, or HyperLiquidity Provider (HLP) with CAGR, Sharpe, drawdown, and more.</em>
</p>

---

## Table of Contents

- [Features](#features)
- [Quick Start](#quick-start)
- [Why Hyperopen](#why-hyperopen)
- [Current Focus](#current-focus)
- [Project Status](#project-status)
- [Architecture Overview](#architecture-overview)
- [Validation](#validation)
- [Contributing](#contributing)
- [License](#license)

---

## Features

Hyperopen covers the full Hyperliquid app, then adds analytics, decision aids, and portfolio tooling that the official interface does not have.

### Beyond the official app

**Portfolio Optimizer** (`/portfolio/optimize`)
- Build a target allocation from your holdings or any universe of perps, spot, HIP-3 assets, and vaults
- Objectives: minimum risk, maximum Sharpe, Equal Risk, and risk-weighted sizing, plus "Use my views" (Black-Litterman) for your own return expectations
- Efficient frontier chart with current and target markers, and a drag pad for net/gross exposure constraints
- Proxy history for assets with short track records, with a readiness panel that flags thin data
- Results with risk contribution, correlation, diversification, leverage impact, and guided fixes for infeasible setups
- Hypothetical tear sheet for the optimized allocation, and saved scenarios you can reopen by URL
- Execution tab that places the rebalance as Market, Limit, Passive maker, or TWAP orders with up-front cost estimates
- "Fund this allocation" to spread deposits across vaults, and realized-vs-predicted tracking afterwards
- JSON import and export of universes, history assumptions, and return views, so agents and scripts can drive it

**Portfolio analytics**
- Monte Carlo forecast that resamples realized returns into a P5–P95 band, median path, and bust probability, for portfolios and vaults
- Vault attribution: money-weighted and time-weighted returns, value vs. net deposits, and closed vault positions
- "Where your funds are" breakdown across perps margin, HyperCore Spot, and HyperEVM
- Custom date ranges by dragging on the chart, and low-confidence labels on metrics built from thin data
- Read-only trader view of any wallet at `/portfolio/trader/<address>`
- Fee tier and volume history popovers

**Vaults**
- Vault screener with metric criteria, minimum history, and near-miss results
- Saved vault list views that stay fixed or refresh their members
- "Optimize these vaults" hands a selection straight to the optimizer

**Trading decision aids**
- Orderbook hover readout: levels swept, average fill, and slippage for a market order up to that price; click a level to set your limit price
- Book impact card on the order form for market orders
- Funding tooltip with a 30-day history chart, 30-day average, and 24h, 30d, and APY projections for your position
- Your fills as buy/sell markers on the chart, position and open-order lines with inline cancel, and a draggable liquidation line that adjusts margin
- Isolated-margin collateral recommendations in Conservative, Balanced, or Capital-efficient modes, with batch and optional automatic top-ups
- Vol Range: volatility-based order ladders with a management dock and a P&L report (preview release)

**Funding comparison** (`/funding-comparison`)
- Hyperliquid funding side by side with Binance and Bybit, including arbitrage spreads and open interest

**Safety and control**
- Optional passkey lock on your trading session
- Open-order safety (a dead-man switch) with Strict, 4h, and Off settings
- Confirmation prompts for open orders, closes, and market orders; fill alerts and sound on fill
- Connection diagnostics drawer with rate-limit notices, and freshness labels on live data

**Sharing and personalization**
- Spectate any address, keep a saved watchlist, import and export it as JSON, and share spectate links
- PnL share cards with templates and toggles for what to reveal
- Themes: Hyperliquid, Institutional, and HyperDegen

### Full Hyperliquid coverage

| Area | What's included |
|---|---|
| Order entry | Market, Limit, Stop and Take (market or limit), Scale, and TWAP with randomized slices and price guards; Reduce Only, Post Only, TP/SL, and TIF |
| Markets | Perps, spot, HIP-3 markets, TradFi categories, and outcome (prediction) markets with a Yes/No ticket and answers chart |
| Chart | 11 chart types, an indicator catalog, and keyboard zoom and pan |
| Account | Balances, positions, outcomes, open orders, TWAP, trade, funding, and order history; reduce, TP/SL, and margin modals; account activity by category |
| Funding | Deposits and withdrawals for BTC, ETH, SOL, USDC, and more via HyperUnit and Bridge2; Perps↔Spot and HyperEVM↔HyperCore transfers; spot sends; live transfer tracking |
| Earn | Supply, withdraw, borrow, and repay with health and liquidation readouts, plus realized vs. current APY |
| Staking | Validator picker, stake and unstake, unstaking queue, and reward history |
| Accounts | Sub-accounts with transfers, API wallets, referrals, and the leaderboard |

---

## Quick Start

### Prerequisites

- [Node.js and npm](https://nodejs.org/)
- [Java 11+](https://adoptium.net/)
- [Clojure CLI](https://clojure.org/guides/install_clojure)

### Install and run

```bash
npm ci && clojure -P
npm run dev
```

Open [http://localhost:8080](http://localhost:8080) in your browser.

<details>
<summary>More dev commands</summary>

```bash
# Main app plus UI workbench
npm run dev:portfolio

# Same-origin HyperUnit proxy for funding flows
npm run dev:proxy    # opens at http://localhost:8081
```

**Production build:**

```bash
npm run build
```

The release-ready static artifact is generated at `out/release-public`. Smoke-test locally with:

```bash
npm run test:playwright:seo
```

This command builds `out/release-public`, serves it through the repo's Pages-style static server, and runs the release-only SEO smoke suite. That keeps `/robots.txt`, `/sitemap.xml`, route directories like `/trade`, and the generated Cloudflare Pages `_headers` policy on the same path the release artifact is meant to use. The suite also boots `/trade` in a browser to confirm that the static route shell paints before `main.js` runs, and that the app still loads when the tab starts hidden.

Release HTML never carries a parser-inserted `main.js` tag. Release builds split the startup code into a chain of modules: `boot_lib`, `boot_infra`, `boot_streams`, `boot_runtime`, `boot_views`, then `main`. The chain is defined under the `:app` build's `:release` key in `shadow-cljs.edn`; dev builds keep a single `main`. The head preloads every chain module (`data-hyperopen-perf="main-preload"`). The body ends with two deferred scripts: `/js/release-route-metadata.js`, then a content-hashed `/js/boot.<HASH>.js` whose `data-hyperopen-main-src` attribute lists the chain in dependency order, `main` last. The boot loader waits until the browser reports the first contentful paint, using a `largest-contentful-paint` or `paint` PerformanceObserver entry, or one animation frame where neither is supported. Only then does it append the chain's scripts, in order. It appends at once if the document is hidden, and after 500ms if no paint is reported. The source and the tag contract live in `tools/release-assets/main_script_boot_loader.mjs`.

For the bridge-based interactive browser smoke suite, use:

```bash
npm run test:playwright:smoke
```

`npm run build` now also writes `out/release-public/_headers` with the repo-owned security and cache policy for the static deployment. Before launch, verify the deployed environment still serves that contract:

```bash
HYPEROPEN_VERIFY_ORIGIN="https://staging.hyperopen.example" npm run verify:deployment-headers
```

This command fails closed if the deployed origin is missing the expected CSP, anti-framing, or cache headers. If Hyperopen later adopts Pages Functions or an advanced-mode `_worker.js`, keep the same contract but move the header attachment into that Worker response path because Cloudflare does not apply `_headers` to Pages Function responses.

</details>

---

## Why Hyperopen

Hyperopen is a community-driven trading interface built around a simple idea: **traders should have control over the software they trade through.**

| | |
|---|---|
| **Inspectable and forkable** | Open-source frontend meant to be studied, modified, and improved by the community |
| **Deterministic by default** | Websocket flows, state transitions, and trading-critical logic live in testable code paths |
| **Explicit execution** | Signing, funding, and order flows are treated as safety-critical surfaces |
| **Practical workflows** | Trade, portfolio, funding, vault, and realtime market views in one codebase |
| **Developed in the open** | Architecture, reliability rules, and product intent are documented in the repository |

---

## Current Focus

- Trade surfaces with charting, order entry, and orderbook workflows
- Portfolio and account views
- Funding and wallet-related flows
- Websocket/runtime reliability and parity testing
- Open architecture with contributor-facing documentation

---

## Project Status

Hyperopen is **under active development**. APIs, UX details, and internal boundaries are still evolving, but the project already enforces strict validation gates for reliability and signing-sensitive changes.

Start here to understand the project:

| Document | What it covers |
|---|---|
| [Architecture Map](ARCHITECTURE.md) | Layering, boundaries, and governance |
| [Security and Signing Safety](docs/SECURITY.md) | Crypto signing rules and credential handling |
| [Reliability Invariants](docs/RELIABILITY.md) | Runtime guarantees and validation gates |
| [Product Specs](docs/product-specs/index.md) | Roadmap and feature specifications |

---

## Architecture Overview

Hyperopen is built with **ClojureScript**, **Replicant** (data-driven rendering), and **Nexus** (action/effect dispatch). The core design principle: most product logic works on plain maps, vectors, and keywords, then hands off side effects to named boundary namespaces.

**Key architectural choices:**

- **Data-oriented state** — Actions return effect descriptors instead of mutating UI objects directly
- **Explicit state flow** — Reducers own transitions, effect interpreters own I/O, tests drive each separately
- **Boundaries at the edge** — Browser APIs, sockets, timers, and storage are pushed to dedicated infrastructure namespaces
- **Projections and view models** — UI consumes derived data, not raw exchange payloads
- **WebSocket runtime** — Realtime handling is a structured runtime with explicit stages, not a single `onmessage` callback

<details>
<summary>Why ClojureScript?</summary>

ClojureScript reinforces the architectural habits this codebase depends on. Product logic is written as functions over plain values — when a function takes a state map, it returns a new value or a vector of effects. Mutation points (`swap!`, browser APIs, sockets) are explicit and confined to boundary namespaces.

This matters for both humans and LLM-assisted development: reasoning stays local, it's easy to tell whether a function transforms data or performs I/O, and targeted edits are safer because mutation points are named and limited. The language also offers long-term stability — most product logic lives in reducers and projections rather than framework-heavy object lifecycles.

</details>

<details>
<summary>Detailed architecture and code walkthrough</summary>

The wiring is visible in:

- [`src/hyperopen/app/bootstrap.cljs`](src/hyperopen/app/bootstrap.cljs) — connects Replicant rendering to Nexus dispatch
- [`src/hyperopen/runtime/wiring.cljs`](src/hyperopen/runtime/wiring.cljs) — registers actions, effects, and runtime watchers
- Feature namespaces like [`src/hyperopen/chart/actions.cljs`](src/hyperopen/chart/actions.cljs) — domain-specific action handlers

**Data-oriented actions** return effect descriptors:

```clj
(defn select-chart-type
  [state chart-type]
  [(chart-dropdown-projection-effect nil [[[:chart-options :selected-chart-type] chart-type]])
   [:effects/local-storage-set "chart-type" (name chart-type)]])
```

**The WebSocket runtime** treats realtime handling as a structured system:

- [`websocket/client.cljs`](src/hyperopen/websocket/client.cljs) — assembles transport, scheduler, clock, router, and config
- [`websocket/application/runtime.cljs`](src/hyperopen/websocket/application/runtime.cljs) — `core.async` channels and topic routing
- [`websocket/application/runtime_reducer.cljs`](src/hyperopen/websocket/application/runtime_reducer.cljs) — state transitions and emitted effects
- [`websocket/infrastructure/runtime_effects.cljs`](src/hyperopen/websocket/infrastructure/runtime_effects.cljs) — transport, timer, and projection side effects

Market topics get sliding buffers while lossless topics (orders, fills) get regular buffers — high-frequency market traffic is smoothed without dropping account data.

**Boundaries** are pushed to the edge: raw provider payloads are normalized once in [`websocket/acl/hyperliquid.cljs`](src/hyperopen/websocket/acl/hyperliquid.cljs), and mutable browser objects stay out of core reducer state.

For the full architecture, see [ARCHITECTURE.md](ARCHITECTURE.md).

</details>

---

## Validation

| Command | What it does |
|---|---|
| `npm run check` | Lint and compile gates for app, worker, docs, and test builds |
| `npm test` | Compile and run the main Node test suite |
| `npm run test:websocket` | Websocket-focused test suite |
| `npm run test:ci` | Full local CI gate (`check` + `test`) |
| `npm run test:watch` | Watch mode for iterating on tests |
| `npm run lint:delimiters -- --changed` | Fast reader-level syntax preflight on changed files |

---

## Contributing

Contributions are welcome. Start with:

- [Architecture Map](ARCHITECTURE.md) — understand the layering and boundaries
- [Frontend Policy](docs/FRONTEND.md) — conventions and code style
- [Quality Scorecard](docs/QUALITY_SCORE.md) — what "good" looks like here
- [Planning and Execution](docs/PLANS.md) — how work is planned
- [Work Tracking](docs/WORK_TRACKING.md) — contributor workflow with `bd` (beads)

The repository uses beads (`bd`) for local issue tracking. Run `bd ready --json` to see unblocked work.

<details>
<summary>Guidelines when changing code</summary>

- Keep pure decision logic in action, reducer, domain, projection, or view-model namespaces. Keep browser APIs, sockets, timers, storage, and fetches in effect or infrastructure namespaces.
- Normalize external payloads once at the boundary or projection helper. Do not let multiple views invent their own parsing rules.
- Prefer explicit effects and derived values over ad hoc mutation of shared state.
- Do not put live websocket, DOM, or timer objects into core app state when a sidecar or interpreter boundary already exists.
- Add or update the focused test nearest the seam you touched before reaching for broader fixes.

</details>

---

## Design Direction

Hyperopen increases user agency in concrete ways:

- **Interface control** — open code, clear architecture, room for community modification
- **Data comprehension** — deterministic computation and explicit runtime truth
- **Execution control** — no hidden trading-critical behavior behind opaque UI flows
- **Community accountability** — roadmap, plans, and quality standards live in the repo

Future work may extend this into user-controlled analytics copilots and automation, but that is not a shipped feature today.

---

## License

[GNU AGPL v3](LICENSE)
