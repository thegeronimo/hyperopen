---
name: "bug-flow"
description: "Invoke explicitly with `$bug-flow` for unclear bugs, regressions, or failure investigations that need structured diagnosis, regression tests, the smallest fix, and findings-first review. Do not use for obvious one-line fixes or planned feature work."
---

# Bug Flow

1. `debugger`, plus `browser_debugger` in parallel when the bug is UI-facing or needs live reproduction; wait for both.
2. Agree on the failure mode, exact reproduction steps and the smallest acceptable correction.
3. `tdd_test_writer` writes a regression test, or record why the bug cannot be tested automatically and carry a manual validation plan.
4. `worker` makes the smallest fix that satisfies the regression contract.
5. `reviewer`, rerun `browser_debugger` if browser evidence is needed, then the repo gates. Report the root cause and reproduction steps.
