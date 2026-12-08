# opt-risk-2: assumed correlations no longer inflate measured volatility

Durable context: direct maintainer request on 2026-12-08 ("Risk-2 correlations"), following batch 10 of the money-path invariant audit, which left opt-risk-2 open. The maintainer named the topic, not one of the three options in batch 10's Decision Log; this change builds the closest-feasible option, the one batch 10 recommended, and the maintainer then asked for work to continue without further confirmation.

## Purpose

A conservative history assumption gives an asset a volatility and a correlation floor against every other asset. When the measured correlations could not hold that floor, `augment-risk-result-with-assumptions` left the matrix not positive semidefinite and `repair-psd` loaded the diagonal. That raised every asset's variance, measured ones included: an uncorrelated base at vols 0.5 / 0.8 / 1.2 read 0.65 / 0.89 / 1.25 once one assumption asset was added.

## Scope and acceptance criteria

- [x] New `domain.assumption-correlation`:
  - `closest-feasible-row` returns the nearest correlation row c' to the requested row c with c'ᵀC⁺c' ≤ 1 − 1e-6 against the placed correlation matrix C. The minimizer is c' = C (C + λI)⁻¹ c, with λ found by bisection over one Jacobi eigendecomposition of C.
  - A row that is already feasible comes back unchanged.
  - `extend-correlation` places assumption assets one at a time, in id order, each against the measured assets and the assumption assets placed before it.
- [x] `risk/augment-risk-result-with-assumptions` keeps every variance: measured assets keep their measured variance and assumption assets get their assumed one. Only assumption correlations change, and only as far as C requires.
- [x] A lowered floor is named by an `:assumption-correlation-lowered` warning carrying the instrument id, the floor and the lowest correlation used. `repair-psd` stays as a last resort and does not fire in any tested case.
- [x] Speed: an infeasible row against a 100-asset matrix takes about 23 ms in the compiled test build.

## Validation

- `npm run gates` passes.
- `npm run test:vol-range` passes.
- Regression tests are in `test/hyperopen/portfolio/optimizer/domain/assumption_correlation_test.cljs`: an uncorrelated base, the audit's two-asset counterexample (1/√2 each), a base repaired by `repair-psd`, a replaced short-history row, two assumption assets, and the projection itself.
  - With the `risk.cljs` change reversed, 14 assertions fail: every volatility-kept, correlation and warning check.
  - The guard cases still pass: consistent correlations kept exactly, a replaced row, and the projection unit test.
- `history_assumptions_test.cljs` pinned the `:psd-repair-applied` warning for an infeasible floor. It now expects `:assumption-correlation-lowered`.

## Decision Log

- 2026-12-08: closest feasible over uniform scaling and over diagonal loading. Measurements are in batch 10's ExecPlan. Uniform scaling collapses to about 0.0003 of the floor on a repaired base, and loading inflates measured volatility.
- 2026-12-08: the floor can fall a long way. Against n nearly uncorrelated assets the largest common correlation one asset can have is about 1/√n, so a 0.75 floor against 100 diverse assets lands near 0.07 to 0.1. That is the true limit of what the measured matrix allows, and it is disclosed in the warning. Keeping 0.75 needs a matrix the measured assets cannot have.
- 2026-12-08: eigendecomposition rather than a linear solve per bisection step. Each step is then O(n), and the persistent-vector Gauss-Jordan solve would have run about 160 times per asset.

## Outcomes & Retrospective

opt-risk-2 is fixed with regression tests. The proxy assumption path (`history_assumption_proxy`) builds its rows from proxy betas and still ends with `repair-psd`; it was not part of this finding.
