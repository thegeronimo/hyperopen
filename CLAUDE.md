# CLAUDE.md

See @AGENTS.md. Its Codex section and `.codex/` roles do not apply to Claude Code.

## Subagents (main session only)
- Delegate independent parallel work, wide searches, log or test-output digests, and independent review of finished work. Do small or tightly coupled work yourself. Tell the user first if a plan uses more than about 5 subagents.
- Models: `haiku` for search and digests; `sonnet` for well-specified implementation, tests, docs, views and styles; `opus` for hard debugging, cross-module refactors and architecture. Websocket runtime, order signing and submission, and optimizer solver math stay with the main session or `opus`.
- One writer per set of files at a time. Subagents never commit, push or switch branches. Verify every result (diff, tests) before relying on it.
- Before finishing a multi-file behavior change, have a subagent that did not write it review the diff against the request.
