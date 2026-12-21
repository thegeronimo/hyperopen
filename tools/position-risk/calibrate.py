"""Summarize paired, anonymized position replays from JSON lines on stdin."""

import json
import math
import statistics
import sys
from collections import defaultdict


def number(value):
    if type(value) not in (int, float) or not math.isfinite(value):
        raise ValueError("Expected a finite measurement")
    return value


def errors(row):
    marks = row["marks"]
    candles = row["candles"]
    if marks["coverage"] != "sampled" or candles["coverage"] != "estimated":
        return None
    notional = number(row["max_notional"])
    if notional <= 0:
        raise ValueError("Expected positive maximum notional")
    for path in (marks, candles):
        if not (number(path["mae"]) <= 0 <= number(path["mfe"]) and number(path["underwater_ms"]) >= 0):
            raise ValueError("Invalid replay extrema or duration")
    return (abs(marks["mae"] - candles["mae"]) * 10000 / notional,
            abs(marks["mfe"] - candles["mfe"]) * 10000 / notional,
            abs(marks["underwater_ms"] - candles["underwater_ms"]) / 1000)


def distribution(values):
    ordered = sorted(values)
    return {"median": statistics.median(ordered), "p95": ordered[math.ceil(0.95 * len(ordered)) - 1]}


def report(rows):
    groups = defaultdict(list)
    seen = set()
    for row in rows:
        market, interval, liquidity = row["market"], row["interval"], row["liquidity"]
        if interval not in ("1m", "3m", "5m", "15m") or not market or not liquidity:
            raise ValueError("Expected a market, a supported interval and a liquidity group")
        key = market, interval, row["pair_id"]
        if key in seen:
            raise ValueError("Duplicate pair in a market and interval")
        seen.add(key)
        result = errors(row)
        groups["market", market, interval].append(result)
        groups["liquidity", liquidity, interval].append(result)
    for (dimension, group, interval), results in sorted(groups.items()):
        valid = [item for item in results if item is not None]
        stats = {name: distribution(values) for name, values in
                 zip(("mae_bp", "mfe_bp", "underwater_seconds"), zip(*valid))}
        yield {dimension: group, "interval": interval, "pairs": len(valid),
               "excluded": len(results) - len(valid), **stats,
               "lower_confidence": (len(valid) < 100 or
                                    max(stats["mae_bp"]["p95"], stats["mfe_bp"]["p95"]) > 5)}


if __name__ == "__main__":
    try:
        print(json.dumps(list(report(json.loads(line) for line in sys.stdin if line.strip())),
                         indent=2, allow_nan=False))
    except (ValueError, KeyError, TypeError) as error:
        sys.exit(f"Invalid calibration input ({error})")
