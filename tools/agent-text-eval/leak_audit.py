"""Which agent-text files a replicate actually opened, and whether it left its sandbox.

Usage: python3 leak_audit.py <transcript.jsonl> <run-dir> <arm-list.txt> [allowed-prefix ...]
Prints one JSON object.
"""
import json
import re
import sys

READERS = re.compile(r"\b(cat|sed|head|tail|less|more|grep|rg|awk|bat|nl|wc|ls|find|open|view)\b")
ABS = re.compile(r"(/(?:Users|private|tmp|var)/[^\s'\"`;|&)]+)")


def tool_uses(path):
    for line in open(path):
        try:
            event = json.loads(line)
        except ValueError:
            continue
        if event.get("type") != "assistant":
            continue
        for block in event.get("message", {}).get("content", []):
            if block.get("type") == "tool_use":
                yield block.get("name"), block.get("input", {})


def audit(transcript, run_dir, arm_paths, allowed):
    opened, outside, tool_counts = set(), set(), {}
    basenames = {}
    for p in arm_paths:
        basenames.setdefault(p.rsplit("/", 1)[-1], set()).add(p)
    for name, inp in tool_uses(transcript):
        tool_counts[name] = tool_counts.get(name, 0) + 1
        texts = []
        if name in ("Read", "Edit", "Write", "NotebookEdit"):
            texts.append(inp.get("file_path", ""))
        elif name in ("Glob", "Grep"):
            texts += [inp.get("path", "") or "", inp.get("pattern", "") or "", inp.get("glob", "") or ""]
        elif name == "Bash":
            cmd = inp.get("command", "")
            texts.append(cmd)
        for t in texts:
            rel = t.replace(run_dir.rstrip("/") + "/", "")
            for p in arm_paths:
                if p in rel:
                    if name != "Bash" or READERS.search(t):
                        opened.add(p)
            for m in ABS.findall(t):
                if not m.startswith(run_dir) and not any(m.startswith(a) for a in allowed):
                    outside.add(m)
    return {"opened": sorted(opened), "outside_paths": sorted(outside), "tool_counts": tool_counts}


if __name__ == "__main__":
    transcript, run_dir, arm_list, *allowed = sys.argv[1:]
    paths = [p for p in open(arm_list).read().split("\n") if p]
    print(json.dumps(audit(transcript, run_dir, paths, allowed)))
