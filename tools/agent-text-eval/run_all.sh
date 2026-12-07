#!/usr/bin/env bash
set -euo pipefail
AB="${ABLATION_ROOT:?set ABLATION_ROOT}"
HERE="$(cd "$(dirname "$0")" && pwd)"
CONCURRENCY="${CONCURRENCY:-3}"
order=(T1:A:1 T2:C:1 T1:B:1 T2:A:1 T1:C:1 T2:B:1
       T2:B:2 T1:A:2 T2:C:2 T1:B:2 T2:A:2 T1:C:2
       T1:C:3 T2:A:3 T1:B:3 T2:C:3 T1:A:3 T2:B:3)
: > "$AB/queue.txt"
for item in "${order[@]}"; do
  IFS=: read -r task arm rep <<<"$item"
  "$HERE/make_replicate.sh" "$task" "$arm" "$rep" >> "$AB/queue.txt"
done
xargs -P "$CONCURRENCY" -n 1 "$HERE/run_replicate.sh" < "$AB/queue.txt"
echo "all runs finished" >> "$AB/runlog.txt"
