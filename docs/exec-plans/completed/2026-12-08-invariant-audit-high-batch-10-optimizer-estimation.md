# High-severity audit batch 10: optimizer estimation math

Durable context: direct maintainer request on 2026-12-08, batch 10, the last of the 43 high-severity findings from the 2026-12-07 money-path invariant audit. Batches 1 to 9 are in `docs/exec-plans/completed/2026-12-08-invariant-audit-high-batch-*.md`.

## Purpose

The optimizer's estimates disagreed with the data they came from, or with what the preview showed:

- **opt-risk-1:** an expected return earned over a multi-day gap was compounded to a year. One missing day turned a ±5% daily series into an estimate of 2.76 billion percent, in both the preview and the solve.
- **opt-risk-6:** the covariance annualized every calendar step as one day. When the shared calendar had gaps (about 10% two-day steps), variances read 10% too high.
- **opt-risk-4:** the Black-Litterman preview and the Return views panel estimated expected returns without the solve's conservative and proxy assumptions or its active universe. With an asset blocklisted, or with an assumption-only asset, the preview showed numbers the solve did not use.
- **opt-objectives-12:** dragging the exposure pad below the gross band wrote a band whose midpoint was not the dragged target. Equal Risk then solved at 0.35x gross while the pad showed 0.2x. A net spread off the 1e-4 grid also shifted the net target.
- **opt-risk-2 (not fixed here):** adding a conservative-assumption asset can inflate every asset's variance through `repair-psd` diagonal loading. See the Decision Log.

## Scope and acceptance criteria

- [x] opt-risk-1: `returns/interval-observations` annualizes each return linearly over its own interval, so a gap cannot compound it.
- [x] opt-risk-6: on the non-mixed path, `risk/calendar-periods-per-year` divides periods per year by the mean step in days when the history's `:return-intervals` match the series. A daily calendar gives exactly the old result.
- [x] opt-risk-4:
  - `engine.context/engine-risk-result` and `engine-return-result` are the one way the solve builds its risk and return results: the estimate, then conservative and proxy augmentation, then the active-universe filter.
  - `expected-return-inputs-by-instrument` (the BL preview's posterior) uses them, reusing the memoized raw estimate.
  - Its memo key adds `:universe`, `:history-assumptions` and the three constraint keys that filter the universe (`:allowlist`, `:blocklist`, `:include-spot?`), so a drag still hits the cache.
- [x] opt-risk-4 follow-on, Black-Litterman: `black-litterman/posterior-returns` drops a view that weighs instruments both inside and outside the solve, warning `:black-litterman-view-names-excluded-instrument`. Truncating it would turn "A beats C by 5%" into "A returns 5%". The results rail lists the warning like any other result warning.
- [x] opt-objectives-12:
  - `policy->constraints` narrows a gross band wider than the target to the target, so the band's midpoint stays the dragged value.
  - A band narrowed to nothing (a drag to gross 0) leaves a ceiling, not a new pin. A gross that was already pinned stays pinned.
  - A pre-existing net spread's half-width is floored onto the 1e-4 grid, so the net target stays where it was put.

## Validation

- `npm run gates` passes.
- `npm run test:vol-range` passes.
- Regression tests are in `test/hyperopen/portfolio/optimizer/domain/optimizer_estimation_integrity_test.cljs`: linear annualization over a gap, periods per year with gaps plus an unchanged daily calendar, the preview matching the solve in all three audit cases, the dropped view, and exposure drags (below the band, back up, to zero, pinned, off-grid net). Each fails with the batch's source changes reversed and passes with them applied, except the daily-calendar and pinned-gross cases, which guard existing behavior.
- No Playwright changes. No browser QA was run.

## Decision Log

- 2026-12-08: opt-risk-2 is not fixed; it goes to the owner. A uniform scale-down of the assumption correlations keeps every variance, but on a base that `repair-psd` has just fixed it collapses the correlation to near zero (measured 0.0003 of the floor). The asset then looks like a free diversifier, which is worse than the bug. Measured on a 3-asset base (vols 0.5, 0.8, 1.2) plus an assumption asset (vol 0.8, floor 0.75):

  | Base | Today (diagonal loading) | Uniform scale | Closest feasible correlations |
  |---|---|---|---|
  | Consistent correlations | unchanged, corr 0.75 | unchanged | unchanged |
  | Uncorrelated | vols 0.50→0.65, corr 0.51 | vols kept, corr 0.58 | vols kept, corr 0.58 each |
  | Mildly inconsistent | vols +1.6%, corr 0.73 | vols kept, corr 0.59 | vols kept, corr 0.78 / 0.72 / 0.74 |
  | Repaired by `repair-psd` | vols 0.74→0.93, corr 0.50 | vols kept, corr 0.0003 | vols kept, corr 0.99 / 0.53 / 0.52 |

  "Closest feasible" lowers the requested correlations only in the directions the base cannot support. It is the nearest row `c'` with `c'ᵀ C⁺ c' ≤ 1` on the correlation matrix, `c' = C (C + λI)⁻¹ c` with λ found by bisection; on the audit's counterexample it gives 0.707 against both assets. Checked in numpy only: minimum eigenvalue ≥ 0 and diagonals unchanged in every case.
- 2026-12-08: opt-objectives-12 accepts that a band narrowed by a low drag stays narrow when the target is dragged back up. The constraint map has no slot for a remembered band, and the band control shows the narrower band.
- 2026-12-08: the BL preview's prior column stays the raw historical estimate, which is the prior the posterior is built from. A conservative asset's stated return overrides the posterior in the solve, so its row shows no prior and the stated posterior.

## Progress

- [x] Linear annualization over gaps.
- [x] Periods per year from the calendar.
- [x] Preview and solve share one risk and return path.
- [x] Straddling views dropped with a warning.
- [x] Exposure drags round-trip.
- [x] Regression tests with a red check against the old source.
- [x] Gates and Vol Range tests pass.

## Surprises & Discoveries

- A 1e-8 feasibility tolerance does not rescue the uniform scale: a repaired base's smallest eigenvalue is `psd-epsilon`, so the feasible scale is bounded by about `v·√ε / |b·u|`.
- A blocklisted asset now shows a prior and no posterior in the BL preview, because the solve leaves it out. The chart omits missing bars.

## Outcomes & Retrospective

opt-risk-1, -4, -6 and opt-objectives-12 are fixed with regression tests. opt-risk-2 is open for the owner.

Left open:
- opt-risk-2: keep diagonal loading, scale the correlations uniformly, or build the closest-feasible correlations as its own estimator.
- opt-risk-6 on the mixed-frequency path: the dense Ledoit-Wolf block still annualizes with a fixed 365. Its members are daily by construction, so only a missing bar inside a dense member gives a longer step.
- The 365 vs 365.2425 day-count difference between the return and risk paths (0.07%) is kept.
- opt-objectives-1 and -3 (published gross forced to 1; short requests and negative locks under long-only) change the published target book and wait on the owner.
