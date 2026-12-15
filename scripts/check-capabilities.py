#!/usr/bin/env python3
"""Compares the capability matrix in results/ with the committed baseline.

    python3 scripts/check-capabilities.py results [--tag ci] [--summary]

Prints a markdown table of the differences. A capability that used to work and now
fails is a regression and makes the script exit non-zero; a capability that was
never available (UNSUPPORTED, ENTERPRISE) is only reported.

The baseline lives in docs/feature-matrix-baseline.json and is written by
scripts/fill-report.py --write-baseline.
"""
import argparse
import glob
import json
import os
import sys

BASELINE = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                        "docs", "feature-matrix-baseline.json")

# A status that means "the product does not offer this", not "the run broke".
UNAVAILABLE = ("UNSUPPORTED", "ENTERPRISE")


def load_matrix(directory, tag=None):
    """Returns {(vendor, mode, probe): status}."""
    matrix = {}
    for path in sorted(glob.glob(os.path.join(directory, "features-*.json"))):
        name = os.path.basename(path)
        if tag and not name.endswith("-" + tag + ".json"):
            continue
        try:
            with open(path) as handle:
                data = json.load(handle)
        except (json.JSONDecodeError, OSError) as failure:
            print("Could not read %s: %s" % (name, failure), file=sys.stderr)
            continue
        probes = data.get("probes")
        if not isinstance(probes, list) or not probes:
            continue
        for probe in probes:
            if not isinstance(probe, dict):
                continue
            matrix[(data["vendor"], data["mode"], probe["id"])] = probe["status"]
    return matrix


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", nargs="?", default="results")
    parser.add_argument("--tag", help="only look at the result files of this tag")
    parser.add_argument("--summary", action="store_true", help="print only the summary table")
    args = parser.parse_args()

    if not os.path.exists(BASELINE):
        print("No baseline at %s" % BASELINE, file=sys.stderr)
        return 0

    with open(BASELINE) as handle:
        baseline = {tuple(key.split("|")): value for key, value in json.load(handle).items()}

    current = load_matrix(args.directory, args.tag)
    if not current:
        print("No capability results found in %s" % args.directory, file=sys.stderr)
        return 0

    changes = []
    for key, status in sorted(current.items()):
        before = baseline.get(key)
        if before is None:
            changes.append((key, before, status, "new"))
        elif before != status:
            changes.append((key, before, status, "changed"))

    if not changes:
        print("The capability matrix matches the baseline (%d probes)." % len(current))
        return 0

    print("| 产品 | 形态 | 能力 | 基线 | 现在 |")
    print("| --- | --- | --- | --- | --- |")
    for (vendor, mode, probe), before, status, kind in changes:
        print("| %s | %s | %s | %s | %s |" % (vendor, mode, probe, before or "-", status))

    regressions = [c for c in changes if c[1] == "OK" and c[2] not in UNAVAILABLE]
    lost = [c for c in changes if c[1] == "OK" and c[2] in UNAVAILABLE]
    print()
    print("%d capabilities changed: %d broken, %d no longer offered, %d new."
          % (len(changes), len(regressions), len(lost),
             len([c for c in changes if c[3] == "new"])))
    if regressions:
        print("Broken: " + ", ".join("%s/%s/%s" % c[0] for c in regressions))
    if lost:
        print("No longer offered: " + ", ".join("%s/%s/%s" % c[0] for c in lost))

    # A capability that used to work and now fails is a regression.
    return 1 if regressions else 0


if __name__ == "__main__":
    sys.exit(main())
