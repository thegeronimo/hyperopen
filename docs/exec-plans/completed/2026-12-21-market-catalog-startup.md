# Preserve active market details and defer unused startup requests

## Purpose and context

The selector subscription fixes in `dab4fb4c6` removed requests for expired outcomes, obsolete book retries and duplicate subscription replays. The previous live comparison still completed only 22 of 24 rapid switches in each build. An ETH catalog refresh could finish after GMX was selected, replace its active details with ETH, and remove two GMX grouping choices.

A cold guest opening a default perpetual also fetched the entire catalog. In the ten-venue recording, that meant 17 Info calls, including 11 venue metadata reads, before the selector was opened.

## Progress

- [x] Reproduced the wrong market and the startup cost on the preceding performance commit.
- [x] Added failing tests for selection, stale completions, startup demand and spot metadata.
- [x] Fixed the projection and request ownership while retaining shared-request hooks.
- [x] Measured cold starts against local main and the preceding performance commit.
- [x] Checked the route, selector and live switching flows in development and optimized builds.
- [x] Ran all repository gates and the scoped browser checks.

## Surprises & Discoveries

Correcting the active coin alone still allowed an older full catalog to restore outdated GMX precision or replace newer spot metadata. An obsolete failure could also make a successful load appear broken. The deferred idle callback could schedule a full fetch based on obsolete startup state.

The ten named venue reads fetch different markets. A separate spot metadata request duplicates data supplied in a complete combined response. The selector also needs a full catalog on demand, so startup savings depend on which routes and actions the user takes.

## Decision Log

Resolve the selected coin against the returned market map at application time, preserving the current details if the response lacks that market. Use the existing resolver for spot and outcome identities. Both request entry points track the most recent full request per store by promise identity using weak keys. Callers sharing the same promise keep their hooks. Superseded callers receive their own result or error without projecting it.

Skip automatic expansion only for a resolved guest default perpetual without a demand for other markets. Reevaluate idle work at dispatch time. Keep the selector, linked markets, saved favorites and account flows able to request full data. Reuse combined spot metadata only with nonempty token and universe vectors, retaining the standalone fallback.

## Validation and acceptance

The pre-fix control preserved GMX in the book while showing ETH grouping options. The fixed development and optimized builds retained all four GMX choices after releasing a delayed ETH refresh. The 27 focused tests passed with 160 assertions. All 38 gates passed, along with the two new Playwright cases repeated three times, 27 market and outcome checks, and 49 smoke tests with recorded exchange responses. The scoped layout and selection checks covered 375, 768, 1280 and 1440 px.

Both live builds completed 24 of 24 BTC, ETH and GMX phases over ten minutes with full precision and three- and four-significant-figure groupings. A 2.2 second delay per venue request was introduced at the five-minute ETH to GMX switch. All 96 metadata checks matched. The two clients together peaked at an estimated 860 REST weight and 576 outbound socket messages in rolling 60-second windows. The test used public data and no accounts. This focused check did not repeat the prior 90-minute soak.

## Outcomes & Retrospective

Using a recorded ten-venue universe, a 75 ms response delay, and five cold profiles per build and revision, the default guest path went from 17 calls and 346 estimated weight to 2 calls and 46. Local main `df782f894` had the same initial request cost as `dab4fb4c6`. Optimized first bid medians were 357 and 356 ms before and after the follow-up. First selector row medians were 634 and 279 ms. The first named result took 708 and 660 ms including opening and search.

Four independent cold default guests project to 184 weight. With the selector opened the measured total was 352 per guest, or 1408 for four. Favorites and spot links cost 326 each and the named route cost 346. Multiple clients that need the full catalog at once can still exceed [Hyperliquid's per-IP limit](https://hyperliquid.gitbook.io/hyperliquid-docs/for-developers/api/rate-limits-and-user-limits). A separate change could share public reads across tabs or stage named venues by demand. Keep cold-start and full-catalog measurements separate.

## Idempotence and recovery

Repeat `npm run setup:worktree`, `npm run gates`, and the trade, market-update and outcome-market Playwright regressions with the local fixtures. The trade tests delay the prior response and count actual requests. Use independent profiles and read-only public endpoints for live checks, monitor the combined request budget and stop on throttling. No data migration or persistent cache format change is required.

## Revision note

Completed 2026-12-21 after the selector subscription investigation. The before-and-after startup comparison uses the committed performance branch as the immediate control, with local main included as a separate reference.
