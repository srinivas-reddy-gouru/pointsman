#!/usr/bin/env python3
"""Step 3, B5: the recovery acceptance drill's INDEPENDENT ground truth.

The drill logs every request it sends (fixture-log.jsonl): which key sent it, what the client saw, and what it cost by
the fixture's own arithmetic - the provider stub's usage times the registered prices. Nothing here reads the gateway's
tables. From that log alone this computes, per budget cost counter, what the counter should hold:

    lower = acknowledged actual + held actual          (requests the client saw succeed, settled or held in the journal)
    upper = lower + in-flight reservation              (a request at the provider when the failure hit: it may be billed)

A request on key K of organisation tag T touches every cost counter of T without a credential qualifier (the
organisation's caps) and every counter of T qualified by credential=K (the key's caps). Counters are never summed with
each other: an organisation cap's truth already holds every key's request.

The counter NAMES come from a counter-store capture (the drill's failure-point capture); only names are taken from it,
never values. A counter the log cannot map, or a key/rule seen in two buckets (a calendar rollover mid-drill), is an
error rather than a guess.

    recovery-oracle.py truth   --log fixture-log.jsonl --counters failure-counters.tsv > truth.json
    recovery-oracle.py compare --truth truth.json --counters after.tsv [--attested attested.tsv] [--plus key=micros ...]
                               [--members members.txt]

compare prints one TSV verdict per counter (PASS/FAIL/SKIP, name, expected, actual) and exits 1 on any FAIL:
  * with --attested, every attested balance equals the truth's upper bound (what the drill attested), and
  * every live counter equals its attested balance plus the micros the drill sent after reopening (--plus), and is never
    below the truth's lower bound (no regrant).
With --members (the tag epochs' counter sets), a counter that is NOT a member is SKIP for the live checks: an activation
drops the set, so a counter not used since is not read - its first use initializes it from the attested balance - and
its leftover value in the store is not the balance the gateway enforces.
"""
import argparse
import json
import re
import sys

COUNTER = re.compile(r"^\{(?P<tag>[^}]+)\}:limitrule:(?P<rule>[^:]+)(?::(?P<qual>.+))?:(?P<bucket>[^:]+)$")
CREDENTIAL = re.compile(r"credential=(?P<key>[0-9a-fA-F-]{36})")
KINDS = {"ack", "held", "inflight", "refused"}


class OracleError(Exception):
    pass


def parse_counters(lines):
    """Cost counter names from a counter-store capture: key, type, pttl, value (tab-separated); strings only."""
    names = []
    for line in lines:
        parts = line.rstrip("\n").split("\t")
        if len(parts) < 2 or parts[1] != "string" or not parts[0].startswith("{") or ":limitrule:" not in parts[0]:
            continue
        names.append(parts[0])
    return sorted(set(names))


def counter_values(lines):
    values = {}
    for line in lines:
        parts = line.rstrip("\n").split("\t")
        if len(parts) >= 4 and parts[1] == "string" and parts[0].startswith("{") and ":limitrule:" in parts[0]:
            values[parts[0]] = int(parts[3])
    return values


def describe(name):
    m = COUNTER.match(name)
    if not m:
        raise OracleError(f"not a cost counter name: {name}")
    qual = m.group("qual") or ""
    cred = CREDENTIAL.search(qual)
    return {"tag": m.group("tag"), "rule": m.group("rule"), "qualifier": qual, "bucket": m.group("bucket"),
            "credential": cred.group("key").lower() if cred else None}


def read_log(lines):
    requests = []
    for n, line in enumerate(lines, 1):
        if not line.strip():
            continue
        r = json.loads(line)
        for field in ("key_id", "kind", "label"):
            if field not in r:
                raise OracleError(f"log line {n}: missing {field}")
        if r["kind"] not in KINDS:
            raise OracleError(f"log line {n}: unknown kind {r['kind']}")
        if r["kind"] in ("ack", "held") and not isinstance(r.get("actual_micros"), int):
            raise OracleError(f"log line {n}: {r['kind']} needs integer actual_micros")
        if r["kind"] == "inflight" and not isinstance(r.get("reserved_micros"), int):
            raise OracleError(f"log line {n}: inflight needs integer reserved_micros")
        r["key_id"] = r["key_id"].lower()
        requests.append(r)
    return requests


def truth(requests, names):
    described = {name: describe(name) for name in names}
    tag_of_key = {}
    for name, d in described.items():
        if d["credential"]:
            previous = tag_of_key.setdefault(d["credential"], d["tag"])
            if previous != d["tag"]:
                raise OracleError(f"key {d['credential']} has counters under two tags")
    seen_buckets = {}
    for name, d in described.items():
        ident = (d["tag"], d["rule"], d["qualifier"])
        if seen_buckets.setdefault(ident, d["bucket"]) != d["bucket"]:
            raise OracleError(f"counter {ident} appears in two buckets: a period rollover inside the drill")
    tags_with_keys = set(tag_of_key.values())
    out = {}
    for name, d in described.items():
        if d["tag"] not in tags_with_keys:
            raise OracleError(f"counter {name} is under tag {d['tag']}, which no logged key maps to")
        ack = held = inflight = 0
        counted = []
        for r in requests:
            tag = tag_of_key.get(r["key_id"])
            if tag != d["tag"] or (d["credential"] and d["credential"] != r["key_id"]):
                continue
            if r["kind"] == "ack":
                ack += r["actual_micros"]
            elif r["kind"] == "held":
                held += r["actual_micros"]
            elif r["kind"] == "inflight":
                inflight += r["reserved_micros"]
            else:
                continue
            counted.append(r["label"])
        out[name] = {"tag": d["tag"], "credential": d["credential"], "ack": ack, "held": held, "inflight": inflight,
                     "lower": ack + held, "upper": ack + held + inflight, "requests": len(counted)}
    unmapped = sorted({r["key_id"] for r in requests if r["kind"] != "refused"} - set(tag_of_key))
    return {"counters": out, "keys_without_counters": unmapped, "tag_of_key": tag_of_key}


def compare(t, live, attested, plus, members=None):
    verdicts = []

    def check(name, expected, actual):
        verdicts.append(("PASS" if expected == actual else "FAIL", name, expected, actual))

    for name, c in sorted(t["counters"].items()):
        if attested is not None:
            check(f"attested_is_truth_upper.{name}", c["upper"], attested.get(name))
            base = attested.get(name)
        else:
            base = c["upper"]
        expected_live = None if base is None else base + plus.get(name, 0)
        if members is not None and name not in members:
            verdicts.append(("SKIP", f"live_checks.{name}", "not a member of its epoch's counter set",
                             "initialized from the attested balance at first use"))
            if plus.get(name):
                verdicts.append(("FAIL", f"sent_after_reopening_but_not_a_member.{name}", "member", "absent"))
            continue
        check(f"live_equals_attested_plus_sent.{name}", expected_live, live.get(name))
        actual = live.get(name)
        ok = actual is not None and actual >= c["lower"]
        verdicts.append(("PASS" if ok else "FAIL", f"live_not_below_truth.{name}", f">={c['lower']}", actual))
    return verdicts


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    sub = p.add_subparsers(dest="cmd", required=True)
    pt = sub.add_parser("truth")
    pt.add_argument("--log", required=True)
    pt.add_argument("--counters", required=True)
    pc = sub.add_parser("compare")
    pc.add_argument("--truth", required=True)
    pc.add_argument("--counters", required=True)
    pc.add_argument("--attested")
    pc.add_argument("--plus", action="append", default=[], help="counter=micros sent after reopening")
    pc.add_argument("--members", help="file: one counter name per line, the epochs' counter sets")
    a = p.parse_args(argv)
    try:
        if a.cmd == "truth":
            with open(a.log) as f:
                requests = read_log(f)
            with open(a.counters) as f:
                names = parse_counters(f)
            json.dump(truth(requests, names), sys.stdout, indent=1, sort_keys=True)
            print()
            return 0
        with open(a.truth) as f:
            t = json.load(f)
        with open(a.counters) as f:
            live = counter_values(f)
        attested = None
        if a.attested:
            attested = {}
            with open(a.attested) as f:
                for line in f:
                    if line.strip():
                        k, v = line.rstrip("\n").split("\t")
                        attested[k] = int(v)
        plus = {}
        for item in a.plus:
            k, v = item.rsplit("=", 1)
            plus[k] = plus.get(k, 0) + int(v)
        members = None
        if a.members:
            with open(a.members) as f:
                members = {line.strip() for line in f if line.strip()}
        verdicts = compare(t, live, attested, plus, members)
        for v in verdicts:
            print("\t".join(str(x) for x in v))
        return 1 if any(v[0] == "FAIL" for v in verdicts) else 0
    except (OracleError, ValueError, KeyError) as e:
        print(f"recovery-oracle: {e}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
