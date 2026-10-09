#!/usr/bin/env python3
"""ingress-judge.py OBSERVATIONS.json OUT.json -> exit 0 PASS | 1 FAIL | 2 INCOMPLETE | 3 checker error.

THE COMBINED INGRESS GATE (batch 55, review 54 F1). It replaces ingress-adjudicate.py as the accounting gate of
run-loopback-ingress.sh; the adjudicator is kept unchanged so that batch 53's recorded verdicts stay reproducible.

Review 54 showed the adjudicator passing three false cases: a status-0 client with an EMPTY proxy log (absence of a
log line was taken as proof the request never arrived), a client "503 overloaded" whose proxy line says upstream 200,
and an extra, unclaimed ledger row (the loop started from the clients, so nothing looked at the other direction). The
run gate also accepted the reconciler whenever its VIOLATIONS summed to zero, whatever its UNEXPLAINED section said.

What this checker requires instead, all from one observations manifest written by the run (schema below):

 COVERAGE  every observation source is named, sealed (sha256 at collection) and re-hashed here; every collector
           recorded its exit; the proxy log is bracketed by a start and an end sentinel request the run sent through
           the same TLS listener (the first and the last access records), the proxy container did not restart, and
           every non-JSON line is a KNOWN non-data line; the generator's own count of offered requests equals its
           outcome rows and its phase rows; every probe intent has exactly one outcome; the store capture says
           COMPLETE; the provider journal returned every entry it holds. A missing or unsealed source makes the
           verdict INCOMPLETE - never a count of zero.
 BOTH WAYS client <-> ledger (client_request_id), ledger <-> dispatch (request_id), dispatch <-> provider receipt
           (X-Pointsman-Dispatch-Id), proxy <-> client (request id). An identity present on one side only fails,
           whichever side it is on. Duplicates fail in every population.
 AGREEMENT a client that received an HTTP status has exactly one proxy record with the same status; a ledger row's
           status and error type equal the client's; a typed refusal is checked against ITS path:
             intake shed (503 overloaded)  proxy forwarded it and the gateway answered 503, no ledger row, no
                                           dispatch, no receipt; the count equals gateway_intake_shed_total's delta
             refusal after admission       one ledger row with that status, no attempt, zero cost, and every
                                           reservation the request made RELEASED (store release confirmed) or
                                           REFUSED - never left ADMITTED/PREPARED/UNKNOWN
             proxy rejection (413)         proxy status 413 with no upstream, no ledger row, no dispatch
 UNKNOWN   a status 0/-1 request with no ledger row is UNKNOWN unless the CLIENT recorded that no request byte was
           written (generator stage connect / not_acquired; probe bytes_sent 0) AND the proxy has no record of it. A
           timeout, a reset or a missing log line is not that evidence. Sent-then-cancelled requests were sent: they
           need their ledger row.
 RECONCILER every VIOLATION count must be zero, and EVERY UNEXPLAINED category is examined: an entry passes only when
           its category is client_request_without_settlement AND that request is individually proven here (proxy
           rejection, intake shed, proven not-sent). A category listing fewer keys than its count cannot be checked
           key by key and is INCOMPLETE. Its original verdict is reported unchanged.

Observations manifest (schema "pointsman.ingress-observations/v1"); paths are relative to the manifest's directory:
  run_id, generator_run_id, probe_tag
  sealed                {relative path: sha256 recorded at collection}
  clients               generator_outcomes, generator_phases, generator_diagnostics, generator_summary,
                        probe_outcomes, probe_intents, probe_transport
  ledger                capture_manifest, usage_events, provider_dispatches, counter_reservation
  receipts              path, collector_exit
  proxy                 path, collector_exit, running_at_collection, restart_count, start_sentinel, end_sentinel
  reconciler            report, exit
  shed_counter          before, after   (gateway_intake_shed_total scraped before and after all traffic)
"""
import csv
import hashlib
import json
import os
import re
import sys
from collections import Counter, defaultdict

SCHEMA = "pointsman.ingress-observations/v1"
CLIENT_COLUMNS = ["client_request_id", "cohort", "phase", "replica", "started_at_ms", "latency_ms", "http_status",
                  "error_code", "id_echoed", "cache_header", "stream_chunks", "stream_done", "cancelled", "prompt_chars"]
LEDGER_REQUIRED = {"client_request_id", "request_id", "status", "error_type", "attempt_id", "cost_usd", "cache_hit"}
DISPATCH_REQUIRED = {"dispatch_id", "request_id", "outcome", "http_status"}
RESERVATION_REQUIRED = {"counter_reservation_id", "request_id", "state", "apply_status"}
PROXY_FIELDS = {"request_id": str, "status": int, "upstream_status": str}
# Lines the nginx image prints that are not access records. Anything else that is not a JSON object is DAMAGE.
KNOWN_NON_DATA = [re.compile(p) for p in (
    r"^/docker-entrypoint\.sh: ", r"^\d+-[a-z0-9-]+\.(sh|envsh): ", r"^\d{4}/\d\d/\d\d \d\d:\d\d:\d\d \[(notice|info)\] ",
    # nginx's own record of a 413 it answered itself (the matching access record is judged as proxy_rejected);
    # every other [warn]/[error] line is unexplained, not ignored
    r"^\d{4}/\d\d/\d\d \d\d:\d\d:\d\d \[error\] \d+#\d+: \*\d+ client intended to send too large body: \d+ bytes,",
    r"^$")]
NOT_SENT_STAGES = {"connect", "not_acquired"}          # generator diagnostics: no request byte was written
TERMINAL_RESERVATION = {"SETTLED", "REFUSED", "RELEASED"}
DISPATCH_NOT_SENT = {"NOT_SENT"}
DISPATCH_SENT_ANSWERED = {"OBSERVED", "ESTIMATED", "ERROR_RESPONSE"}


class Judgement:
    def __init__(self):
        self.pre_coverage = 0       # setup records before the start sentinel (reported, never counted as clients)
        self.pre_coverage_ids = []
        self.findings = []          # (severity, check, detail)
        self.classes = Counter()
        self.examples = defaultdict(list)

    def fail(self, check, detail):
        self.findings.append(("FAIL", check, detail))

    def incomplete(self, check, detail):
        self.findings.append(("INCOMPLETE", check, detail))

    def classify(self, cls, cid, detail=None):
        self.classes[cls] += 1
        if len(self.examples[cls]) < 20:
            self.examples[cls].append({"id": cid, **(detail or {})})

    def verdict(self):
        sev = {s for s, _, _ in self.findings}
        return "FAIL" if "FAIL" in sev else "INCOMPLETE" if "INCOMPLETE" in sev else "PASS"


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def read_csv(j, base, rel, required, label, exact=None):
    """Rows of a sealed CSV, or None (recorded as INCOMPLETE) when it is absent; a wrong header is damage."""
    if not rel:
        j.incomplete(label + ".absent", "no %s observation in the manifest" % label)
        return None
    path = os.path.join(base, rel)
    if not os.path.isfile(path):
        j.incomplete(label + ".absent", "%s not found: %s" % (label, rel))
        return None
    with open(path, newline="", errors="strict") as f:
        reader = csv.reader(f)
        try:
            header = next(reader)
        except StopIteration:
            j.fail(label + ".empty", "%s has no header (truncated or empty)" % rel)
            return None
        if exact is not None and header != exact:
            j.fail(label + ".header", "%s header %s != %s" % (rel, header, exact))
            return None
        missing = required - set(header)
        if missing:
            j.fail(label + ".header", "%s lacks columns %s" % (rel, sorted(missing)))
            return None
        rows = []
        for n, rec in enumerate(reader, start=2):
            if len(rec) != len(header):
                j.fail(label + ".malformed_row", "%s line %d has %d fields, header %d" % (rel, n, len(rec), len(header)))
                continue
            rows.append(dict(zip(header, rec)))
    return rows


def check_seals(j, base, m):
    sealed = m.get("sealed") or {}
    named = set()
    for section in ("clients", "ledger", "receipts", "proxy", "reconciler"):
        for k, v in (m.get(section) or {}).items():
            if isinstance(v, str) and k in ("generator_outcomes", "generator_phases", "generator_diagnostics",
                                            "generator_summary", "probe_outcomes", "probe_intents", "probe_transport",
                                            "capture_manifest", "usage_events", "provider_dispatches",
                                            "counter_reservation", "path", "report"):
                named.add(v)
    for rel in sorted(named):
        if rel not in sealed:
            j.incomplete("seal.missing", "%s was not sealed at collection" % rel)
            continue
        p = os.path.join(base, rel)
        if not os.path.isfile(p):
            j.incomplete("seal.file_absent", rel)
        elif sha256(p) != sealed[rel]:
            j.fail("seal.mismatch", "%s does not match the hash recorded at collection" % rel)


def load_clients(j, base, m):
    c = m.get("clients") or {}
    gen = read_csv(j, base, c.get("generator_outcomes"), set(CLIENT_COLUMNS), "clients.generator", exact=CLIENT_COLUMNS)
    probes = read_csv(j, base, c.get("probe_outcomes"), set(CLIENT_COLUMNS), "clients.probe", exact=CLIENT_COLUMNS)
    phases = read_csv(j, base, c.get("generator_phases"), {"client_request_id"}, "clients.phases")
    summary_rel = c.get("generator_summary")
    if gen is not None and phases is not None:
        if summary_rel and os.path.isfile(os.path.join(base, summary_rel)):
            s = json.load(open(os.path.join(base, summary_rel)))
            offered = sum((s.get("offered_by_phase") or {}).values())
            if s.get("generator_errors") or (s.get("outcome_classes") or {}).get("generator_error"):
                j.incomplete("clients.generator_errors", "the generator lost outcomes to its own errors: %s"
                             % (s.get("generator_errors") or s.get("outcome_classes")))
            if offered != len(gen) or offered != len(phases):
                j.incomplete("clients.generator_coverage", "offered %d, outcome rows %d, phase rows %d"
                             % (offered, len(gen), len(phases)))
            if s.get("run_id") != m.get("generator_run_id"):
                j.fail("clients.run_identity", "summary run_id %r != manifest %r" % (s.get("run_id"), m.get("generator_run_id")))
        else:
            j.incomplete("clients.generator_summary", "generator summary absent: offered count unknown")
        if {r["client_request_id"] for r in gen} != {r["client_request_id"] for r in phases}:
            j.fail("clients.generator_files_disagree", "outcome and phase files name different requests")
    stage = {}
    diag_rel = c.get("generator_diagnostics")
    if diag_rel and os.path.isfile(os.path.join(base, diag_rel)):
        for n, line in enumerate(open(os.path.join(base, diag_rel)), start=1):
            if not line.strip():
                continue
            try:
                d = json.loads(line)
                stage[d["client_request_id"]] = d.get("stage")
            except (ValueError, KeyError):
                j.fail("clients.diagnostics_damaged", "%s line %d" % (diag_rel, n))
    else:
        j.incomplete("clients.generator_diagnostics", "no transport-stage diagnostics: no status-0 row can be proven unsent")
    sent_bytes = {}
    pt = c.get("probe_transport")
    if pt and os.path.isfile(os.path.join(base, pt)):
        for r in read_csv(j, base, pt, {"client_request_id", "bytes_sent"}, "clients.probe_transport") or []:
            sent_bytes[r["client_request_id"]] = r["bytes_sent"]
    intents_rel = c.get("probe_intents")
    if probes is not None:
        if intents_rel and os.path.isfile(os.path.join(base, intents_rel)):
            intents = [l.strip() for l in open(os.path.join(base, intents_rel)) if l.strip()]
            got = Counter(r["client_request_id"] for r in probes)
            for i in set(intents) - set(got):
                j.incomplete("clients.probe_outcome_missing", i)
            for i in set(got) - set(intents):
                j.fail("clients.probe_without_intent", i)
        else:
            j.incomplete("clients.probe_intents", "no probe intent record: a probe whose outcome was lost is invisible")
    rows = (gen or []) + (probes or [])
    if m.get("generator_run_id"):
        for r in gen or []:
            if m["generator_run_id"] not in r["client_request_id"]:
                j.fail("clients.foreign_identity", r["client_request_id"])
    return rows, stage, sent_bytes


def load_proxy(j, base, m):
    p = m.get("proxy") or {}
    rel = p.get("path")
    if not rel or not os.path.isfile(os.path.join(base, rel)):
        j.incomplete("proxy.absent", "no proxy access log: no request's arrival can be judged")
        return None
    if p.get("collector_exit") != 0:
        j.incomplete("proxy.collector", "proxy log collector exit %r" % p.get("collector_exit"))
    if p.get("running_at_collection") is not True or p.get("restart_count") != 0:
        j.incomplete("proxy.container", "proxy not running at collection or restarted (%r, %r): log may be partial"
                     % (p.get("running_at_collection"), p.get("restart_count")))
    records = []
    for n, raw in enumerate(open(os.path.join(base, rel), errors="replace"), start=1):
        line = raw.rstrip("\n")
        if line.startswith("{"):
            try:
                e = json.loads(line)
                for k, t in PROXY_FIELDS.items():
                    if not isinstance(e.get(k), t):
                        raise ValueError(k)
                records.append(e)
            except ValueError as err:
                j.fail("proxy.damaged_record", "line %d (%s)" % (n, err))
        elif not any(rx.search(line) for rx in KNOWN_NON_DATA):
            j.fail("proxy.unknown_line", "line %d: %s" % (n, line[:120]))
    start, end = p.get("start_sentinel"), p.get("end_sentinel")
    if not start or not end:
        j.incomplete("proxy.sentinels", "no coverage sentinels declared")
    else:
        ids = [e["request_id"] for e in records]
        if ids.count(start) != 1:
            j.incomplete("proxy.start_sentinel", "the start sentinel is not in the access log exactly once")
        if not ids or ids[-1] != end or ids.count(end) != 1:
            j.incomplete("proxy.end_sentinel", "the last access record is not the single end sentinel (truncated or early EOF)")
        if start in ids:
            # records before the start sentinel are the run's own setup (the TLS health check carries no request id);
            # coverage begins at the sentinel, so a CLIENT request found before it is a contradiction, never ignored
            pre = records[:ids.index(start)]
            if pre:
                j.pre_coverage = len(pre)
            j.pre_coverage_ids = [e["request_id"] for e in pre if e["request_id"]]
            records = records[ids.index(start) + 1:]
        records = [e for e in records if e["request_id"] != end]
    return records


def load_receipts(j, base, m):
    r = m.get("receipts") or {}
    rel = r.get("path")
    if not rel or not os.path.isfile(os.path.join(base, rel)):
        j.incomplete("receipts.absent", "no provider receipts: provider-side dispatch cannot be confirmed or excluded")
        return None
    if r.get("collector_exit") != 0:
        j.incomplete("receipts.collector", "receipt collector exit %r" % r.get("collector_exit"))
    try:
        doc = json.load(open(os.path.join(base, rel)))
    except ValueError:
        j.fail("receipts.damaged", rel)
        return None
    if doc.get("requestJournalDisabled"):
        j.incomplete("receipts.journal_disabled", rel)
        return None
    reqs = doc.get("requests")
    total = (doc.get("meta") or {}).get("total")
    if not isinstance(reqs, list) or not isinstance(total, int) or len(reqs) != total:
        j.incomplete("receipts.partial", "returned %s of %s" % (len(reqs) if isinstance(reqs, list) else None, total))
        return None
    out = []
    for q in reqs:
        req = q.get("request") or {}
        hdr = {k.lower(): v for k, v in (req.get("headers") or {}).items()}
        did = hdr.get("x-pointsman-dispatch-id")
        if isinstance(did, list):
            did = did[0] if len(did) == 1 else None
        out.append({"dispatch_id": did, "url": req.get("url")})
    return out


def parse_reconciler(j, base, m):
    r = m.get("reconciler") or {}
    rel = r.get("report")
    if not rel or not os.path.isfile(os.path.join(base, rel)):
        j.incomplete("reconciler.absent", "no reconciliation report")
        return None
    if r.get("exit") not in (0, 30):
        j.incomplete("reconciler.exit", "reconciler exit %r (0 reconciled, 30 judged with findings)" % r.get("exit"))
    text = open(os.path.join(base, rel)).read()
    if "INPUTS MISSING OR MALFORMED" in text:
        j.incomplete("reconciler.inputs", "the reconciler reports missing or malformed inputs")
    if "provider receipts are MANDATORY" not in text:
        j.incomplete("reconciler.receipts_not_required", "the reconciler did not require provider receipts")
    verdict = re.search(r"^VERDICT (.+)$", text, re.M)
    sections, level, cat = {}, None, None
    for line in text.splitlines():
        if line in ("VIOLATIONS", "UNEXPLAINEDS", "NOTES"):
            level = line[:-1]; sections[level] = {}; continue
        if level is None:
            continue
        if not line.strip():
            level, cat = None, None          # a blank line closes the section
            continue
        mm = re.match(r"^  ([a-z0-9_]+)\s+(\d+)$", line)
        if mm:
            cat = mm.group(1); sections[level][cat] = {"count": int(mm.group(2)), "keys": [], "more": 0}; continue
        mk = re.match(r"^      \.\.\. (\d+) more$", line)
        if mk and cat:
            sections[level][cat]["more"] = int(mk.group(1)); continue
        if line.startswith("      ") and cat:
            sections[level][cat]["keys"].append(line.strip().split(" ")[0])
    if "VIOLATION" not in sections or "UNEXPLAINED" not in sections:
        j.fail("reconciler.unparseable", "VIOLATIONS/UNEXPLAINEDS sections not found")
        return None
    return {"verdict": verdict.group(1) if verdict else None, "sections": sections}


def judge(manifest_path):
    j = Judgement()
    base = os.path.dirname(os.path.abspath(manifest_path))
    try:
        m = json.load(open(manifest_path))
    except (OSError, ValueError) as e:
        j.incomplete("manifest.unreadable", str(e))
        return j, {}
    if m.get("schema") != SCHEMA:
        j.fail("manifest.schema", "schema %r" % m.get("schema"))
        return j, m
    if not m.get("run_id") or not m.get("generator_run_id"):
        j.incomplete("manifest.identity", "run identity missing")
    check_seals(j, base, m)
    clients, stage, sent_bytes = load_clients(j, base, m)
    L = m.get("ledger") or {}
    cm = L.get("capture_manifest")
    if not cm or not os.path.isfile(os.path.join(base, cm)) or "capture status: COMPLETE" not in open(os.path.join(base, cm)).read():
        j.incomplete("ledger.capture_not_complete", "the store capture is absent or not COMPLETE")
    ledger = read_csv(j, base, L.get("usage_events"), LEDGER_REQUIRED, "ledger.usage_events")
    dispatches = read_csv(j, base, L.get("provider_dispatches"), DISPATCH_REQUIRED, "ledger.provider_dispatches")
    reservations = read_csv(j, base, L.get("counter_reservation"), RESERVATION_REQUIRED, "ledger.counter_reservation")
    receipts = load_receipts(j, base, m)
    proxy = load_proxy(j, base, m)
    recon = parse_reconciler(j, base, m)

    # ---- populations, both directions -------------------------------------------------------------------------
    cids = Counter(r["client_request_id"] for r in clients)
    for rid in j.pre_coverage_ids:
        if rid in cids:
            j.fail("proxy.client_before_coverage_start", "%s was logged before the start sentinel" % rid)
    for cid, n in cids.items():
        if n > 1:
            j.fail("clients.duplicate_identity", "%s x%d" % (cid, n))
    by_client = defaultdict(list)
    by_request = {}
    for r in ledger or []:
        cid = r["client_request_id"]
        if not cid:
            j.fail("ledger.unidentified_row", "ledger row request_id=%s has no client id" % r["request_id"])
            continue
        by_client[cid].append(r)
        if r["request_id"] in by_request:
            j.fail("ledger.duplicate_request_id", r["request_id"])
        by_request[r["request_id"]] = r
        if cid not in cids:
            j.fail("ledger.row_without_client", "%s (request %s): a ledger row no client request accounts for" % (cid, r["request_id"]))
    disp_by_req = defaultdict(list)
    disp_ids = Counter()
    for d in dispatches or []:
        disp_ids[d["dispatch_id"]] += 1
        disp_by_req[d["request_id"]].append(d)
        if ledger is not None and d["request_id"] not in by_request:
            j.fail("dispatch.without_ledger_row", "dispatch %s names request %s with no ledger row" % (d["dispatch_id"], d["request_id"]))
    for did, n in disp_ids.items():
        if n > 1:
            j.fail("dispatch.duplicate", did)
    if ledger is not None and dispatches is not None:
        for r in ledger:
            if r["attempt_id"] and r["attempt_id"] not in disp_ids:
                j.fail("ledger.attempt_without_dispatch", "%s names attempt %s" % (r["client_request_id"], r["attempt_id"]))
    receipt_by_dispatch = Counter()
    if receipts is not None:
        for q in receipts:
            if not q["dispatch_id"]:
                j.fail("receipts.unattributed_provider_call", "a provider request with no dispatch id: %s" % q["url"])
                continue
            receipt_by_dispatch[q["dispatch_id"]] += 1
            if dispatches is not None and q["dispatch_id"] not in disp_ids:
                j.fail("receipts.without_dispatch", q["dispatch_id"])
        for did, n in receipt_by_dispatch.items():
            if n > 1:
                j.fail("receipts.duplicate", "%s x%d" % (did, n))
        for d in dispatches or []:
            got = receipt_by_dispatch.get(d["dispatch_id"], 0)
            if d["outcome"] in DISPATCH_NOT_SENT and got:
                j.fail("receipts.not_sent_but_received", d["dispatch_id"])
            if d["outcome"] in DISPATCH_SENT_ANSWERED and not got:
                j.fail("receipts.answered_dispatch_missing_receipt", d["dispatch_id"])
    proxy_by = defaultdict(list)
    if proxy is not None:
        for e in proxy:
            rid = e["request_id"]
            if not rid:
                j.fail("proxy.record_without_request_id", json.dumps(e)[:160])
                continue
            proxy_by[rid].append(e)
            if rid not in cids:
                j.fail("proxy.record_without_client", rid)
        for rid, es in proxy_by.items():
            if len(es) > 1:
                j.fail("proxy.duplicate_record", "%s x%d" % (rid, len(es)))
    res_by_req = defaultdict(list)
    for x in reservations or []:
        res_by_req[x["request_id"]].append(x)
        if x["state"] not in TERMINAL_RESERVATION:
            j.fail("reservation.not_terminal", "%s %s (request %s)" % (x["counter_reservation_id"], x["state"], x["request_id"]))
        if x["state"] == "RELEASED" and x["apply_status"] == "release_pending":
            j.fail("reservation.release_unconfirmed", x["counter_reservation_id"])
        if ledger is not None and x["request_id"] and x["request_id"] not in by_request:
            j.fail("reservation.without_ledger_row", "%s names request %s" % (x["counter_reservation_id"], x["request_id"]))

    # ---- per client request ------------------------------------------------------------------------------------
    proven_no_row = set()
    unknown = []
    shed_claims = {(r["client_request_id"], r["http_status"].strip(), (r["error_code"] or "").strip()) for r in clients}
    for r in clients:
        cid = r["client_request_id"]
        try:
            status = int(r["http_status"])
        except ValueError:
            j.fail("clients.malformed_status", "%s %r" % (cid, r["http_status"]))
            continue
        err = (r["error_code"] or "").strip()
        rows = by_client.get(cid, [])
        px = proxy_by.get(cid, [])
        if status > 0 and proxy is not None:
            if len(px) != 1:
                j.fail("proxy.missing_for_answered_request", "%s got HTTP %d but the proxy has %d records" % (cid, status, len(px)))
            elif px[0]["status"] != status:
                j.fail("proxy.status_conflict", "%s client %d, proxy %d" % (cid, status, px[0]["status"]))
        if len(rows) > 1:
            j.fail("ledger.duplicate_row_for_client", "%s x%d" % (cid, len(rows)))
            continue
        if len(rows) == 1:
            row = rows[0]
            if status > 0 and str(status) != row["status"]:
                j.fail("ledger.status_conflict", "%s client %d, ledger %s" % (cid, status, row["status"]))
            if status > 0 and status != 200 and err not in ("", "(none)") and row["error_type"] != err:
                j.fail("ledger.error_conflict", "%s client %s, ledger %s" % (cid, err, row["error_type"]))
            if status > 0 and status != 200:
                # a typed refusal recorded in the ledger: refused after admission, nothing dispatched or charged
                if row["attempt_id"] or disp_by_req.get(row["request_id"]):
                    j.fail("refusal.dispatched", "%s refused %d but has an attempt or dispatch" % (cid, status))
                try:
                    cost = float(row["cost_usd"] or 0)
                except ValueError:
                    cost = None
                if cost != 0:
                    j.fail("refusal.charged", "%s refused %d but cost %r" % (cid, status, row["cost_usd"]))
                if reservations is not None:
                    bad = [x["state"] for x in res_by_req.get(row["request_id"], []) if x["state"] not in ("RELEASED", "REFUSED")]
                    if bad:
                        j.fail("refusal.reservation_kept", "%s states %s" % (cid, bad))
                j.classify("refused_after_admission", cid, {"status": status, "error": err})
            elif status in (0, -1) and px and px[0]["status"] not in (499, 200):
                j.fail("proxy.status_conflict", "%s client aborted, proxy %d" % (cid, px[0]["status"]))
            else:
                j.classify("settled", cid)
            continue
        # no ledger row
        if status == 503 and err == "overloaded":
            if proxy is None:
                unknown.append(cid); j.classify("unknown", cid, {"why": "intake shed without proxy evidence"})
            elif len(px) == 1 and px[0]["status"] == 503 and str(px[0]["upstream_status"]) == "503":
                j.classify("intake_shed", cid); proven_no_row.add(cid)
            else:
                j.fail("intake_shed.contradicted", "%s client 503 overloaded, proxy %s" % (cid, px[:1]))
        elif status == 413:
            if proxy is not None and len(px) == 1 and px[0]["status"] == 413 and px[0]["upstream_status"] in ("", "-"):
                j.classify("proxy_rejected", cid); proven_no_row.add(cid)
            elif proxy is None:
                unknown.append(cid); j.classify("unknown", cid, {"why": "413 without proxy evidence"})
            else:
                j.fail("proxy_rejected.contradicted", "%s client 413, proxy %s" % (cid, px[:1]))
        elif status in (0, -1):
            gen_stage = stage.get(cid)
            probe_sent = sent_bytes.get(cid)
            proven = (gen_stage in NOT_SENT_STAGES or probe_sent == "0") and proxy is not None and not px
            if proven:
                j.classify("not_sent", cid, {"stage": gen_stage or "bytes_sent=0"}); proven_no_row.add(cid)
            elif px:
                j.fail("transport.reached_proxy_without_row", "%s status %d, proxy %s" % (cid, status, px[:1]))
            else:
                unknown.append(cid)
                j.classify("unknown", cid, {"status": status, "error": err, "stage": gen_stage, "bytes_sent": probe_sent,
                                            "why": "no affirmative evidence that no request byte was written"})
        else:
            j.fail("client.unexplained_without_row", "%s status %d error %s has no ledger row" % (cid, status, err))
    if unknown:
        j.incomplete("transport.unknown_outcome", "%d request(s) without a ledger row and without proof of non-dispatch: %s"
                     % (len(unknown), unknown[:10]))

    # ---- shed counter --------------------------------------------------------------------------------------------
    sc = m.get("shed_counter") or {}
    if isinstance(sc.get("before"), (int, float)) and isinstance(sc.get("after"), (int, float)):
        delta = int(round(sc["after"] - sc["before"]))
        unproven_sheds = [c for c in unknown if (c, "503", "overloaded") in shed_claims]
        if unproven_sheds:
            j.incomplete("intake_shed.unproven", "%d client shed(s) lack proxy evidence; the counter cannot be matched" % len(unproven_sheds))
        elif delta != j.classes["intake_shed"]:
            j.fail("intake_shed.counter_mismatch", "gateway shed delta %d, proven client sheds %d" % (delta, j.classes["intake_shed"]))
    else:
        j.incomplete("intake_shed.counter_absent", "gateway_intake_shed_total before/after not recorded")

    # ---- reconciler ------------------------------------------------------------------------------------------------
    if recon is not None:
        for cat, v in recon["sections"]["VIOLATION"].items():
            if v["count"]:
                j.fail("reconciler.violation", "%s %d" % (cat, v["count"]))
        for cat, v in recon["sections"]["UNEXPLAINED"].items():
            if not v["count"]:
                continue
            if cat != "client_request_without_settlement":
                j.fail("reconciler.unexplained", "%s %d (no request-specific exception exists for this category)" % (cat, v["count"]))
                continue
            if v["more"] or len(v["keys"]) != v["count"]:
                j.incomplete("reconciler.unexplained_keys_truncated", "%s lists %d of %d keys" % (cat, len(v["keys"]), v["count"]))
            for k in v["keys"]:
                if k in unknown:
                    j.incomplete("reconciler.unexplained_unknown", "%s: %s (outcome unknown, see transport.unknown_outcome)" % (cat, k))
                elif k not in proven_no_row:
                    j.fail("reconciler.unexplained_unproven", "%s: %s" % (cat, k))
    return j, m


def main(argv):
    if len(argv) != 3:
        print(__doc__.split("\n")[0], file=sys.stderr)
        return 3
    try:
        j, m = judge(argv[1])
    except Exception as e:      # a checker defect is never a verdict
        print("ingress-judge: checker error %s: %s" % (type(e).__name__, e), file=sys.stderr)
        return 3
    result = {"schema": "pointsman.ingress-judgement/v1", "run_id": m.get("run_id"), "verdict": j.verdict(),
              "classes": dict(j.classes), "pre_coverage_setup_records": j.pre_coverage,
              "findings": [{"severity": s, "check": c, "detail": d} for s, c, d in j.findings[:500]],
              "findings_total": Counter(s for s, _, _ in j.findings),
              "examples": {k: v for k, v in j.examples.items() if k != "settled"}}
    with open(argv[2], "w") as f:
        json.dump(result, f, indent=1)
    print(json.dumps({"verdict": result["verdict"], "classes": result["classes"],
                      "findings": Counter("%s:%s" % (s, c) for s, c, _ in j.findings)}))
    return {"PASS": 0, "FAIL": 1, "INCOMPLETE": 2}[result["verdict"]]


if __name__ == "__main__":
    sys.exit(main(sys.argv))
