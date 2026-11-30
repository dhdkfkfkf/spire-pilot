#!/usr/bin/env python3
"""Paired comparison of two bench runs (tools/bench.ps1 outputs).

Usage:
    python tools/bench_compare.py 1.7.12 1.7.13
    python tools/bench_compare.py path/to/base.tsv path/to/cand.tsv

Both runs must cover the same scenario ids. Rows with a per-scenario error are excluded from the
statistics and counted separately. The `confirm` split is the holdout: never use it to choose a
version, only to report one.

The comparisons are paired by scenario id:
  * win/loss      -- discordant pairs and an exact McNemar test;
  * HP loss       -- mean paired difference (candidate - base, negative is better), paired
                     bootstrap 95% CI, and an exact sign test;
  * cost          -- mean nodes and wall-clock milliseconds, reported without a test;
  * flip rate     -- share of scenarios whose win/loss differs between the two runs.

Power note: with a discordance rate d, resolving a difference delta at alpha=0.05 / power 80% needs
roughly n = 7.85*d/delta^2 paired scenarios. At d=0.3 that is ~5,900 pairs for 2 pp, so a 48-scenario
bench can rank large changes only; it cannot resolve 1-2 pp win-rate moves.
"""
import argparse
import math
import os
import random
import sys


FIELDS = ["id", "split", "asc", "win", "hpStart", "hpLoss", "turns", "nodes", "ms",
          "proven", "verified", "complete", "reason", "error"]


def read(path):
    rows = {}
    order = []
    with open(path, "r", encoding="utf-8") as f:
        header = None
        for line in f:
            line = line.rstrip("\n")
            if not line.strip():
                continue
            parts = line.split("\t")
            if header is None:
                header = parts
                if header[:len(FIELDS)] != FIELDS:
                    raise SystemExit("unexpected header in %s: %r" % (path, header))
                continue
            if len(parts) < len(FIELDS):
                parts += [""] * (len(FIELDS) - len(parts))
            row = dict(zip(FIELDS, parts))
            rows[row["id"]] = row
            order.append(row["id"])
    return rows, order


def as_bool(value):
    return value.strip().lower() == "true"


def as_int(value, default=0):
    try:
        return int(value)
    except (TypeError, ValueError):
        return default


def resolve(arg, directory):
    if os.sep in arg or (os.altsep and os.altsep in arg) or arg.lower().endswith(".tsv"):
        return arg
    return os.path.join(directory, arg + ".tsv")


def binom_two_sided(k, n):
    """Exact two-sided sign/McNemar p for k successes out of n (p=0.5)."""
    if n <= 0:
        return 1.0
    k = min(k, n - k)
    tail = sum(math.comb(n, i) for i in range(k + 1)) / (2.0 ** n)
    return min(1.0, 2.0 * tail)


def wilson(wins, n):
    if n <= 0:
        return (0.0, 0.0)
    z = 1.96
    p = wins / n
    den = 1.0 + z * z / n
    mid = (p + z * z / (2 * n)) / den
    half = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / den
    return (100.0 * (mid - half), 100.0 * (mid + half))


def bootstrap_mean_ci(diffs, reps, rng):
    n = len(diffs)
    if n == 0:
        return (0.0, 0.0)
    means = []
    for _ in range(reps):
        total = 0.0
        for _ in range(n):
            total += diffs[rng.randrange(n)]
        means.append(total / n)
    means.sort()
    lo = means[int(0.025 * (reps - 1))]
    hi = means[int(0.975 * (reps - 1))]
    return (lo, hi)


def compare(base, cand, ids, label):
    pairs = [(base[i], cand[i]) for i in ids]
    n = len(pairs)
    if n == 0:
        print("## %s: no paired scenarios" % label)
        return
    base_wins = sum(1 for b, c in pairs if as_bool(b["win"]))
    cand_wins = sum(1 for b, c in pairs if as_bool(c["win"]))
    only_base = sum(1 for b, c in pairs if as_bool(b["win"]) and not as_bool(c["win"]))
    only_cand = sum(1 for b, c in pairs if as_bool(c["win"]) and not as_bool(b["win"]))
    flips = only_base + only_cand
    p_mcnemar = binom_two_sided(min(only_base, only_cand), only_base + only_cand)
    base_lo, base_hi = wilson(base_wins, n)
    cand_lo, cand_hi = wilson(cand_wins, n)

    hp_diffs = [as_int(c["hpLoss"]) - as_int(b["hpLoss"]) for b, c in pairs]
    hp_mean = sum(hp_diffs) / float(n)
    up = sum(1 for d in hp_diffs if d > 0)
    down = sum(1 for d in hp_diffs if d < 0)
    p_sign = binom_two_sided(min(up, down), up + down)
    rng = random.Random(12345)
    hp_lo, hp_hi = bootstrap_mean_ci(hp_diffs, 10000, rng)

    base_nodes = sum(as_int(b["nodes"]) for b, c in pairs) / float(n)
    cand_nodes = sum(as_int(c["nodes"]) for b, c in pairs) / float(n)
    base_ms = sum(as_int(b["ms"]) for b, c in pairs) / float(n)
    cand_ms = sum(as_int(c["ms"]) for b, c in pairs) / float(n)
    base_ver = sum(1 for b, c in pairs if as_bool(b["verified"]))
    cand_ver = sum(1 for b, c in pairs if as_bool(c["verified"]))

    print("## %s" % label)
    print("")
    print("| metric | base | candidate | delta (cand - base) | 95% CI / p |")
    print("| --- | --- | --- | --- | --- |")
    print("| scenarios | %d | %d | | |" % (n, n))
    print("| win rate | %.1f%% (%.1f-%.1f) | %.1f%% (%.1f-%.1f) | %+.1f pp | McNemar p=%.4g |"
          % (100.0 * base_wins / n, base_lo, base_hi,
             100.0 * cand_wins / n, cand_lo, cand_hi,
             100.0 * (cand_wins - base_wins) / n, p_mcnemar))
    print("| win flips | | | %d (%d base-only, %d cand-only) | flip rate %.1f%% |"
          % (flips, only_base, only_cand, 100.0 * flips / n))
    print("| mean HP loss | %.2f | %.2f | %+.2f | [%+.2f, %+.2f], sign p=%.4g |"
          % (sum(as_int(b["hpLoss"]) for b, c in pairs) / float(n),
             sum(as_int(c["hpLoss"]) for b, c in pairs) / float(n),
             hp_mean, hp_lo, hp_hi, p_sign))
    print("| mean nodes | %.0f | %.0f | %+.0f | |" % (base_nodes, cand_nodes, cand_nodes - base_nodes))
    print("| mean ms | %.0f | %.0f | %+.0f | |" % (base_ms, cand_ms, cand_ms - base_ms))
    print("| plan verified | %d/%d | %d/%d | | |" % (base_ver, n, cand_ver, n))
    print("")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("base")
    ap.add_argument("candidate")
    ap.add_argument("--dir", default=os.path.join(os.path.expanduser("~"), "spire-pilot", "bench"),
                    help="directory for bare tags (default: %%USERPROFILE%%\\spire-pilot\\bench)")
    args = ap.parse_args()

    base_path = resolve(args.base, args.dir)
    cand_path = resolve(args.candidate, args.dir)
    base, base_order = read(base_path)
    cand, cand_order = read(cand_path)
    common = [i for i in base_order if i in cand]
    missing = len(base_order) - len(common) + (len(cand_order) - len(common))
    errored_base = set(i for i, r in base.items() if r["error"].strip())
    errored_cand = set(i for i, r in cand.items() if r["error"].strip())
    usable = [i for i in common if i not in errored_base and i not in errored_cand]

    print("# Spire Pilot bench comparison")
    print("")
    print("- base      : %s" % base_path)
    print("- candidate : %s" % cand_path)
    print("- paired    : %d (unpaired %d, excluded on error %d)"
          % (len(common), missing, len(errored_base | errored_cand)))
    print("- rule      : `confirm` is a holdout; never choose a version on it.")
    print("")
    if len(usable) < 100:
        print("> Sample note: n=%d. At a ~30%% flip rate this resolves roughly "
              "`7.85*d/delta^2` -> about %.0f pp win-rate differences, not 1-2 pp."
              % (len(usable), 100.0 * math.sqrt(7.85 * 0.30 / max(1, len(usable)))))
        print("")

    splits = ["dev", "confirm"]
    seen = set(r["split"] for r in list(base.values()) + list(cand.values()))
    for extra in sorted(seen - set(splits)):
        splits.append(extra)
    for split in splits:
        ids = [i for i in usable if base[i]["split"] == split]
        if ids:
            compare(base, cand, ids, "%s split (n=%d)" % (split, len(ids)))
    compare(base, cand, usable, "all usable scenarios")

    if errored_base or errored_cand:
        print("## Excluded scenarios")
        print("")
        for i in sorted(errored_base | errored_cand):
            where = []
            if i in errored_base:
                where.append("base: " + base[i]["error"])
            if i in errored_cand:
                where.append("cand: " + cand[i]["error"])
            print("- `%s` -- %s" % (i, "; ".join(where)))
        print("")


if __name__ == "__main__":
    main()
