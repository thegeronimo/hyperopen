---
name: "feature-flow"
description: "Invoke explicitly with `$feature-flow` for complex features, significant refactors, or multi-file behavior changes that need an ExecPlan, proposed test coverage, RED-phase failing tests, implementation, and review. Do not use for tiny fixes, doc-only work, or purely local cleanup."
---

# Feature Flow

1. `spec_writer` refreshes the active ExecPlan when scope, risks or acceptance criteria are not frozen.
2. `acceptance_test_writer` and `edge_case_test_writer` propose coverage in parallel; wait for both.
3. Freeze one approved test contract. `tdd_test_writer` materializes only that contract; verify RED with the narrowest command.
4. `worker` makes the smallest change that turns the approved tests green.
5. `reviewer`, plus `browser_debugger` when the change is UI-facing, then the repo gates.

`npm run agent:ticket` runs this flow as code.
