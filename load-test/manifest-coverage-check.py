#!/usr/bin/env python3
"""THE IN-LINE MANIFEST COVERAGE CHECK, at the level of request identities, after the drain.

The first in-line gate compared a cumulative SETTLED count (warmup rows included, the last 30 s sample, no cap
multiplier) against the measured request count and required timer NAMES to be present. Neither establishes
coverage: a count can be met by the warmup alone, and a timer name is present from start-up whether or not the
window exercised it. This check joins identities instead:

    client-outcomes.csv (phase MEASURED)  -> usage_events.client_request_id -> request_id
                                          -> counter_reservation rows (one per cost cap, the expected multiplicity)
                                          -> usage_charges rows (exactly one per settled reservation)

and requires, for every measured request the gateway SERVED (ledger status 200): exactly CAPS reservation rows, every
one SETTLED, exactly one charge each, all charges under one settlement event; for every measured request it did NOT
serve: no row left PREPARED/ADMITTED/UNKNOWN. Across the whole table after the drain: no row of any phase left
undrained, no reservation charged twice, both replicas present among the measured rows, and a POSITIVE delta of the
settle timer's count over the measured window on every replica.

ACCOUNTING AGREEMENT (review of the first identity-level version, which established presence and multiplicity only):
every charge's micros equal its ledger row's cost in micros (cost_usd x 10^6, half-up), and a settled row's
settled_micros equal them too; a request's reservation rows name DISTINCT counter keys, and every served request names
the SAME set of counter keys (the profile's caps); a charge's counter key, rule id, bucket id and generation equal its
reservation row's, and its event id equals the ledger row's event id, which is the request id (the stable settlement
identity); every reservation row belongs to a ledger request (ownership) and every charge to a reservation row (no
orphans); two charges of one reservation with different micros are a payload conflict, not merely a duplicate.

Exit 0 and the line COVERAGE PASS only when every requirement holds; otherwise COVERAGE FAIL with the reasons, exit 1.
Inputs: <stage dir> holding client-outcomes.csv, capture/{usage_events,counter_reservation,usage_charges}.csv and
harness/inline-samples.txt. Self-tested by gate-selftest.sh with fixtures that must each FAIL (warmup-only rows, zero
timer delta, one inactive replica, missing counter rows, duplicate charges, incomplete drain, a wrong charge amount, a
charge on the wrong counter, a wrong generation, two rows naming one counter, an orphan charge, an event id that is not
the request's, a reservation row owned by no ledger request, a differing counter set, conflicting duplicate charges)
and one that must pass.
"""
import argparse, csv, os, re, sys
from collections import Counter, defaultdict

UNDRAINED = {"PREPARED", "ADMITTED", "UNKNOWN"}
DONE = {"SETTLED", "REFUSED", "RELEASED"}


def micros(cost_usd):
    """cost_usd (a decimal string) -> micros, half-up: the engine's toMicros."""
    from decimal import Decimal, ROUND_HALF_UP
    return int((Decimal(cost_usd or "0") * 1_000_000).quantize(Decimal(1), rounding=ROUND_HALF_UP))


def read_csv(path):
    if not os.path.exists(path):
        return None
    with open(path, newline="") as f:
        return list(csv.DictReader(f))


def timer_deltas(path, tx="settle"):
    """Per replica port: (first count, last count) of pointsman_budget_manifest_seconds_count{tx=...} over the samples."""
    if not os.path.exists(path):
        return {}
    pat = re.compile(r'^(\d+) pointsman_budget_manifest_seconds_count\{tx="%s"\} (\d+(?:\.\d+)?)' % re.escape(tx))
    first, last = {}, {}
    with open(path) as f:
        for line in f:
            m = pat.match(line.strip())
            if not m:
                continue
            port, count = m.group(1), int(float(m.group(2)))
            first.setdefault(port, count)
            last[port] = count
    return {p: (first[p], last[p]) for p in first}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("stage")
    ap.add_argument("--caps", type=int, default=2, help="cost caps per request in this profile = expected reservation rows")
    ap.add_argument("--replicas", type=int, default=2)
    ap.add_argument("--samples", default=None)
    a = ap.parse_args()
    S = a.stage
    samples = a.samples or os.path.join(S, "harness", "inline-samples.txt")
    reasons = []
    out = []

    outcomes = read_csv(os.path.join(S, "client-outcomes.csv")) or []
    events = read_csv(os.path.join(S, "capture", "usage_events.csv"))
    rsv = read_csv(os.path.join(S, "capture", "counter_reservation.csv"))
    charges = read_csv(os.path.join(S, "capture", "usage_charges.csv"))
    for name, rows in (("usage_events", events), ("counter_reservation", rsv), ("usage_charges", charges)):
        if rows is None:
            reasons.append(f"capture/{name}.csv absent")
    if reasons:
        finish(out, reasons)

    measured = [r for r in outcomes if r.get("phase") == "MEASURED"]
    warm = sum(1 for r in outcomes if r.get("phase") == "WARMUP")
    out.append(f"client outcomes: {len(measured)} MEASURED, {warm} WARMUP")
    if not measured:
        reasons.append("no MEASURED client requests - warmup rows cannot establish coverage")

    ledger = {}
    ledger_by_request = {}
    for e in events:
        cid = e.get("client_request_id") or ""
        if cid:
            ledger[cid] = e
        if e.get("request_id"):
            ledger_by_request[e["request_id"]] = e
    by_req = defaultdict(list)
    rsv_by_id = {}
    for r in rsv:
        if r.get("instance_id") == "seed":
            continue
        by_req[r["request_id"]].append(r)
        rsv_by_id[r["counter_reservation_id"]] = r
    charges_by_rsv = defaultdict(list)
    for c in charges:
        charges_by_rsv[c["counter_reservation_id"]].append(c)

    missing_ledger = missing_rows = extra_rows = not_settled = uncharged = dup_charge = split_event = 0
    unserved_undrained = 0
    wrong_amount = wrong_settled = wrong_counter = wrong_generation = wrong_event = same_counter = 0
    counter_sets = Counter()
    served = 0
    multiplicity = Counter()
    replicas_served = Counter()
    for m in measured:
        e = ledger.get(m["client_request_id"])
        if e is None:
            missing_ledger += 1
            continue
        rows = by_req.get(e["request_id"], [])
        expected_micros = micros(e.get("cost_usd"))
        # Every charge of every measured request - served or not - equals its ledger row's cost, in micros.
        for r in rows:
            for c in charges_by_rsv.get(r["counter_reservation_id"], []):
                if int(c["micros"]) != expected_micros:
                    wrong_amount += 1
                if c["event_id"] != e.get("event_id") or c["event_id"] != e["request_id"]:
                    wrong_event += 1
                if (c["counter_key"] != r["counter_key"] or c["rule_id"] != r["rule_id"] or c["bucket_id"] != r["bucket_id"]):
                    wrong_counter += 1
                if c["generation"] != r["generation"]:
                    wrong_generation += 1
            if r["state"] == "SETTLED" and r.get("settled_micros") not in ("", None) and int(r["settled_micros"]) != expected_micros:
                wrong_settled += 1
        keys = [r["counter_key"] for r in rows]
        if len(set(keys)) != len(keys):
            same_counter += 1
        if e.get("status") == "200":
            served += 1
            multiplicity[len(rows)] += 1
            counter_sets[tuple(sorted(set(keys)))] += 1
            if len(rows) < a.caps:
                missing_rows += 1
            elif len(rows) > a.caps:
                extra_rows += 1
            events_seen = set()
            for r in rows:
                replicas_served[r["instance_id"]] += 1
                if r["state"] != "SETTLED":
                    not_settled += 1
                ch = charges_by_rsv.get(r["counter_reservation_id"], [])
                if len(ch) == 0 and r["state"] == "SETTLED":
                    uncharged += 1
                elif len(ch) > 1:
                    dup_charge += 1
                for c in ch:
                    events_seen.add(c["event_id"])
            if len(events_seen) > 1:
                split_event += 1
        else:
            for r in rows:
                if r["state"] in UNDRAINED:
                    unserved_undrained += 1

    out.append(f"measured served requests: {served}; reservation rows per served request: "
               + ", ".join(f"{n}x{k}" for k, n in sorted(multiplicity.items())) + f" (expected {a.caps} per request)")
    out.append(f"measured rows by replica: " + ", ".join(f"{k}={v}" for k, v in sorted(replicas_served.items())))
    if missing_ledger:
        reasons.append(f"{missing_ledger} measured request(s) have no ledger row (no request identity to check)")
    if missing_rows:
        reasons.append(f"{missing_rows} served measured request(s) have fewer than {a.caps} reservation rows")
    if extra_rows:
        reasons.append(f"{extra_rows} served measured request(s) have more than {a.caps} reservation rows")
    if not_settled:
        reasons.append(f"{not_settled} reservation row(s) of served measured requests are not SETTLED after the drain")
    if uncharged:
        reasons.append(f"{uncharged} SETTLED reservation row(s) of served measured requests have no charge")
    if dup_charge:
        reasons.append(f"{dup_charge} reservation row(s) of served measured requests are charged more than once")
    if split_event:
        reasons.append(f"{split_event} served measured request(s) were settled under more than one event id")
    if wrong_amount:
        reasons.append(f"{wrong_amount} charge(s) of measured requests differ from their ledger row's cost in micros")
    if wrong_settled:
        reasons.append(f"{wrong_settled} SETTLED row(s) of measured requests carry settled_micros that differ from the ledger cost")
    if wrong_event:
        reasons.append(f"{wrong_event} charge(s) of measured requests carry an event id that is not the request's stable settlement identity")
    if wrong_counter:
        reasons.append(f"{wrong_counter} charge(s) of measured requests name a counter, rule or bucket other than their reservation row's")
    if wrong_generation:
        reasons.append(f"{wrong_generation} charge(s) of measured requests carry a generation other than their reservation row's")
    if same_counter:
        reasons.append(f"{same_counter} measured request(s) have two reservation rows naming the same counter")
    if len(counter_sets) > 1:
        reasons.append("served measured requests name more than one set of counters: "
                       + "; ".join(f"{n}x{list(k)}" for k, n in counter_sets.most_common()))
    elif counter_sets and len(next(iter(counter_sets))) != a.caps:
        reasons.append(f"served measured requests name {len(next(iter(counter_sets)))} distinct counter(s); {a.caps} expected")
    if unserved_undrained:
        reasons.append(f"{unserved_undrained} reservation row(s) of unserved measured requests are still PREPARED/ADMITTED/UNKNOWN")
    active = [k for k, v in replicas_served.items() if v > 0]
    if len(active) < a.replicas:
        reasons.append(f"only {len(active)} replica(s) wrote measured reservation rows; {a.replicas} required")

    # The whole table after the drain, every phase.
    undrained_all = Counter(r["state"] for r in rsv if r.get("instance_id") != "seed" and r["state"] in UNDRAINED)
    # a RELEASED row is the release's intent until its store outcome is recorded (gate 2, 25 September 2026)
    for r in rsv:
        status = r.get("apply_status") or ""
        if r.get("instance_id") != "seed" and r["state"] == "RELEASED" and (status == "release_pending" or status.startswith("reserve_unresolved:")):
            undrained_all["RELEASED(" + status.split(":")[0] + ")"] += 1
    final = Counter(r["state"] for r in rsv if r.get("instance_id") != "seed")
    out.append("final reservation rows after the drain (non-seed): " + (", ".join(f"{k}={v}" for k, v in sorted(final.items())) or "none"))
    if undrained_all:
        reasons.append("rows left undrained across all phases: " + ", ".join(f"{k}={v}" for k, v in sorted(undrained_all.items())))
    dup_all = sum(1 for k, v in charges_by_rsv.items() if len(v) > 1)
    conflicting = sum(1 for k, v in charges_by_rsv.items() if len({c["micros"] for c in v}) > 1)
    orphan_charges = sum(1 for k in charges_by_rsv if k not in rsv_by_id)
    orphan_rows = sum(1 for r in rsv if r.get("instance_id") != "seed" and r["request_id"] not in ledger_by_request)
    out.append(f"charges: {len(charges)} rows over {len(charges_by_rsv)} reservations; charged more than once: {dup_all};"
               f" conflicting: {conflicting}; orphan charges: {orphan_charges}; reservation rows owned by no ledger request: {orphan_rows}")
    if dup_all:
        reasons.append(f"{dup_all} reservation(s) charged more than once in the whole table")
    if conflicting:
        reasons.append(f"{conflicting} reservation(s) carry conflicting duplicate charges (different micros)")
    if orphan_charges:
        reasons.append(f"{orphan_charges} charge(s) reference no reservation row (orphans)")
    if orphan_rows:
        reasons.append(f"{orphan_rows} reservation row(s) belong to no ledger request (ownership)")
    unknown_states = {r["state"] for r in rsv} - UNDRAINED - DONE
    if unknown_states:
        reasons.append(f"unknown reservation states: {sorted(unknown_states)}")

    deltas = timer_deltas(samples)
    if not deltas:
        reasons.append("no settle timer samples for any replica over the measured window")
    else:
        out.append("settle timer count over the window: " + ", ".join(f"{p} {f}->{l} (+{l - f})" for p, (f, l) in sorted(deltas.items())))
        if len(deltas) < a.replicas:
            reasons.append(f"settle timer sampled on {len(deltas)} replica(s); {a.replicas} required")
        for p, (f, l) in sorted(deltas.items()):
            if l - f <= 0:
                reasons.append(f"replica {p}: settle timer count did not grow over the measured window (+{l - f})")
    finish(out, reasons)


def finish(out, reasons):
    for line in out:
        print("coverage: " + line)
    if reasons:
        print("COVERAGE FAIL " + "; ".join(reasons))
        sys.exit(1)
    print("COVERAGE PASS")
    sys.exit(0)


if __name__ == "__main__":
    main()
