---
owner: product
status: canonical
last_reviewed: 2026-12-07
review_cycle_days: 90
source_of_truth: true
---

# Product Sense and Engineering Judgment

## Product
- Target practical parity with Hyperliquid workflows. When parity conflicts with correctness or user trust, choose correctness.
- For protocol behavior, the [Hyperliquid docs](https://hyperliquid.gitbook.io/hyperliquid-docs) come first and `app.hyperliquid.xyz` parity second. Record any docs-vs-observed conflict.
- Use Hyperliquid protocol terminology in code and UI.

## Engineering
- Keep diffs to the task: no unrelated edits. Reuse existing helpers before adding abstractions or dependencies.
- Prefer the simplest correct change that fits existing patterns. A smaller diff is a tie-breaker, never a reason to compress logic or drop tests, types or validation.
- Every behavior change adds or updates a test; bug fixes start with a failing one.
- Profile or trace before optimizing. Simplify data shape, ownership and invalidation first; reach for algorithmic complexity last.
- Tests are deterministic: inject clocks, randomness and network instead of calling `js/Date.now`, `js/Math.random` or `js/fetch` directly.
