# High-severity audit batch 1: actions signed against the wrong asset or token

Durable context: direct maintainer request on 2026-12-08 to work through the 43 high-severity findings from the 2026-12-07 money-path invariant audit, in the batch order agreed in that session. This is batch 1. The critical fixes are in `docs/exec-plans/completed/2026-12-07-invariant-audit-critical-fixes.md`.

## Purpose

Three findings let a signed action name the wrong instrument. If a perp is missing from the market catalog while a spot pair shares its base token, a position's close, margin and TP/SL actions are signed against the spot asset. The close then sells the user's spot balance without reduce-only, and the perp stays open. Send and Hyperunit withdrawals sign a bare token symbol instead of the `NAME:0x<hash>` wire id Hyperliquid requires. For MON and PUMP the bare symbol names an unrelated spot token rather than the Unit token.

## Scope and acceptance criteria

- [x] position-history-3 and position-history-12: the close, margin and TP/SL flows for a perp position resolve only perp markets. With no perp in the catalog they refuse to submit (`asset_selector/markets.cljs` `resolve-perp-market-by-coin`, used by `position_reduce`, `position_margin`, `position_tpsl_application`).
- [x] funding-transfers-6: Send signs the wire token id resolved from spot metadata and refuses while it cannot be resolved. Hyperunit withdrawals sign the Unit spot token's wire id (`UBTC:0x…` for Bitcoin) and refuse while it cannot be resolved (`funding/domain/preview.cljs`).
- [x] funding-transfers-7 (medium, same root cause): the withdrawable balance for a Hyperunit asset is read from its Unit spot coin, so Bitcoin is no longer reported as having no balance (`funding/domain/assets.cljs` `:spot-coin`, `availability.cljs`).

## Validation

- `npm run gates` passes.
- Regression tests in `position_reduce_test`, `position_margin_test`, `position_tpsl_test`, `asset_selector/markets_test` and `funding/domain/policy_preview_test`. Each new test fails with the batch's source changes reversed and passes with them applied.
- No Playwright changes: all changes are in pure cores and previews.

## Decision Log

- 2026-12-08: the Unit spot coin for each Hyperunit asset is a static `:spot-coin` on the asset catalog, taken from the public mainnet `spotMeta` on 2026-12-08: BTC UBTC, ETH UETH, SOL USOL, 2Z UDZ, BONK UBONK, ENA UENA, FARTCOIN UFART, MON UMON, PUMP UPUMP, SPX UUUSPX, XPL UXPL. `spotMeta` does not mark which tokens are Unit-bridged, so it can't be derived at runtime. The wire id itself is still resolved from live `spotMeta`, so a wrong name fails closed instead of signing.
- 2026-12-08: when spot metadata has not loaded, Send and Hyperunit withdraw show "Token data for X is still loading" instead of signing. USDC keeps its fixed mainnet fallback from `spot-tokens/usdc-wire-token-id`.

## Progress

- [x] Perp-only market resolution for position actions.
- [x] Wire token ids for Send and Hyperunit withdraw.
- [x] Regression tests, with a red check against the old source.
- [x] `npm run gates` passes.

## Surprises & Discoveries

- Send of USDC from the balances row also signed the bare `USDC` symbol, which `spot_tokens.cljs` records as rejected live on 2026-06-03. It now signs the mainnet USDC wire id.
- Hyperunit withdrawals for Bitcoin and every other Unit asset were blocked as having no withdrawable balance, because the balance row is named `UBTC` and the catalog looked up `BTC`. So the bare-symbol signing was only reachable for MON and PUMP, where an unrelated spot token shares the bare name.

## Outcomes & Retrospective

All three batch-1 findings, plus funding-transfers-7, are fixed with regression tests. The Unit coin table is mainnet-only; on testnet, names that don't match fail closed with the loading message.
