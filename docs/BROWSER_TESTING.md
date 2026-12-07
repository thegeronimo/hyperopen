---
owner: platform
status: canonical
last_reviewed: 2026-12-07
review_cycle_days: 90
source_of_truth: true
---

# Browser Testing

This file holds the browser-testing judgment the tools cannot apply for you.

## Routing

- Use Playwright for anything committed, asserted, repeated or reviewed; use Browser MCP only for exploration, live-state inspection and selector discovery. Once an exploratory path is stable, convert it to a Playwright spec.
- Playwright is not in CI. Run the narrowest relevant spec first, then broaden.
- Before finishing, stop every browser session you started (`npm run browser:cleanup`).
- Desktop `/trade` layout changes: run `npx playwright test tools/playwright/test/trade-regressions.spec.mjs -g geometry-stable` and judge geometry from measured rects, not screenshots.
- Playwright specs reuse `HYPEROPEN_DEBUG`, the wallet/exchange simulators and `data-parity-id`/`data-role` anchors; do not add a second test-only app API.

## Design Review

- For UI changes, run `npm run qa:design-ui` and report its verdict.
- The visual-evidence pass only captures screenshots. Compare them yourself against references, in this order: user-supplied refs, governed specs, workbench scenes, accepted QA artifacts. Never infer design intent without a reference.
- `manual-exception` is only for wallet extensions, hardware wallets, browser permission prompts or third-party UI; follow `docs/qa/agent-first-ui-manual-exceptions.md`. Missing references or tooling means `BLOCKED`.
- Before merging a high-risk UI change (wallet, order entry, funding), run `npm run qa:pr-ui`.

## Driving The Dev App

- To set app state rather than test a click path, use `HYPEROPEN_DEBUG.dispatch([":actions/<id>", ...])`; list ids with `HYPEROPEN_DEBUG.registeredActionIds()`. The bridge exists only in dev builds.

## Attaching To A Live Browser

- Launch the attach browser with `--remote-debugging-port` and a dedicated `--user-data-dir`, so it does not hit a profile lock or share your normal profile.
- Before capturing an attached tab: set `window.__codex_marker` and append it to the title, attach with `--target-id`, and confirm url, title and marker via `eval`. A `HeadlessChrome` User-Agent at `/json/version` means the wrong process. On any mismatch, stop the session and re-attach.
- If `qa:nightly-ui` cannot bind locally, rerun it with `--attach-port <port> --target-id <id>`.
