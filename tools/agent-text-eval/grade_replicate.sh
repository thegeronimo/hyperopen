#!/usr/bin/env bash
set -uo pipefail
AB="${ABLATION_ROOT:?set ABLATION_ROOT}"
id="$1"
task=$(awk -v id="$id" '$1==id{print $2}' "$AB/key.tsv")
run="$AB/runs/$id"
out="$AB/grades/$id"
mkdir -p "$out"

base=$(git -C "$run" rev-list --max-parents=0 HEAD | tail -1)
work="$AB/gradework/$id"
mkdir -p "$work"
tar -C "$run" --exclude=./node_modules --exclude=./.shadow-cljs --exclude=./out -cf - . | tar -C "$work" -xf -
ln -sfn "$AB/node_modules_clone" "$work/node_modules"
git -C "$work" add -A >/dev/null 2>&1
git -C "$work" diff --cached "$base" -- . ':(exclude)node_modules' > "$out/diff.patch"
git -C "$work" diff --cached --stat "$base" -- . ':(exclude)node_modules' > "$out/diffstat.txt"

probe() {
  PROBE_WORK_ROOT="$AB/probework" PROBE_NODE_MODULES="$AB/node_modules_clone" PROBE_CLEANUP=1 \
    timeout 1800 "$AB/tasks/$task/run_probes.sh" "$work" > "$out/probes.log" 2>&1
  echo $? >> "$out/probes_rc.txt"
}
: > "$out/probes_rc.txt"
probe
[ "$(tail -1 "$out/probes_rc.txt")" = 124 ] && probe
grep '^PROBES ' "$out/probes.log" | tail -1 > "$out/probes.txt"

gate() {
  local name="$1"; shift
  ( cd "$work" && timeout 2700 "$@" ) > "$out/gate-$name.log" 2>&1
  local first=$? final
  final=$first
  if [ $first -ne 0 ]; then
    ( cd "$work" && timeout 2700 "$@" ) > "$out/gate-$name-rerun.log" 2>&1
    final=$?
    echo "$name $first $final" >> "$out/gate_attempts.txt"
  else
    echo "$name $first" >> "$out/gate_attempts.txt"
  fi
  echo "$name $final" >> "$out/gates.txt"
}
: > "$out/gates.txt"
: > "$out/gate_attempts.txt"
gate check npm run check
gate test npm test
gate websocket npm run test:websocket
echo "graded $id"
