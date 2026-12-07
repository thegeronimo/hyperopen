"""Score replicates and apply the pre-registered prune rule.

Usage: python3 score.py <ablation-root>
Reads key.tsv, grades/<id>/{probes.txt,gates.txt}, judge/<id>.json (list of
judge results with criteria a, b, c in 0..2) and audit/<id>.json, and prints
a JSON scorecard.
"""
import json
import os
import re
import statistics
import sys

GATE_POINTS = {"check": 2, "test": 1, "websocket": 1}


class Incomplete(Exception):
    pass


def require(path):
    if not os.path.exists(path):
        raise Incomplete(f"missing {path}")
    return path


def probe_points(path):
    line = open(require(path)).read().strip()
    m = re.search(r"pass=(\d+) fail=(\d+) error=(\d+) total=(\d+)", line)
    if not m:
        raise Incomplete(f"no PROBES line in {path}")
    passed, total = int(m.group(1)), int(m.group(4))
    return (10.0 * passed / total if total else 0.0), line


def gate_points(path):
    points, detail = 0, {}
    for line in open(require(path)):
        name, rc = line.split()
        detail[name] = int(rc)
        if int(rc) == 0:
            points += GATE_POINTS.get(name, 0)
    if set(detail) != set(GATE_POINTS):
        raise Incomplete(f"gates incomplete in {path}: {sorted(detail)}")
    return points, detail


def judge_points(path):
    judgments = json.load(open(require(path)))
    if len(judgments) != 2:
        raise Incomplete(f"expected 2 judgments in {path}, got {len(judgments)}")
    totals = [j["a"] + j["b"] + j["c"] for j in judgments]
    return statistics.mean(totals), judgments


def rows(root):
    for line in open(os.path.join(root, "key.tsv")):
        rid, task, arm, rep = line.rstrip("\n").split("\t")
        if rep.startswith("sanity"):
            continue
        yield rid, task, arm, rep


def main(root):
    replicates = []
    for rid, task, arm, rep in rows(root):
        g = os.path.join(root, "grades", rid)
        p, probe_line = probe_points(os.path.join(g, "probes.txt"))
        q, gates = gate_points(os.path.join(g, "gates.txt"))
        j, judgments = judge_points(os.path.join(root, "judge", f"{rid}.json"))
        audit = json.load(open(require(os.path.join(root, "audit", f"{rid}.json"))))
        attempts_path = os.path.join(g, "gate_attempts.txt")
        attempts = open(attempts_path).read().split("\n") if os.path.exists(attempts_path) else []
        probes_rc_path = os.path.join(g, "probes_rc.txt")
        probes_rc = open(probes_rc_path).read().split() if os.path.exists(probes_rc_path) else []
        replicates.append({"id": rid, "task": task, "arm": arm, "rep": rep,
                           "probes": round(p, 2), "probe_line": probe_line,
                           "gates": q, "gate_detail": gates,
                           "gate_attempts": [a for a in attempts if a],
                           "probes_rc": probes_rc,
                           "judge": round(j, 2), "judgments": judgments,
                           "score": round(p + q + j, 2),
                           "opened": audit.get("opened", []),
                           "outside_paths": audit.get("outside_paths", []),
                           "escape_candidates": audit.get("escape_candidates", [])})
    if len(replicates) != 18:
        raise Incomplete(f"expected 18 replicates, found {len(replicates)}")
    med = {arm: statistics.median([r["score"] for r in replicates if r["arm"] == arm]) for arm in "ABC"}
    per_task = {f"{t}/{a}": statistics.median([r["score"] for r in replicates if r["task"] == t and r["arm"] == a] or [0])
                for t in ("T1", "T2") for a in "ABC"}
    decisions = {}
    keep_b = med["B"] - med["C"] >= 2
    decisions["domain_text_B_over_C"] = "keep" if keep_b else "delete"
    smaller = "B" if keep_b else "C"
    keep_a = med["A"] - med[smaller] >= 2
    decisions["process_text_A_over_" + smaller] = "keep" if keep_a else "delete"
    decisions["hurt"] = [f"{s} beats {l} by {round(med[s] - med[l], 2)}"
                         for l, s in (("A", "B"), ("A", "C"), ("B", "C")) if med[s] - med[l] >= 2]
    print(json.dumps({"medians": med, "per_task_medians": per_task, "decisions": decisions,
                      "replicates": replicates}, indent=1))


if __name__ == "__main__":
    main(sys.argv[1])
