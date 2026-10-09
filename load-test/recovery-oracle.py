#!/usr/bin/env python3
"""Step 3, B5: the recovery acceptance drill's INDEPENDENT ground truth.

Two inputs, both written by the drill from its OWN configuration and requests - never from the gateway's tables or
its counter store:

* fixture.json - the declared fixture: the organisations and keys the drill created (their ids, which keys carry a
  budget) and the calendar bucket the drill runs in. From it alone the oracle derives the EXACT expected population of
  budget cost counters, using the gateway's documented naming (review 49, F1):
      tag          = md5-uuid("scope:org:<org id>")
      org cap      = {tag}:limitrule:<md5-uuid("limit:org:budget:<org id>")>:<bucket>
      key cap      = {tag}:limitrule:<md5-uuid("limit:key:budget:<key id>")>:credential=<key id>:<bucket>
  A counter is expected for every organisation and every budgeted key that sent at least one request the log does not
  record as refused. The population is never empty.
* fixture-log.jsonl - every request the drill sent and what it is liable for, by the stub provider's contract:
      ack       the client saw a success: actual_micros (exact)
      held      the client saw a success, the settlement is in the journal: actual_micros (exact)
      inflight  the request was at the provider when the gateway crashed: liability_max_micros, the stub's configured
                usage at the registered prices - what the provider could bill at most - and reserved_micros, the
                gateway's reservation, kept for information only (review 49, F2: a reservation is product accounting,
                not a bound on what the provider bills; it is reported beside the liability, never used as truth)
      refused   no liability

    lower = acknowledged + held actuals                    (certainly spent)
    upper = lower + in-flight liability maxima             (what a conservative recovery must assume)

    recovery-oracle.py truth   --fixture fixture.json --log fixture-log.jsonl [--observed capture.tsv] [--allow-absent K ...]
    recovery-oracle.py compare --truth truth.json --counters live.tsv --attested attested.tsv --members members.txt
                               [--plus counter=micros ...] [--allow-not-member counter ...]

truth exits 1 when --observed is given and its cost counters are not EXACTLY the expected population (a missing,
unexpected or duplicated counter); --allow-absent names counters a stage may legitimately not have yet.
compare prints one TSV verdict per expected counter (PASS/FAIL/SKIP) and exits 1 on any FAIL:
  * every expected counter has an attested balance equal to its upper bound (a missing attestation FAILS);
  * every expected counter is a member of its tag epoch's counter set - unless named by --allow-not-member, the
    stage's explicit lazy-initialisation allowance, which may not be combined with --plus;
  * every member's live value equals its attested balance plus what was sent after reopening (--plus), and is never
    below the truth's lower bound;
  * the epoch sets hold no unexpected counter;
  * (review 50, A) the RAW inputs hold no duplicated or conflicting live, attested or membership record, no live
    counter or attestation outside the expected population (unless a declared --allow-unexpected-live stale key, which
    must then be present), and only non-negative integer values.
"""
import argparse
import hashlib
import json
import re
import sys
import uuid

KINDS = {"ack", "held", "inflight", "refused"}
UUID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")


class OracleError(Exception):
    pass


def md5_uuid(seed):
    return str(uuid.UUID(bytes=hashlib.md5(seed.encode("utf-8")).digest()))


def org_tag(org_id):
    return md5_uuid("scope:org:" + org_id)


def org_cap(org_id, bucket):
    return "{%s}:limitrule:%s:%s" % (org_tag(org_id), md5_uuid("limit:org:budget:" + org_id), bucket)


def key_cap(org_id, key_id, bucket):
    return "{%s}:limitrule:%s:credential=%s:%s" % (org_tag(org_id), md5_uuid("limit:key:budget:" + key_id), key_id, bucket)


def bucket_of(year, month):
    """The calendar-month bucket id: m<months since year 0>, UTC (the drill's monthly window)."""
    return "m%d" % (year * 12 + month - 1)


def read_fixture(text):
    f = json.loads(text)
    if not isinstance(f.get("bucket"), str) or not re.fullmatch(r"m\d+", f["bucket"]):
        raise OracleError("fixture: bucket must be m<number>")
    orgs = f.get("orgs") or []
    keys = f.get("keys") or []
    if not orgs or not keys:
        raise OracleError("fixture: no organisations or keys: an empty population proves nothing")
    org_ids = set()
    for o in orgs:
        oid = str(o.get("id", "")).lower()
        if not UUID_RE.match(oid) or oid in org_ids:
            raise OracleError(f"fixture: bad or duplicate organisation id {o.get('id')}")
        org_ids.add(oid)
    key_ids = set()
    for k in keys:
        kid = str(k.get("id", "")).lower()
        if not UUID_RE.match(kid) or kid in key_ids:
            raise OracleError(f"fixture: bad or duplicate key id {k.get('id')}")
        if str(k.get("org", "")).lower() not in org_ids:
            raise OracleError(f"fixture: key {kid} names an organisation the fixture does not declare")
        key_ids.add(kid)
    return {"bucket": f["bucket"],
            "orgs": sorted(org_ids),
            "keys": {str(k["id"]).lower(): {"org": str(k["org"]).lower(), "budgeted": bool(k.get("budgeted", True)),
                                           "label": k.get("label", "")} for k in keys}}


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
        if r["kind"] == "inflight" and not isinstance(r.get("liability_max_micros"), int):
            raise OracleError(f"log line {n}: inflight needs integer liability_max_micros (the stub's contract)")
        r["key_id"] = r["key_id"].lower()
        requests.append(r)
    return requests


def truth(requests, fixture):
    keys = fixture["keys"]
    for r in requests:
        if r["key_id"] not in keys:
            raise OracleError(f"log names key {r['key_id']}, which the fixture does not declare")
    used = {r["key_id"] for r in requests if r["kind"] != "refused"}
    expected = {}
    for kid in sorted(used):
        k = keys[kid]
        expected.setdefault(org_cap(k["org"], fixture["bucket"]), {"org": k["org"], "credential": None})
        if k["budgeted"]:
            expected[key_cap(k["org"], kid, fixture["bucket"])] = {"org": k["org"], "credential": kid}
    if not expected:
        raise OracleError("no expected counter: the log holds no request with a liability")
    out = {}
    for name, e in sorted(expected.items()):
        ack = held = liability = reserved = 0
        n = 0
        for r in requests:
            if keys[r["key_id"]]["org"] != e["org"] or (e["credential"] and e["credential"] != r["key_id"]):
                continue
            if r["kind"] == "ack":
                ack += r["actual_micros"]
            elif r["kind"] == "held":
                held += r["actual_micros"]
            elif r["kind"] == "inflight":
                liability += r["liability_max_micros"]
                reserved += r.get("reserved_micros") or 0
            else:
                continue
            n += 1
        out[name] = {"tag": org_tag(e["org"]), "org": e["org"], "credential": e["credential"], "ack": ack, "held": held,
                     "inflight_liability_max": liability, "inflight_reserved_info": reserved,
                     "lower": ack + held, "upper": ack + held + liability, "requests": n}
    tag_of_key = {kid: org_tag(k["org"]) for kid, k in keys.items()}
    return {"bucket": fixture["bucket"], "counters": out, "tag_of_key": tag_of_key}


def cost_counter_lines(lines):
    """(name, value) for every budget cost counter string in a capture: key, type, pttl, value (tab-separated)."""
    out = []
    for line in lines:
        parts = line.rstrip("\n").split("\t")
        if len(parts) >= 2 and parts[1] == "string" and parts[0].startswith("{") and ":limitrule:" in parts[0]:
            out.append((parts[0], parts[3] if len(parts) > 3 else None))
    return out


def coverage(t, observed_names, allow_absent=()):
    """Exact population: every expected counter observed (unless allowed absent), nothing unexpected, no duplicates."""
    verdicts = []
    seen = {}
    for name in observed_names:
        seen[name] = seen.get(name, 0) + 1
    expected = set(t["counters"])
    for name in sorted(expected):
        if name in seen:
            verdicts.append(("PASS", f"present.{name}", "present", "present"))
        elif name in allow_absent:
            verdicts.append(("SKIP", f"present.{name}", "allowed absent at this stage", "absent"))
        else:
            verdicts.append(("FAIL", f"present.{name}", "present", "absent"))
    for name in sorted(set(seen) - expected):
        verdicts.append(("FAIL", f"unexpected.{name}", "absent", "present"))
    for name, n in sorted(seen.items()):
        if n > 1:
            verdicts.append(("FAIL", f"duplicate.{name}", 1, n))
    for name in sorted(set(allow_absent) - expected):
        verdicts.append(("FAIL", f"allowance_names_no_expected_counter.{name}", "an expected counter", "unknown"))
    return verdicts


def compare(t, live, attested, plus, members, allow_not_member=()):
    if not t.get("counters"):
        raise OracleError("empty truth population")
    if attested is None or members is None:
        raise OracleError("compare needs the attested balances and the epoch memberships")
    verdicts = []

    def check(name, expected, actual):
        verdicts.append(("PASS" if expected == actual else "FAIL", name, expected, actual))

    for name, c in sorted(t["counters"].items()):
        check(f"attested_is_truth_upper.{name}", c["upper"], attested.get(name, "missing"))
        if name not in members:
            if name in allow_not_member and not plus.get(name):
                verdicts.append(("SKIP", f"live_checks.{name}", "explicitly allowed not to be a member at this stage",
                                 "initialized from the attested balance at first use"))
            else:
                verdicts.append(("FAIL", f"member.{name}", "member", "absent"))
            continue
        base = attested.get(name)
        check(f"live_equals_attested_plus_sent.{name}", None if base is None else base + plus.get(name, 0),
              live.get(name, "missing"))
        actual = live.get(name)
        ok = isinstance(actual, int) and actual >= c["lower"]
        verdicts.append(("PASS" if ok else "FAIL", f"live_not_below_truth.{name}", f">={c['lower']}", actual))
    for name in sorted(set(members) - set(t["counters"])):
        verdicts.append(("FAIL", f"unexpected_member.{name}", "absent", "member"))
    for name in sorted(set(plus) - set(t["counters"])):
        verdicts.append(("FAIL", f"plus_names_no_expected_counter.{name}", "an expected counter", "unknown"))
    for name in sorted(set(allow_not_member) - set(t["counters"])):
        verdicts.append(("FAIL", f"allowance_names_no_expected_counter.{name}", "an expected counter", "unknown"))
    return verdicts


def validate_inputs(t, live_rows, attested_rows, member_rows, allow_unexpected_live=()):
    """Review 50, A: the RAW post-restore inputs, before any map or set can hide a duplicate. Every live cost counter,
    attestation row and membership line appears at most once; nothing outside the expected population appears unless
    named by a stage allowance (--allow-unexpected-live); every value is a non-negative integer."""
    verdicts = []
    expected = set(t["counters"])

    def dupes(rows, what):
        seen = {}
        for name, value in rows:
            seen.setdefault(name, []).append(value)
        for name, values in sorted(seen.items()):
            if len(values) > 1:
                kind = "conflicting" if len(set(values)) > 1 else "duplicated"
                verdicts.append(("FAIL", f"{what}_{kind}.{name}", "one record", values))

    for rows, what in ((live_rows, "live"), (attested_rows, "attested"), ([(m, None) for m in member_rows], "member")):
        dupes(rows, what)
        for name, value in rows:
            if what != "member" and (not isinstance(value, int) or value < 0):
                verdicts.append(("FAIL", f"{what}_value_not_a_nonnegative_integer.{name}", "integer >= 0", value))
    for name in sorted({n for n, _ in live_rows} - expected - set(allow_unexpected_live)):
        verdicts.append(("FAIL", f"unexpected_live_counter.{name}", "absent", "present"))
    for name in sorted({n for n, _ in attested_rows} - expected):
        verdicts.append(("FAIL", f"unexpected_attestation.{name}", "absent", "present"))
    for name in sorted(set(allow_unexpected_live) - {n for n, _ in live_rows}):
        verdicts.append(("FAIL", f"allowance_unused.{name}", "present (declared stale)", "absent"))
    return verdicts


def parse_int(text):
    text = text.strip()
    if not text.lstrip("-").isdigit():
        return text
    return int(text)


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    sub = p.add_subparsers(dest="cmd", required=True)
    pt = sub.add_parser("truth")
    pt.add_argument("--fixture", required=True)
    pt.add_argument("--log", required=True)
    pt.add_argument("--observed")
    pt.add_argument("--allow-absent", action="append", default=[])
    pc = sub.add_parser("compare")
    pc.add_argument("--truth", required=True)
    pc.add_argument("--counters", required=True)
    pc.add_argument("--attested", required=True)
    pc.add_argument("--members", required=True)
    pc.add_argument("--plus", action="append", default=[], help="counter=micros sent after reopening")
    pc.add_argument("--allow-not-member", action="append", default=[])
    pc.add_argument("--allow-unexpected-live", action="append", default=[],
                    help="a live counter outside the expected population that this stage declares as retained/stale")
    a = p.parse_args(argv)
    try:
        if a.cmd == "truth":
            with open(a.fixture) as f:
                fixture = read_fixture(f.read())
            with open(a.log) as f:
                requests = read_log(f)
            t = truth(requests, fixture)
            rc = 0
            if a.observed:
                with open(a.observed) as f:
                    names = [n for n, _ in cost_counter_lines(f)]
                t["coverage"] = coverage(t, names, set(a.allow_absent))
                rc = 1 if any(v[0] == "FAIL" for v in t["coverage"]) else 0
            json.dump(t, sys.stdout, indent=1, sort_keys=True)
            print()
            return rc
        with open(a.truth) as f:
            t = json.load(f)
        with open(a.counters) as f:
            live_rows = [(name, parse_int(value or "")) for name, value in cost_counter_lines(f)]
        attested_rows = []
        with open(a.attested) as f:
            for n, line in enumerate(f, 1):
                if not line.strip():
                    continue
                parts = line.rstrip("\n").split("\t")
                if len(parts) != 2:
                    raise OracleError(f"attested line {n}: expected <counter>TAB<micros>")
                attested_rows.append((parts[0], parse_int(parts[1])))
        with open(a.members) as f:
            member_rows = [line.strip() for line in f if line.strip()]
        problems = validate_inputs(t, live_rows, attested_rows, member_rows, a.allow_unexpected_live)
        live = {n: v for n, v in live_rows}
        attested = {n: v for n, v in attested_rows}
        members = set(member_rows)
        plus = {}
        for item in a.plus:
            k, v = item.rsplit("=", 1)
            plus[k] = plus.get(k, 0) + int(v)
        verdicts = problems + compare(t, live, attested, plus, members, set(a.allow_not_member))
        for v in verdicts:
            print("\t".join(str(x) for x in v))
        return 1 if any(v[0] == "FAIL" for v in verdicts) else 0
    except (OracleError, ValueError, KeyError) as e:
        print(f"recovery-oracle: {e}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
