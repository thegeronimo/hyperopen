---
owner: architecture
status: canonical
last_reviewed: 2026-12-07
review_cycle_days: 90
source_of_truth: true
---

# Hyperopen Architecture

## Boundaries
- Dependency direction is domain -> application -> infrastructure. Translate external payloads in ACL adapters before they reach domain code.
- Domain logic stays pure and deterministic, with no hidden mutable state such as memo atoms.
- Each invariant has one owner, a reducer or a domain policy. UI and infrastructure call it instead of re-implementing it.
- No business rules in effect interpreters, transport handlers, or UI callbacks.
- Production code calls public vars only. Keep new functions under about 80 lines.
- Startup/bootstrap steps and effect handlers must be idempotent and safe to re-run.
- Architecture-affecting changes get an ADR in `docs/architecture-decision-records/`.
- Optimizer boundary rules: [BOUNDARY.md](src/hyperopen/portfolio/optimizer/BOUNDARY.md). Its routes live under `/portfolio/optimize`; `/portfolio/optimizer` is not a route.

## Runtime
- Account-surface stream coverage and REST fallback belong to `account/surface_policy` + `surface_service`; startup, websocket and order paths delegate to them.
- Loaders that fetch spot metadata project it into `[:spot :meta]`; a market-loader shape change updates every projecting caller.
- Lossless flows (account, order, funding) stay ordered and bounded. Use sliding or dropping buffers only where loss is intended, define overflow behavior, and add no synchronous path that bypasses the channel model.
- New interaction-critical actions (selectors, modals, dropdowns) must be added to `runtime/effect_order_contract.cljs` policies.
- New websocket event: add RuntimeMsg/RuntimeEffect in `domain/model.cljs` -> pure branch in `runtime_reducer` -> interpreter in `runtime_effects` -> reducer + engine/interpreter tests.
- Websocket runtime changes keep tests for reducer determinism, single-writer ownership, FIFO/replay under reconnect, burst coalescing, and lossless account/order ordering.
- Slow topic handlers run behind their own channels; never block the mailbox or effects loop.
- Open runtime defects awaiting issues: `docs/async_audit.md`.
- Do not adopt core.async Flow in the browser runtime; revisit only when a published core.async ships CLJS Flow support.

## Security
- Signing serialization is consensus-critical: any wire-format change needs known-vector parity tests in `test/hyperopen/utils/hl_signing_test.cljs`, and signing-critical integers (oid, nonces, asset indexes, sizes) never pass through lossy floats.
- Never log raw private keys or secret material; log hashes, action types and derived signer metadata only.
- Signing/exchange changes: verify against at least one reference SDK, two when ambiguous ([nktkas/hyperliquid](https://github.com/nktkas/hyperliquid), [nomeida/hyperliquid](https://github.com/nomeida/hyperliquid), [hyperliquid-python-sdk](https://github.com/hyperliquid-dex/hyperliquid-python-sdk)); document divergence with regression tests.

## Browser Storage
- Default: unless it is obviously a tiny synchronous preference, persist to IndexedDB via `platform/indexed_db.cljs`.
- localStorage only for tiny fixed-size preferences needed synchronously at startup; anything that grows per asset/row/timeframe or writes on hot paths goes to IndexedDB. sessionStorage only when session-only lifetime is explicit product behavior.
- IndexedDB loads asynchronously: the surface renders a deterministic default until the stored value arrives.
- No browser storage choice protects secrets from XSS.
- Storage migrations: new backend read first, old backend as temporary fallback; track the fallback removal in an Issue or ExecPlan.
