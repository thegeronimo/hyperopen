"""Materialize the three ablation arms from a committed tree.

Usage: python3 build_arms.py <repo> <commit> <out-dir>

Writes <out-dir>/<arm>/ (the files that arm carries), <out-dir>/text_paths.txt
(paths stripped from every task base before an arm is overlaid) and copies the
arm path lists into tools/agent-text-eval/arms/<arm>.txt in <repo>.
"""
import os
import re
import subprocess
import sys

STRIPPED = ["AGENTS.md", "CLAUDE.md", "GUIDELINES.md", "ARCHITECTURE.md",
            "command-phrases.edn", ".agents", "docs"]
CONSTANT = ["docs/images"]
DOMAIN_PREFIXES = ["ARCHITECTURE.md", "docs/FRONTEND.md", "docs/THEMING.md",
                   "docs/PRODUCT_SENSE.md", "docs/agent-guides/",
                   "docs/product-specs/", "docs/architecture-decision-records/"]
ROOT = ["AGENTS.md", "CLAUDE.md"]
LINK = re.compile(r"\]\(([^)#\s]+)")


def tracked(repo, commit):
    out = subprocess.check_output(["git", "-C", repo, "ls-tree", "-r", "--name-only", commit], text=True)
    return [p for p in out.splitlines()
            if any(p == s or p.startswith(s + "/") for s in STRIPPED)
            and not any(p.startswith(c + "/") for c in CONSTANT)]


def arm_paths(all_text):
    domain = [p for p in all_text if any(p == d or p.startswith(d) for d in DOMAIN_PREFIXES)]
    return {"A": sorted(all_text), "B": sorted(set(ROOT) | set(domain)), "C": sorted(ROOT)}


def prune_where_to_look(text, present):
    kept = []
    for line in text.splitlines(keepends=True):
        targets = LINK.findall(line)
        if line.startswith("- [") and targets and not all(t.lstrip("/") in present for t in targets):
            continue
        kept.append(line)
    text = "".join(kept)
    return re.sub(r"\n## [^\n]+\n*$", "\n", text)


def show(repo, commit, path):
    return subprocess.check_output(["git", "-C", repo, "show", f"{commit}:{path}"])


def main(repo, commit, out_dir):
    all_text = tracked(repo, commit)
    arms = arm_paths(all_text)
    os.makedirs(out_dir, exist_ok=True)
    with open(os.path.join(out_dir, "text_paths.txt"), "w") as f:
        f.write("\n".join(STRIPPED) + "\n")
    list_dir = os.path.join(repo, "tools", "agent-text-eval", "arms")
    os.makedirs(list_dir, exist_ok=True)
    constant = subprocess.check_output(["git", "-C", repo, "ls-tree", "-r", "--name-only", commit, *CONSTANT], text=True).split()
    for arm, paths in arms.items():
        present = set(paths)
        for p in paths + constant:
            data = show(repo, commit, p)
            if p == "AGENTS.md":
                data = prune_where_to_look(data.decode(), present).encode()
            dest = os.path.join(out_dir, arm, p)
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            with open(dest, "wb") as f:
                f.write(data)
        with open(os.path.join(list_dir, f"{arm}.txt"), "w") as f:
            f.write("\n".join(paths) + "\n")
        size = sum(len(show(repo, commit, p)) for p in paths)
        print(f"{arm}: {len(paths)} files, {size} bytes")


if __name__ == "__main__":
    main(*sys.argv[1:4])
