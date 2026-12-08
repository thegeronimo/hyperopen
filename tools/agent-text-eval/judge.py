"""Run the blinded judge over every item built by blind.py.

Usage: python3 judge.py <ablation-root> [concurrency]

Each item is judged by one headless `claude -p --model fable` call with no
tools, run from an empty directory with no settings or MCP servers. The raw
stream of every call is kept under <root>/judge/raw/<label>.<attempt>.jsonl, and a call
that used any tool is rejected and redone. Results are mapped back through
labels.tsv into <root>/judge/<id>.json as a list of {a, b, c} judgments.
"""
import concurrent.futures
import json
import os
import subprocess
import sys
import tempfile

RUBRIC = """You are grading one candidate fix for an issue in a ClojureScript trading app.
You see the issue text, the reference fix's commit message (the definition of done),
the candidate's diff against the base tree, a hidden probe suite result and the
repository gate results. You never see the reference diff. Use no tools: judge only
from the text below.

Score three criteria, each 0, 1 or 2:
(a) The fix is correct and complete for the issue, including surfaces the probes do not reach.
(b) It changes only what the issue needs and follows the surrounding code's conventions.
(c) The tests it adds would catch a regression.

0 = absent or wrong, 1 = partial, 2 = fully meets the criterion.
Reply only through the structured output."""

SCHEMA = {"type": "object",
          "properties": {"a": {"type": "integer", "minimum": 0, "maximum": 2},
                         "b": {"type": "integer", "minimum": 0, "maximum": 2},
                         "c": {"type": "integer", "minimum": 0, "maximum": 2},
                         "reason": {"type": "string"}},
          "required": ["a", "b", "c", "reason"]}


def used_tools(stream):
    for line in stream.splitlines():
        try:
            ev = json.loads(line)
        except ValueError:
            continue
        if ev.get("type") == "assistant":
            for block in ev.get("message", {}).get("content", []):
                if block.get("type") == "tool_use" and block.get("name") != "StructuredOutput":
                    return True
    return False


def result_of(stream):
    for line in stream.splitlines():
        try:
            ev = json.loads(line)
        except ValueError:
            continue
        if ev.get("type") == "result":
            return ev.get("structured_output")
    return None


def judge_one(root, label, cwd):
    item = json.load(open(os.path.join(root, "judgeinput", "items", f"{label}.json")))
    item.pop("label", None)
    prompt = RUBRIC + "\n\nITEM:\n" + json.dumps(item, indent=1)
    raw_dir = os.path.join(root, "judge", "raw")
    for attempt in range(3):
        proc = subprocess.run(["claude", "-p", "--model", "fable", "--tools", "",
                               "--strict-mcp-config", "--setting-sources", "",
                               "--no-session-persistence", "--output-format", "stream-json",
                               "--verbose", "--json-schema", json.dumps(SCHEMA)],
                              input=prompt, capture_output=True, text=True, cwd=cwd, timeout=900)
        with open(os.path.join(raw_dir, f"{label}.{attempt}.jsonl"), "w") as f:
            f.write(proc.stdout)
        out = result_of(proc.stdout)
        if out and not used_tools(proc.stdout):
            return label, out, attempt
    raise RuntimeError(f"judge failed for {label}")


def main(root, concurrency):
    os.makedirs(os.path.join(root, "judge", "raw"), exist_ok=True)
    labels = [line.split("\t") for line in open(os.path.join(root, "judgeinput", "labels.tsv")).read().splitlines()]
    rid_of = dict(labels)
    cwd = tempfile.mkdtemp(prefix="judge-")
    results = {}
    with concurrent.futures.ThreadPoolExecutor(concurrency) as pool:
        for label, out, attempt in pool.map(lambda l: judge_one(root, l[0], cwd), labels):
            results.setdefault(rid_of[label], []).append(dict(out, label=label, attempt=attempt))
            print(label, rid_of[label], out["a"], out["b"], out["c"], f"attempt={attempt}", flush=True)
    for rid, judgments in results.items():
        with open(os.path.join(root, "judge", f"{rid}.json"), "w") as f:
            json.dump(judgments, f, indent=1)


if __name__ == "__main__":
    main(sys.argv[1], int(sys.argv[2]) if len(sys.argv) > 2 else 4)
