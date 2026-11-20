#!/usr/bin/env python3
"""revoke-accounting.py EVIDENCE REVOKE_RETURNED_MS -> "<200s without exactly one row> <charged refusals> <key-A dispatches
after the revoke returned>" for run-revoke-probe.sh. Exact Decimal money; the provider journal is matched per request id."""
import csv
import json
import os
import sys
from decimal import Decimal


def main(e, revoked_ms):
    rows = list(csv.DictReader(open(os.path.join(e, "usage-events.csv"), newline="")))
    by = {}
    for r in rows:
        by.setdefault(r["client_request_id"], []).append(r)
    clients = [l.strip().split(",") for f in ("a.csv", "b.csv", "c.csv") for l in open(os.path.join(e, f)) if l.strip()]
    served = {c[3] for c in clients if c[2] == "200"}
    bad = [cid for cid in served if len(by.get(cid, [])) != 1]
    charged_refusals = [cid for cid, v in by.items() if cid not in served and not cid.startswith("rv-startup-")
                        and any(Decimal(r["cost_usd"] or "0") > 0 for r in v)]
    late_a = {c[3] for c in clients if c[3].startswith("rv-a-") and int(c[0]) > revoked_ms}
    bodies = [r["request"].get("body", "") for r in json.load(open(os.path.join(e, "provider-requests.json")))["requests"]]
    late_dispatch = sum(1 for b in bodies for cid in late_a if ("revoke probe " + cid + '"') in b)
    print(len(bad), len(charged_refusals), late_dispatch)


if __name__ == "__main__":
    main(sys.argv[1], int(sys.argv[2]))
