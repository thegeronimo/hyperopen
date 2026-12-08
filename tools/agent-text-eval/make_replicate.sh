#!/usr/bin/env bash
set -euo pipefail
AB="${ABLATION_ROOT:?set ABLATION_ROOT}"
SRC="${ABLATION_SRC_REPO:?set ABLATION_SRC_REPO}"
task="$1"; arm="$2"; rep="$3"
base=$(cat "$AB/tasks/$task/eval_base.txt")
id=$(openssl rand -hex 6)
dir="$AB/runs/$id"
mkdir -p "$dir"
git -C "$SRC" archive "$base" | tar -x -C "$dir"
while IFS= read -r p; do
  [ -n "$p" ] && [ -e "$dir/$p" ] && /bin/rm -r "${dir:?}/$p"
done < "$AB/arms/text_paths.txt"
cp -R "$AB/arms/$arm/." "$dir/"
cd "$dir"
git init -q
printf 'node_modules\n' >> .git/info/exclude
ln -s "$AB/node_modules_clone" node_modules
git add -A
git -c user.name=dev -c user.email=dev@example.invalid commit -qm "base"
printf '%s\t%s\t%s\t%s\n' "$id" "$task" "$arm" "$rep" >> "$AB/key.tsv"
echo "$id"
