#!/usr/bin/env python3
"""Step 3, B5 / review 49 F3: decide each recovery acceptance case from the FROZEN case manifest.

    recovery-acceptance-summary.py --cases recovery-acceptance-cases.json --verdicts verdicts.tsv [--external passed.txt]

A case PASSES only when every required check - each "{L}" expanded for every label of the case - appears EXACTLY ONCE in
verdicts.tsv (lines: PASS|FAIL<TAB>name<TAB>...) and is PASS, and every external test id it names appears in the
external evidence (one passed test id per line, e.g. from the focused phase's surefire reports). A missing check or
external test is INCOMPLETE, a failed or duplicated check is FAIL; both refuse acceptance. Prints one line per case:
case<TAB>PASS|FAIL|INCOMPLETE<TAB>detail. Exit 0 only when every case PASSES.
"""
import argparse
import json
import sys


def required(case):
    labels = case.get("labels") or [None]
    out = []
    for template in case["checks"]:
        for label in labels:
            if "{L}" in template and label is None:
                raise ValueError(f"check {template} needs labels")
            name = template.replace("{L}", label) if label else template
            if name not in out:
                out.append(name)
    return out


def decide(manifest, verdict_lines, external=None):
    seen = {}
    for line in verdict_lines:
        parts = line.rstrip("\n").split("\t")
        if len(parts) >= 2 and parts[0] in ("PASS", "FAIL"):
            seen.setdefault(parts[1], []).append(parts[0])
    results = []
    for case_id, case in manifest["cases"].items():
        names = required(case)
        if not names:
            results.append((case_id, "FAIL", "the manifest requires nothing for this case"))
            continue
        missing = [n for n in names if n not in seen]
        duplicated = [n for n in names if len(seen.get(n, [])) > 1]
        failed = [n for n in names if seen.get(n) == ["FAIL"]]
        ext_missing = []
        if case.get("external"):
            ext_missing = [t for t in case["external"] if external is None or t not in external]
        if failed or duplicated:
            results.append((case_id, "FAIL", f"failed={failed} duplicated={duplicated}"))
        elif missing or ext_missing:
            results.append((case_id, "INCOMPLETE", f"missing={missing} external_missing={ext_missing}"))
        else:
            results.append((case_id, "PASS", f"{len(names)} checks" + (f" + {len(case['external'])} external" if case.get("external") else "")))
    return results


def main(argv=None):
    p = argparse.ArgumentParser()
    p.add_argument("--cases", required=True)
    p.add_argument("--verdicts", required=True)
    p.add_argument("--external")
    a = p.parse_args(argv)
    with open(a.cases) as f:
        manifest = json.load(f)
    with open(a.verdicts) as f:
        lines = f.readlines()
    external = None
    if a.external:
        with open(a.external) as f:
            external = {line.strip() for line in f if line.strip()}
    results = decide(manifest, lines, external)
    for r in results:
        print("\t".join(r))
    return 0 if all(r[1] == "PASS" for r in results) else 1


if __name__ == "__main__":
    sys.exit(main())
