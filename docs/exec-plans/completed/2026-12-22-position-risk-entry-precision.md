# Restore position risk for rounded entries and older trades

## Purpose and scope

Recover the trade chart when the individual fills form a continuous chain and the weighted entry agrees at market precision. Distinguish observed excursions from full trade metrics on older positions. Preserve the existing 15-minute recovery limit, on-demand requests, account isolation and execution controls.

## Context References

Direct user request on 22 December 2026 for the missing ETH position chart and MFE. See the [initial position analytics plan](2026-12-20-position-risk-volatility.md), [on-demand loading](2026-12-21-on-demand-position-risk.md) and the [exchange precision rules](https://hyperliquid.gitbook.io/hyperliquid-docs/for-developers/api/tick-and-lot-size).

## Progress

- [x] Reproduce the blank detail in read-only Spectate and trace the fill and pricing paths.
- [x] Use market metadata when validating weighted entries and preserve strict fill continuity.
- [x] Expose the available history and identify partial measurements in the book and panel.
- [x] Verify the specific ETH position, synthetic cases, browser checks and repository gates.

## Decision Log

Retain execution precision in P&L arithmetic. Only allow a sub-unit entry difference when the instrument has known precision and the replay includes an addition. Keep incomplete lifetime measurements unavailable. Compute separate metrics over the observed history, omitting gaps and avoiding an invented line to the opening.

## Surprises & Discoveries

The six fills connected to the opening and matched the live size. The generic relative tolerance rejected an entry difference of less than one cent per unit. The earlier live browser check had opened a different position. This position also predates the 15-minute history horizon.

## Validation and acceptance

Verify long and short positions, a real mismatch, missing or ambiguous fills, the observed window, chart interaction, stale marks and per-row demand. Keep all live testing read-only and keep account data out of fixtures.

## Outcomes & Retrospective

The local ETH panel now reconstructs the trade, shows the interactive soft-filled chart, and reports its age, current gross and net P&L, fees, funding and reminder controls. The measured part of the chart has distinct MAE, MFE, giveback and duration labels. It uses actual observations for the peak and trough. A stale mark suppresses current giveback. The full-history fields remain unavailable when prices have gaps. Missing liquidation estimates are identified explicitly.

Read-only Spectate confirmed the corrected chart including keyboard inspection and the measured metrics on the original ETH case. There were no extra candles for the collapsed book, one 15-minute request for the expanded position and no follow-on risk requests observed after closure. An incremental build briefly served old trade arithmetic. A fresh development server and browser check on the served build verified the correction.
