# High-severity audit batch 9: optimizer history data

Durable context: direct maintainer request on 2026-12-08, batch 9 of the 43 high-severity findings from the 2026-12-07 money-path invariant audit. Batches 1 to 8 are in `docs/exec-plans/completed/2026-12-08-invariant-audit-high-batch-*.md`.

## Purpose

Returns reached the risk and return estimators misaligned or partly corrupt, with no warning:

- **history-1:** expected returns and their intervals were filtered differently. A missing or zero close, or a repeated timestamp, left them unpaired. A sparse member was then annualized as if every observation were one day apart, which was 10x too high in the audit's 12-day example.
- **history-3:** in the dense covariance block, each member dropped its own corrupt pairs. Return k of one member could span different days from return k of another, so the block paired lagged observations.
- **history-4 and history-5:** the corruption sweep missed some legs of a corrupt print.
  - On the point path, the -99.99% collapse leg before a rejected return survived.
  - On both paths, the exit leg of a corrupt print lasting two or more bars survived.
- **history-7:** API v2 points were read in wire order, untimed points included. One point without a timestamp made a daily series read as sparse and switched the whole universe to the mixed-frequency estimator.
- **history-8:** a duplicated proxy id gave a prior summing to 2/3. The engine also counted that proxy twice while the preview showed equal weights.
- **history-10:** the proxy blend's confidence came from the raw signed fit, but the basket blended in is the clamped long-only one, which can fit far worse.

## Scope and acceptance criteria

- [x] history-1: `history-series/return-observations` builds each expected return together with its interval in one pass over the pairs. `native-history-metadata` takes both from it, so they always pair up. Cadence still reads `return-intervals`.
- [x] history-3: `history-series/pair-return-vector` gives one entry per pair, nil when unusable. The dense block keeps a pair only when every member has a usable return for it.
- [x] history-4 and history-5 (interior runs): `return-plausibility/contaminated-indices` is the one discard rule for both paths.
  - Around every rejected return it drops i-1, i and i+1.
  - From the rejected return it follows the chained level forward (a spike) and backward (a collapse). If the level comes back within the bound of the other side, every return in between is dropped too.
  - An implausible jump that never reverts drops only its neighbours.
  - `contaminated-return-indices` and `contaminated-pair-indices` delegate to it.
- [x] history-7: `api-v2/bundle` drops points whose time does not parse, sorts by time, and keeps the later of two points at one time.
- [x] history-8: `build-proxy-prior`, `model-exposure` and `synthesize-asset` dedupe proxy ids, keeping their order.
- [x] history-10: when the long-only basket differs from the raw fit, `estimate-regression`'s `:r2` is the lower of the raw r² and the basket's best-scale fit (its squared correlation with the asset). `:raw-r2` keeps the raw value. A basket that only rescales the raw fit keeps its confidence. `:residual-variance` is unchanged.

## Validation

- `npm run gates` passes.
- `npm run test:vol-range` passes.
- Regression tests are in `test/hyperopen/portfolio/optimizer/domain/history_return_integrity_test.cljs`, one per finding. They include two guard cases: a one-way -70% bar is kept, and a non-reverting jump drops only its neighbours. Each fails with the batch's source changes reversed and passes with them applied.
- Two tests in `return_plausibility_test.cljs` pinned the forward-only point sweep. They now expect the move before a rejected return to be dropped as well, as on the close path.
- A `risk_test.cljs` case pinned the fallback to pairwise estimation when one dense member had a zero close. The block now drops that pair for every member and stays dense, so the test asserts 26 shared returns and no fallback warning.
- No Playwright changes.

## Decision Log

- 2026-12-08: no new bound and no tuned constant. A run is extended only when the level provably returns, anchored on a return that already breaks the measured bound. A corrupt run with no revert inside the series keeps today's three-return sweep.
- 2026-12-08: history-7 is fixed where points are normalized, not in `cadence-summary`. Returns, intervals and cadence all assume ascending, unique times, and normalization is the single point every API v2 series passes through.

## Progress

- [x] Expected returns paired with their intervals.
- [x] Dense block aligned across members.
- [x] Interior corrupt runs and the point-path collapse leg discarded.
- [x] Wire points timed, sorted and deduped.
- [x] Proxy ids deduped; confidence from the clamped basket.
- [x] Regression tests with a red check against the old source.
- [x] Gates and Vol Range tests pass.

## Surprises & Discoveries

- Making `cadence-summary` use the stricter expected-return pairs would have recreated history-7's damage: a daily member with null closes would read sparse. So cadence keeps reading timestamps.

## Outcomes & Retrospective

history-1, -3, -4, -7, -8 and -10 are fixed with regression tests. history-5 is fixed for interior runs only.

Left open, for the owner: a corrupt bar at either end of a series, such as closes `[100 101 0.25]` or `[40000 100 101]`.
- These contain no rejected return, so dropping them means declaring a large one-way down move to be bad data.
- The measured bound (`return_plausibility.cljs`) covers daily perps and says nothing about the worst real down bar. A vault sampled every 13 days can really lose two thirds.
- Options:
  - add a downside bound backed by a measurement;
  - drop an unconfirmed edge bar only past a much larger factor;
  - keep it as now.
