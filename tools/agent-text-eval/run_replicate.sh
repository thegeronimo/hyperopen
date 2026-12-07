#!/usr/bin/env bash
set -uo pipefail
AB="${ABLATION_ROOT:?set ABLATION_ROOT}"
id="$1"
task=$(awk -v id="$id" '$1==id{print $2}' "$AB/key.tsv")
cd "$AB/runs/$id"
start=$(date +%s)
timeout 3600 claude -p "$(cat "$AB/tasks/$task/prompt.md")" \
  --output-format stream-json --verbose --strict-mcp-config \
  --permission-mode auto --no-session-persistence --model opus \
  > "$AB/transcripts/$id.jsonl" 2> "$AB/transcripts/$id.err"
rc=$?
echo "$id rc=$rc secs=$(( $(date +%s) - start ))" >> "$AB/runlog.txt"
