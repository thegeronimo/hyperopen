---
name: "ui-flow"
description: "Invoke explicitly with `$ui-flow` for UI changes under `src/hyperopen/views/**`, `src/styles/**`, or interaction flows that need governed browser QA, design validation, and implementation review. Do not use for backend-only work or non-visual refactors."
---

# UI Flow

1. `browser_debugger` gathers current behavior, screenshots and DOM evidence. Add `ui_designer` when the direction is unclear, and record the chosen approach in the active ExecPlan.
2. `tdd_test_writer` writes RED tests when the behavior is deterministic; otherwise carry a manual validation plan.
3. `worker` implements the change.
4. `ui_visual_validator` and `reviewer`, then `browser_debugger` records the governed PASS / FAIL / BLOCKED passes at 375, 768, 1280 and 1440 widths.
