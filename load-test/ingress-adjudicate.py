#!/usr/bin/env python3
"""ingress-adjudicate.py STAGE_DIR NGINX_ACCESS_LOG -> STAGE_DIR/adjudication.json; exit 0 only when nothing is unexplained.

A SEPARATE, REQUEST-LEVEL reassessment of a loopback-ingress run (review 52, P1). The shipped reconciler's verdict is kept
as the original; this never edits it. Every client request in STAGE_DIR/client-outcomes.csv (the FULL population - the
generator's rows and every probe row, nothing filtered by status) is classified with evidence specific to THAT request:

  settled           it has exactly one ledger row (capture/usage_events.csv by client_request_id)
  duplicate         more than one ledger row                                                   -> unexplained
  intake_shed       no row, and the client received the gateway's own typed refusal 503 overloaded (the intake filter
                    answers before identity, admission or dispatch)
  proxy_rejected    no row, client status 413, and nginx's access log line for this request id shows status 413 with
                    no upstream (nginx never forwarded it)
  not_reached       no row, client status 0, and nginx has NO access-log line for this request id (the bytes never
                    completed a request at the proxy - e.g. an idle connection the proxy had already closed)
  unknown_transport no row, client status 0, and nginx DID log it (it may have reached the gateway)   -> unexplained
  unexplained       anything else without a row (including any other 503 or 4xx)                     -> unexplained

A status-0 request is never treated as "not dispatched" because of its status alone, and no blanket 503 exemption exists.
"""
import csv
import json
import os
import sys
from collections import Counter


def main(stage, nginx_log):
    rows = list(csv.DictReader(open(os.path.join(stage, "client-outcomes.csv"), newline="")))
    ledger = Counter(r["client_request_id"] for r in csv.DictReader(open(os.path.join(stage, "capture", "usage_events.csv"), newline="")))
    nginx = {}
    for line in open(nginx_log, errors="replace"):
        line = line.strip()
        if not line.startswith("{"):
            continue
        try:
            e = json.loads(line)
        except ValueError:
            continue
        rid = e.get("request_id") or ""
        if rid:
            nginx.setdefault(rid, []).append(e)
    out, examples = Counter(), {}
    seen = Counter(r["client_request_id"] for r in rows)
    for r in rows:
        cid, status, err = r["client_request_id"], r["http_status"].strip(), (r.get("error_code") or "").strip()
        n = ledger.get(cid, 0)
        if seen[cid] > 1:
            cls = "duplicate_client_identity"
        elif n == 1:
            cls = "settled"
        elif n > 1:
            cls = "duplicate"
        elif status == "503" and err == "overloaded":
            cls = "intake_shed"
        elif status == "413" and any(str(e.get("status")) == "413" and e.get("upstream_status") in ("", "-", None)
                                      for e in nginx.get(cid, [])):
            cls = "proxy_rejected"
        elif status in ("0", "000", "-1") and cid not in nginx and err in ("", "(none)", "connect_failed"):
            cls = "not_reached"
        elif status in ("0", "000", "-1") and cid in nginx:
            cls = "unknown_transport"
        else:
            cls = "unexplained"
        out[cls] += 1
        examples.setdefault(cls, []).append({"id": cid, "status": status, "error": err, "ledger_rows": n,
                                             "nginx": nginx.get(cid, [])[:2]})
    bad = {k: v for k, v in out.items() if k in ("duplicate", "duplicate_client_identity", "unknown_transport", "unexplained")}
    result = {"population": len(rows), "classes": dict(out), "unexplained": bad,
              "examples": {k: v[:20] for k, v in examples.items() if k != "settled"},
              "verdict": "PASS" if not bad and rows else "FAIL"}
    json.dump(result, open(os.path.join(stage, "adjudication.json"), "w"), indent=1)
    print(json.dumps({k: result[k] for k in ("population", "classes", "unexplained", "verdict")}))
    return 0 if result["verdict"] == "PASS" else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1], sys.argv[2]))
