#!/usr/bin/env python3
"""Supplemental accounting explanation; never an availability waiver or an endurance verdict.

Input is a sealed normalized export (see clean-refusals-v1.md). Existing reconciler and L1 remain mandatory.
Missing or contradictory evidence fails closed. No historical receipt is read or rewritten.
"""
import argparse
import collections
import json
import uuid

REASONS = {"capacity", "io_saturated", "ring_exhausted", "epoch_create_timeout", "epoch_create_failed",
           "admission_wait_timeout", "admission_wait_full", "admission_cancelled", "admission_closed"}
# Fast-refusal (9 Nov 2026): the reservation manifest's refusal (AdmissionUnrecordedException, pool path) is a clean
# pre-send refusal whose PostgreSQL reservation rows were never written (PREPARE failed); the Redis-side reserve is
# released by abandon() and is the counter reconciler's to verify. Its proof therefore expects NO reservation rows.
MANIFEST_REASONS = {"manifest_unrecorded"}
REASONS = REASONS | MANIFEST_REASONS


def identifier(value):
    if not isinstance(value, str) or str(uuid.UUID(value)) != value:
        raise ValueError("identifier must be a canonical UUID")
    return value


def verify(bundle):
    if bundle.get("schema") != "pointsman.clean-refusal-check.v1":
        raise ValueError("unsupported input schema")
    coverage = bundle["coverage"]
    for key in ("client_complete", "provider_complete", "database_snapshot_after_drain", "evidence_sealed"):
        if coverage.get(key) is not True:
            raise ValueError("required capture coverage missing: " + key)
    names = ("clients", "proofs", "usage", "charges", "reservations", "dispatches", "provider_receipts")
    for name in names:
        if not isinstance(bundle.get(name), list):
            raise ValueError("missing evidence table: " + name)
    violations = []
    clients = {}
    for c in bundle["clients"]:
        rid = identifier(c["request_id"])
        if rid in clients:
            violations.append("duplicate client identity: " + rid)
        if type(c["status"]) is not int or not 100 <= c["status"] <= 599:
            raise ValueError("invalid client status")
        clients[rid] = c
    indexed = {}
    for table in ("proofs", "usage", "charges", "reservations", "dispatches"):
        index = collections.defaultdict(list)
        for row in bundle[table]:
            rid = identifier(row["request_id"])
            if rid not in clients:
                violations.append("unknown request in " + table + ": " + rid)
            index[rid].append(row)
        indexed[table] = index
    # Every provider receipt must have a unique durable dispatch mapping. An unmatched physical send invalidates
    # the global absence proof; we cannot decide which apparently clean refusal might have caused it.
    dispatched = {}
    for d in bundle["dispatches"]:
        did = identifier(d["dispatch_id"])
        if did in dispatched:
            violations.append("duplicate dispatch identity: " + did)
        dispatched[did] = d["request_id"]
    seen_receipts = set()
    for r in bundle["provider_receipts"]:
        did = identifier(r["dispatch_id"])
        if did in seen_receipts or did not in dispatched:
            violations.append("duplicate or unmapped provider receipt: " + did)
        seen_receipts.add(did)
    sequences = set()
    for p in bundle["proofs"]:
        boot = identifier(p["boot"])
        if type(p["sequence"]) is not int or p["sequence"] < 1:
            raise ValueError("invalid evidence sequence")
        key = (boot, p["sequence"])
        if key in sequences:
            violations.append("duplicate evidence sequence")
        sequences.add(key)
    explained, unexplained = [], []
    for rid, c in clients.items():
        proofs = indexed["proofs"][rid]
        usage = indexed["usage"][rid]
        if c["status"] < 400:
            if len(usage) != 1:
                unexplained.append({"request_id": rid, "reason": "served request missing its unique usage row"})
            if proofs:
                violations.append("refusal evidence for served request: " + rid)
            continue
        if usage:
            if proofs:
                violations.append("refusal evidence conflicts with usage: " + rid)
            continue  # Existing reconciler owns failures which have ledger rows.
        reason = None
        if len(proofs) != 1:
            reason = "missing or duplicate clean-refusal evidence"
        else:
            p = proofs[0]
            rules = c.get("expected_reservation_rules")
            rows = indexed["reservations"][rid]
            if (type(p.get("version")) is not int or p["version"] != 1 or p.get("cleanup_returned") is not True
                    or p.get("reason") not in REASONS or p.get("path") not in ("sync", "stream")
                    or type(p.get("status")) is not int or p["status"] != c["status"]):
                reason = "invalid or mismatched typed proof"
            elif c["status"] == 503 and c.get("error_code") != "accounting_unavailable":
                reason = "503 is not an accounting refusal"
            elif c["status"] not in (400, 503):
                reason = "unsupported client outcome"
            elif indexed["dispatches"][rid]:
                reason = "provider obligation contradicts clean refusal"
            elif indexed["charges"][rid]:
                reason = "charge contradicts clean refusal"
            elif not isinstance(rules, list) or not rules or len(set(rules)) != len(rules):
                reason = "expected reservation coverage missing"
            elif p["reason"] in MANIFEST_REASONS:
                if rows:
                    reason = "manifest refusal with reservation rows: not a manifest_unrecorded refusal"
            elif (len(rows) != len(rules) or {r.get("rule_id") for r in rows} != set(rules)
                  or any(r.get("state") != "RELEASED" or r.get("apply_status") != "released"
                         or "settled_micros" not in r
                         or not (r["settled_micros"] is None or type(r["settled_micros"]) is int and r["settled_micros"] == 0)
                         for r in rows)):
                reason = "reservation cleanup missing, duplicated or charged"
        if reason:
            unexplained.append({"request_id": rid, "reason": reason})
        else:
            explained.append(rid)
    # Global contradictions invalidate every absence inference, rather than leaving an apparently approved subset.
    if violations:
        unexplained += [{"request_id": rid, "reason": "capture has global contradictions"} for rid in explained]
        explained = []
    return {"schema": "pointsman.clean-refusal-result.v1", "explained_clean_refusals": sorted(explained),
            "unexplained": unexplained, "violations": violations, "availability_waiver": False,
            "measured_client_failures": sum(c["status"] >= 400 for c in clients.values()),
            "scope": "supplemental explanation only; original accounting checks and L1 still required"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input")
    args = parser.parse_args()
    try:
        with open(args.input) as f:
            result = verify(json.load(f))
    except (ValueError, KeyError, TypeError) as e:
        print(json.dumps({"valid": False, "error": str(e), "availability_waiver": False}))
        return 1
    print(json.dumps(result, indent=2))
    return int(bool(result["unexplained"] or result["violations"]))


if __name__ == "__main__":
    raise SystemExit(main())
