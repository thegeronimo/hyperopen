"""Package graded replicates for the blinded judge.

Usage: python3 blind.py <ablation-root>

For every non-sanity replicate with a graded diff, writes two judge items under
fresh random labels to <root>/judgeinput/items/<label>.json and the label map to
<root>/judgeinput/labels.tsv. Each item holds the task, the issue text, the
reference commit message, the diff with notes and agent-text files removed and
SHAs and absolute paths masked, and the probe and gate results.
"""
import json
import os
import re
import secrets
import subprocess
import sys

NOTE_PATH = re.compile(r"(^|/)(docs|\.agents|\.beads|\.claude|\.codex)/|\.md$|(^|/)(notes?|scratch|tmp)[^/]*$", re.I)
INDEX_LINE = re.compile(r"^index [0-9a-f]+\.\.[0-9a-f]+.*$", re.M)
ABS_PATH = re.compile(r"/(?:Users|private|tmp|var)/[^\s'\"`)\]]+")


def sections(patch):
    parts = re.split(r"(?=^diff --git )", patch, flags=re.M)
    for part in parts:
        m = re.match(r"diff --git a/(\S+) b/(\S+)", part)
        if m:
            yield m.group(2), part


def own_hex(root, rid):
    shas = subprocess.run(["git", "-C", os.path.join(root, "runs", rid), "rev-list", "--all"],
                          capture_output=True, text=True).stdout.split()
    return [rid] + shas + [s[:n] for s in shas for n in (12, 10, 9, 8, 7)]


def arm_doc_paths():
    here = os.path.dirname(os.path.abspath(__file__))
    paths = set()
    for arm in "ABC":
        paths |= {p for p in open(os.path.join(here, "arms", f"{arm}.txt")).read().split("\n") if p}
    return sorted(paths - {"AGENTS.md", "CLAUDE.md"}, key=len, reverse=True)


DOC_PATHS = arm_doc_paths()


def blind_diff(patch, hexes):
    kept, dropped = [], []
    for path, body in sections(patch):
        (dropped if NOTE_PATH.search(path) else kept).append((path, body))
    text = "".join(body for _, body in kept)
    text = INDEX_LINE.sub("", text)
    text = ABS_PATH.sub("<path>", text)
    for h in sorted(set(hexes), key=len, reverse=True):
        text = text.replace(h, "<hex>")
    for doc in DOC_PATHS:
        text = text.replace(doc, "<doc>")
    return text, [p for p, _ in dropped]


def gate_summary(path):
    names = {"check": "npm run check", "test": "npm test", "websocket": "npm run test:websocket"}
    out = []
    for line in open(path):
        name, rc = line.split()
        out.append(f"{names.get(name, name)}: {'pass' if rc == '0' else 'FAIL'}")
    return out


def main(root):
    items_dir = os.path.join(root, "judgeinput", "items")
    os.makedirs(items_dir, exist_ok=True)
    tasks_dir = os.path.join(root, "tasks")
    labels, report = [], {}
    for line in open(os.path.join(root, "key.tsv")):
        rid, task, arm, rep = line.rstrip("\n").split("\t")
        if rep.startswith("sanity"):
            continue
        g = os.path.join(root, "grades", rid)
        if not os.path.exists(os.path.join(g, "gates.txt")):
            continue
        diff, dropped = blind_diff(open(os.path.join(g, "diff.patch"), errors="replace").read(), own_hex(root, rid))
        probes = open(os.path.join(g, "probes.txt")).read().strip() or "PROBES compile failure (0 passed)"
        item = {"task": task,
                "issue": open(os.path.join(tasks_dir, task, "prompt.md")).read(),
                "reference_commit_message": open(os.path.join(root, "judgeinput", f"{task}.refmsg.txt")).read(),
                "diff": diff,
                "hidden_probe_result": probes,
                "gates": gate_summary(os.path.join(g, "gates.txt"))}
        report[rid] = {"dropped_files": dropped, "diff_bytes": len(diff)}
        for _ in range(2):
            label = secrets.token_hex(4)
            labels.append((label, rid))
            with open(os.path.join(items_dir, f"{label}.json"), "w") as f:
                json.dump(dict(item, label=label), f)
    secrets.SystemRandom().shuffle(labels)
    with open(os.path.join(root, "judgeinput", "labels.tsv"), "w") as f:
        f.writelines(f"{label}\t{rid}\n" for label, rid in labels)
    print(json.dumps(report, indent=1))


if __name__ == "__main__":
    main(sys.argv[1])
