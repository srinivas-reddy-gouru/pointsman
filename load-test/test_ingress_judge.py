"""Controls for ingress-judge.py (batch 55, review 54 F1). One complete, valid observation set is built per test and
then damaged in exactly one way; the verdict must move off PASS in the stated direction. INGRESS_JUDGE overrides the
checker path so mutants of the checker can be run against the same controls."""
import csv, hashlib, json, os, subprocess, sys, tempfile, unittest

HERE = os.path.dirname(os.path.abspath(__file__))
JUDGE = os.environ.get("INGRESS_JUDGE", os.path.join(HERE, "ingress-judge.py"))
HEAD = ["client_request_id", "cohort", "phase", "replica", "started_at_ms", "latency_ms", "http_status", "error_code",
        "id_echoed", "cache_header", "stream_chunks", "stream_done", "cancelled", "prompt_chars"]
LEDGER = ["id", "client_request_id", "request_id", "status", "error_type", "attempt_id", "cost_usd", "cache_hit"]
DISPATCH = ["dispatch_id", "request_id", "outcome", "http_status"]
RESERVATION = ["counter_reservation_id", "request_id", "state", "apply_status"]
RUN = "r55test"


def good():
    """A small run: settled, intake shed, sent-then-aborted (settled), connect failure (unsent), refusal after
    admission, a proxy 413 probe and an idle probe."""
    return {
        "gen": [("g-%s-1" % RUN, "syn", 200, "(none)"), ("g-%s-2" % RUN, "syn", 503, "overloaded"),
                ("g-%s-3" % RUN, "syc", -1, "client_abort"), ("g-%s-4" % RUN, "syn", -1, "connect_failed"),
                ("g-%s-5" % RUN, "syn", 503, "budget_recovering")],
        "diag": {"g-%s-4" % RUN: "connect", "g-%s-3" % RUN: None},
        "probe": [("lb-over-1", 413, ""), ("lb-idle-1", 200, "")],
        "probe_bytes": {"lb-over-1": "12000000", "lb-idle-1": "180"},
        "intents": ["lb-over-1", "lb-idle-1"],
        "ledger": [("g-%s-1" % RUN, "q1", "200", "", "d1", "0.000035"), ("g-%s-3" % RUN, "q3", "499", "client_abort", "d3", "0.000035"),
                   ("g-%s-5" % RUN, "q5", "503", "budget_recovering", "", "0"), ("lb-idle-1", "q6", "200", "", "d6", "0.000035")],
        "dispatch": [("d1", "q1", "OBSERVED", "200"), ("d3", "q3", "OBSERVED", "200"), ("d6", "q6", "OBSERVED", "200")],
        "receipts": ["d1", "d3", "d6"], "receipt_total": None,
        "reservations": [("c1", "q1", "SETTLED", ""), ("c3", "q3", "SETTLED", ""), ("c5", "q5", "RELEASED", "released"),
                         ("c6", "q6", "SETTLED", "")],
        "proxy_pre": ["/docker-entrypoint.sh: Configuration complete; ready for start up",
                      "2026/10/09 20:00:00 [notice] 1#1: start worker processes"],
        "proxy": [{"request_id": "seal-start", "status": 200, "upstream_status": "200"},
                  {"request_id": "g-%s-1" % RUN, "status": 200, "upstream_status": "200"},
                  {"request_id": "g-%s-2" % RUN, "status": 503, "upstream_status": "503"},
                  {"request_id": "g-%s-3" % RUN, "status": 499, "upstream_status": ""},
                  {"request_id": "g-%s-5" % RUN, "status": 503, "upstream_status": "503"},
                  {"request_id": "lb-over-1", "status": 413, "upstream_status": ""},
                  {"request_id": "lb-idle-1", "status": 200, "upstream_status": "200"},
                  {"request_id": "seal-end", "status": 200, "upstream_status": "200"}],
        "proxy_raw_extra": [],
        "proxy_meta": {"collector_exit": 0, "running_at_collection": True, "restart_count": 0},
        "offered": 5, "summary_errors": {},
        "unexplained": {"client_request_without_settlement": ["lb-over-1", "g-%s-4" % RUN]},
        "violations": {}, "receipts_mandatory": True, "recon_exit": 30,
        "shed": (10.0, 11.0), "capture_status": "COMPLETE",
        "omit": set(), "unseal": set(), "tamper": None,
    }


def build(s):
    d = tempfile.mkdtemp()
    def w(rel, header, rows):
        with open(os.path.join(d, rel), "w", newline="") as f:
            x = csv.writer(f); x.writerow(header); [x.writerow(r) for r in rows]
    w("gen-outcomes.csv", HEAD, [[c, co, "WARMUP", "A", 0, 1, st, e, "yes", "", 0, "no", "no", 1] for c, co, st, e in s["gen"]])
    w("gen-phases.csv", ["client_request_id", "phase"], [[c, "warmup"] for c, *_ in s["gen"]])
    with open(os.path.join(d, "gen-diag.jsonl"), "w") as f:
        for c, *_ in s["gen"]:
            f.write(json.dumps({"client_request_id": c, "stage": s["diag"].get(c)}) + "\n")
    json.dump({"run_id": RUN, "offered_by_phase": {"warmup": s["offered"]}, "generator_errors": s["summary_errors"],
               "outcome_classes": {}}, open(os.path.join(d, "gen-summary.json"), "w"))
    w("probe-outcomes.csv", HEAD, [[c, "syn", "WARMUP", "A", 0, 1, st, e, "yes", "", 0, "no", "no", 1] for c, st, e in s["probe"]])
    w("probe-transport.csv", ["client_request_id", "bytes_sent"], [[k, v] for k, v in s["probe_bytes"].items()])
    open(os.path.join(d, "probe-intents.txt"), "w").write("".join(i + "\n" for i in s["intents"]))
    open(os.path.join(d, "capture-manifest.txt"), "w").write("capture began\ncapture status: %s\n" % s["capture_status"])
    w("usage_events.csv", LEDGER, [[n, *r[:2], r[2], r[3], r[4], r[5], "f"] for n, r in enumerate(s["ledger"], 1)])
    w("provider_dispatches.csv", DISPATCH, s["dispatch"])
    w("counter_reservation.csv", RESERVATION, s["reservations"])
    reqs = [{"request": {"url": "/v1/chat/completions", "headers": ({"X-Pointsman-Dispatch-Id": r} if r else {})}} for r in s["receipts"]]
    json.dump({"requests": reqs, "meta": {"total": s["receipt_total"] if s["receipt_total"] is not None else len(reqs)}},
              open(os.path.join(d, "receipts.json"), "w"))
    with open(os.path.join(d, "nginx.log"), "w") as f:
        for l in s["proxy_pre"]: f.write(l + "\n")
        for e in s["proxy"]: f.write(json.dumps(e) + "\n")
        for l in s["proxy_raw_extra"]: f.write(l + "\n")
    rec = ["RECONCILIATION of x", "provider receipts are %s for this profile." % ("MANDATORY" if s["receipts_mandatory"] else "not required"), ""]
    for level, cats in (("VIOLATIONS", s["violations"] or {"charged_for_not_sent_attempt": []}), ("UNEXPLAINEDS", s["unexplained"]), ("NOTES", {})):
        rec.append(level)
        for cat, keys in cats.items():
            n = len(keys) if not isinstance(keys, tuple) else keys[1]
            ks = keys if not isinstance(keys, tuple) else keys[0]
            rec.append("  %-46s %6d" % (cat, n))
            rec.extend("      " + k for k in ks[:10])
            if n > 10 or (isinstance(keys, tuple) and n > len(ks)):
                rec.append("      ... %d more" % (n - min(len(ks), 10)))
        rec.append("")
    rec.append("VERDICT %s" % ("RECONCILED" if not s["unexplained"] else "UNEXPLAINED GAPS"))
    open(os.path.join(d, "reconciliation.txt"), "w").write("\n".join(rec) + "\n")
    files = {"generator_outcomes": "gen-outcomes.csv", "generator_phases": "gen-phases.csv", "generator_diagnostics": "gen-diag.jsonl",
             "generator_summary": "gen-summary.json", "probe_outcomes": "probe-outcomes.csv", "probe_intents": "probe-intents.txt",
             "probe_transport": "probe-transport.csv"}
    m = {"schema": "pointsman.ingress-observations/v1", "run_id": "b55-test", "generator_run_id": RUN, "probe_tag": "1",
         "clients": {k: v for k, v in files.items() if k not in s["omit"]},
         "ledger": {k: v for k, v in {"capture_manifest": "capture-manifest.txt", "usage_events": "usage_events.csv",
                                      "provider_dispatches": "provider_dispatches.csv", "counter_reservation": "counter_reservation.csv"}.items() if k not in s["omit"]},
         "receipts": {} if "receipts" in s["omit"] else {"path": "receipts.json", "collector_exit": 0},
         "proxy": {} if "proxy" in s["omit"] else dict(path="nginx.log", start_sentinel="seal-start", end_sentinel="seal-end", **s["proxy_meta"]),
         "reconciler": {"report": "reconciliation.txt", "exit": s["recon_exit"]},
         "shed_counter": {} if s["shed"] is None else {"before": s["shed"][0], "after": s["shed"][1]}}
    named = [v for sec in ("clients", "ledger") for v in m[sec].values()] + [m["receipts"].get("path"), m["proxy"].get("path"), "reconciliation.txt"]
    m["sealed"] = {r: hashlib.sha256(open(os.path.join(d, r), "rb").read()).hexdigest() for r in named if r and r not in s["unseal"]}
    if s["tamper"]:
        with open(os.path.join(d, s["tamper"]), "a") as f: f.write("\n")
    json.dump(m, open(os.path.join(d, "observations.json"), "w"))
    return d


def judge(s):
    d = build(s)
    out = os.path.join(d, "judgement.json")
    rc = subprocess.call([sys.executable, JUDGE, os.path.join(d, "observations.json"), out], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    r = json.load(open(out)) if os.path.exists(out) else {}
    return rc, r, {f["check"] for f in r.get("findings", [])}


class Positive(unittest.TestCase):
    def test_complete_consistent_run_passes(self):
        rc, r, checks = judge(good())
        self.assertEqual((rc, r["verdict"]), (0, "PASS"), r)
        self.assertEqual(r["classes"], {"settled": 3, "intake_shed": 1, "not_sent": 1, "refused_after_admission": 1, "proxy_rejected": 1})

    def test_probe_proven_unsent_by_zero_bytes_passes(self):
        s = good(); s["probe"].append(("lb-idle-2", 0, "")); s["probe_bytes"]["lb-idle-2"] = "0"; s["intents"].append("lb-idle-2")
        s["unexplained"]["client_request_without_settlement"].append("lb-idle-2")
        rc, r, _ = judge(s); self.assertEqual(rc, 0, r)


class Review54FalsePasses(unittest.TestCase):
    """The three cases the batch 53 adjudicator passed (review54-probes/ingress-negative-controls.json)."""
    def test_status_zero_with_no_proxy_capture_is_not_pass(self):
        s = good(); s["omit"].add("proxy")
        rc, r, checks = judge(s)
        self.assertEqual(rc, 2, r); self.assertIn("proxy.absent", checks)

    def test_status_zero_without_proxy_line_but_bytes_written_is_unknown(self):
        s = good(); s["diag"]["g-%s-4" % RUN] = "exchange"
        rc, r, checks = judge(s)
        self.assertEqual(rc, 2, r); self.assertIn("transport.unknown_outcome", checks)

    def test_contradictory_overload_with_upstream_success_fails(self):
        s = good(); s["proxy"][2] = {"request_id": "g-%s-2" % RUN, "status": 200, "upstream_status": "200"}
        rc, r, checks = judge(s)
        self.assertEqual(rc, 1, r); self.assertTrue({"intake_shed.contradicted", "proxy.status_conflict"} & checks)

    def test_overload_503_the_proxy_made_itself_is_not_an_intake_shed(self):
        # same status at both ends, but nginx never forwarded it: the gateway's intake gate did not answer
        s = good(); s["proxy"][2] = {"request_id": "g-%s-2" % RUN, "status": 503, "upstream_status": ""}
        rc, r, checks = judge(s)
        self.assertEqual(rc, 1, r); self.assertIn("intake_shed.contradicted", checks)

    def test_extra_unclaimed_ledger_row_fails(self):
        s = good(); s["ledger"].append(("nobody", "q9", "200", "", "", "0.000035"))
        rc, r, checks = judge(s)
        self.assertEqual(rc, 1, r); self.assertIn("ledger.row_without_client", checks)


class Coverage(unittest.TestCase):
    def test_setup_records_before_the_start_sentinel_are_not_coverage_gaps(self):
        # c2-ingress (batch 55): the TLS health check, with no request id, precedes the start sentinel by design
        s = good(); s["proxy"].insert(0, {"request_id": "", "status": 200, "upstream_status": "200"})
        rc, r, _ = judge(s); self.assertEqual(rc, 0, r); self.assertEqual(r["pre_coverage_setup_records"], 1)

    def test_a_client_request_logged_before_the_start_sentinel_fails(self):
        s = good(); s["proxy"].insert(0, {"request_id": "g-%s-1" % RUN, "status": 200, "upstream_status": "200"})
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("proxy.client_before_coverage_start", checks)

    def test_a_missing_start_sentinel_is_incomplete(self):
        s = good(); s["proxy"] = s["proxy"][1:]
        rc, _, checks = judge(s); self.assertEqual(rc, 2); self.assertIn("proxy.start_sentinel", checks)

    def test_empty_proxy_log_is_incomplete(self):
        s = good(); s["proxy"] = []; s["proxy_pre"] = []
        rc, r, checks = judge(s); self.assertNotEqual(rc, 0); self.assertIn("proxy.end_sentinel", checks)

    def test_truncated_proxy_log_early_eof_is_incomplete(self):
        s = good(); s["proxy"] = s["proxy"][:4]
        rc, r, checks = judge(s); self.assertNotEqual(rc, 0); self.assertIn("proxy.end_sentinel", checks)

    def test_restarted_proxy_is_incomplete(self):
        s = good(); s["proxy_meta"]["restart_count"] = 1
        rc, r, checks = judge(s); self.assertEqual(rc, 2); self.assertIn("proxy.container", checks)

    def test_failed_proxy_collector_is_incomplete(self):
        s = good(); s["proxy_meta"]["collector_exit"] = 1
        rc, _, checks = judge(s); self.assertEqual(rc, 2); self.assertIn("proxy.collector", checks)

    def test_missing_receipt_collector_is_incomplete(self):
        s = good(); s["omit"].add("receipts")
        rc, _, checks = judge(s); self.assertEqual(rc, 2); self.assertIn("receipts.absent", checks)

    def test_partial_receipts_are_incomplete(self):
        s = good(); s["receipt_total"] = 4
        rc, _, checks = judge(s); self.assertEqual(rc, 2); self.assertIn("receipts.partial", checks)

    def test_missing_ledger_capture_is_incomplete_not_zero(self):
        s = good(); s["omit"].add("usage_events")
        rc, _, checks = judge(s); self.assertNotEqual(rc, 0); self.assertIn("ledger.usage_events.absent", checks)

    def test_capture_not_complete_is_incomplete(self):
        s = good(); s["capture_status"] = "INCOMPLETE: pg_dump;"
        rc, _, checks = judge(s); self.assertEqual(rc, 2); self.assertIn("ledger.capture_not_complete", checks)

    def test_generator_lost_rows_is_incomplete(self):
        s = good(); s["offered"] = 6
        rc, _, checks = judge(s); self.assertEqual(rc, 2); self.assertIn("clients.generator_coverage", checks)

    def test_generator_error_is_incomplete(self):
        s = good(); s["summary_errors"] = {"KeyError: x": 1}
        rc, _, checks = judge(s); self.assertEqual(rc, 2); self.assertIn("clients.generator_errors", checks)

    def test_probe_intent_without_outcome_is_incomplete(self):
        s = good(); s["intents"].append("lb-lost-1")
        rc, _, checks = judge(s); self.assertEqual(rc, 2); self.assertIn("clients.probe_outcome_missing", checks)

    def test_unsealed_source_is_incomplete(self):
        s = good(); s["unseal"].add("usage_events.csv")
        rc, _, checks = judge(s); self.assertEqual(rc, 2); self.assertIn("seal.missing", checks)

    def test_source_changed_after_seal_fails(self):
        s = good(); s["tamper"] = "usage_events.csv"
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("seal.mismatch", checks)

    def test_missing_shed_counter_is_incomplete(self):
        s = good(); s["shed"] = None
        rc, _, checks = judge(s); self.assertEqual(rc, 2); self.assertIn("intake_shed.counter_absent", checks)

    def test_missing_diagnostics_cannot_prove_unsent(self):
        s = good(); s["omit"].add("generator_diagnostics")
        rc, _, checks = judge(s); self.assertEqual(rc, 2); self.assertIn("transport.unknown_outcome", checks)


class Damage(unittest.TestCase):
    def test_damaged_access_record_fails(self):
        s = good(); s["proxy_raw_extra"] = ['{"request_id": "g-r55test-1", "status": 2']
        s["proxy"].insert(3, s["proxy"].pop())   # keep the end sentinel last is irrelevant: damage is judged on its own
        rc, _, checks = judge(s); self.assertNotEqual(rc, 0); self.assertIn("proxy.damaged_record", checks)

    def test_unknown_non_json_line_fails(self):
        s = good(); s["proxy_pre"].append("upstream timed out (110: Connection timed out) while reading")
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("proxy.unknown_line", checks)

    def test_known_413_error_line_is_non_data_but_other_errors_are_not(self):
        s = good(); s["proxy_pre"].append('2026/10/09 18:24:00 [error] 30#30: *3436 client intended to send too large body: 12000096 bytes, client: 10.0.0.1')
        self.assertEqual(judge(s)[0], 0)
        s = good(); s["proxy_pre"].append('2026/10/09 18:24:00 [error] 30#30: *3437 upstream prematurely closed connection while reading response header')
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("proxy.unknown_line", checks)

    def test_record_with_wrong_types_fails(self):
        s = good(); s["proxy"][1] = {"request_id": "g-%s-1" % RUN, "status": "200", "upstream_status": "200"}
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("proxy.damaged_record", checks)


class BothDirections(unittest.TestCase):
    def test_dispatch_without_ledger_row_fails(self):
        s = good(); s["dispatch"].append(("d9", "q9", "OBSERVED", "200")); s["receipts"].append("d9")
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("dispatch.without_ledger_row", checks)

    def test_ledger_attempt_without_dispatch_fails(self):
        s = good(); s["dispatch"] = s["dispatch"][1:]; s["receipts"] = s["receipts"][1:]
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("ledger.attempt_without_dispatch", checks)

    def test_answered_dispatch_without_receipt_fails(self):
        s = good(); s["receipts"] = ["d1", "d3"]
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("receipts.answered_dispatch_missing_receipt", checks)

    def test_receipt_without_dispatch_fails(self):
        s = good(); s["receipts"].append("d77")
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("receipts.without_dispatch", checks)

    def test_unattributed_provider_call_fails(self):
        s = good(); s["receipts"].append(None)
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("receipts.unattributed_provider_call", checks)

    def test_proxy_record_without_client_fails(self):
        s = good(); s["proxy"].insert(1, {"request_id": "stranger", "status": 200, "upstream_status": "200"})
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("proxy.record_without_client", checks)

    def test_answered_client_without_proxy_record_fails(self):
        s = good(); del s["proxy"][1]
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("proxy.missing_for_answered_request", checks)


class Duplicates(unittest.TestCase):
    def test_duplicate_proxy_record_fails(self):
        s = good(); s["proxy"].insert(2, dict(s["proxy"][1]))
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("proxy.duplicate_record", checks)

    def test_duplicate_client_fails(self):
        s = good(); s["gen"].append(s["gen"][0]); s["offered"] = 6
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("clients.duplicate_identity", checks)

    def test_duplicate_ledger_row_fails(self):
        s = good(); s["ledger"].append(("g-%s-1" % RUN, "q1b", "200", "", "", "0"))
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("ledger.duplicate_row_for_client", checks)

    def test_duplicate_receipt_fails(self):
        s = good(); s["receipts"].append("d1")
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("receipts.duplicate", checks)


class Refusals(unittest.TestCase):
    def test_sent_then_cancelled_without_ledger_row_fails(self):
        s = good(); s["ledger"] = [r for r in s["ledger"] if r[0] != "g-%s-3" % RUN]
        s["dispatch"] = [d for d in s["dispatch"] if d[0] != "d3"]; s["receipts"].remove("d3")
        s["reservations"] = [x for x in s["reservations"] if x[1] != "q3"]
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("transport.reached_proxy_without_row", checks)

    def test_refusal_that_kept_its_reservation_fails(self):
        s = good(); s["reservations"][2] = ("c5", "q5", "ADMITTED", "")
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("refusal.reservation_kept", checks)

    def test_unconfirmed_release_fails(self):
        s = good(); s["reservations"][2] = ("c5", "q5", "RELEASED", "release_pending")
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("reservation.release_unconfirmed", checks)

    def test_charged_refusal_fails(self):
        s = good(); s["ledger"][2] = ("g-%s-5" % RUN, "q5", "503", "budget_recovering", "", "0.000035")
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("refusal.charged", checks)

    def test_refusal_with_dispatch_fails(self):
        s = good(); s["dispatch"].append(("d5", "q5", "OBSERVED", "200")); s["receipts"].append("d5")
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("refusal.dispatched", checks)

    def test_shed_count_must_match_gateway_counter(self):
        s = good(); s["shed"] = (10.0, 12.0)
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("intake_shed.counter_mismatch", checks)

    def test_413_that_reached_upstream_is_not_a_proxy_rejection(self):
        s = good(); s["proxy"][5] = {"request_id": "lb-over-1", "status": 413, "upstream_status": "413"}
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("proxy_rejected.contradicted", checks)

    def test_ledger_status_conflict_fails(self):
        s = good(); s["ledger"][0] = ("g-%s-1" % RUN, "q1", "503", "", "d1", "0.000035")
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("ledger.status_conflict", checks)

    def test_no_blanket_503_exemption(self):
        s = good(); s["gen"].append(("g-%s-6" % RUN, "syn", 503, "accounting_unavailable")); s["offered"] = 6
        s["proxy"].insert(1, {"request_id": "g-%s-6" % RUN, "status": 503, "upstream_status": "503"})
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("client.unexplained_without_row", checks)


class ReconcilerSections(unittest.TestCase):
    def test_any_violation_fails(self):
        s = good(); s["violations"] = {"charged_for_not_sent_attempt": ["x"]}
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("reconciler.violation", checks)

    def test_other_unexplained_category_fails(self):
        s = good(); s["unexplained"]["ledger_row_with_no_client_request"] = ["q1"]
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("reconciler.unexplained", checks)

    def test_unexplained_key_not_individually_proven_fails(self):
        s = good(); s["unexplained"]["client_request_without_settlement"].append("g-%s-1" % RUN)
        rc, _, checks = judge(s); self.assertEqual(rc, 1); self.assertIn("reconciler.unexplained_unproven", checks)

    def test_truncated_key_list_is_incomplete(self):
        s = good(); s["unexplained"]["client_request_without_settlement"] = (["lb-over-1", "g-%s-4" % RUN], 12)
        rc, _, checks = judge(s); self.assertNotEqual(rc, 0); self.assertIn("reconciler.unexplained_keys_truncated", checks)

    def test_receipts_not_required_is_incomplete(self):
        s = good(); s["receipts_mandatory"] = False
        rc, _, checks = judge(s); self.assertEqual(rc, 2); self.assertIn("reconciler.receipts_not_required", checks)

    def test_reconciler_crash_is_incomplete(self):
        s = good(); s["recon_exit"] = 32
        rc, _, checks = judge(s); self.assertEqual(rc, 2); self.assertIn("reconciler.exit", checks)


class Robustness(unittest.TestCase):
    def test_unreadable_manifest_is_not_pass(self):
        d = tempfile.mkdtemp(); open(os.path.join(d, "observations.json"), "w").write("{trunc")
        rc = subprocess.call([sys.executable, JUDGE, os.path.join(d, "observations.json"), os.path.join(d, "o.json")],
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.assertEqual(rc, 2)

    def test_wrong_schema_fails(self):
        d = tempfile.mkdtemp(); json.dump({"schema": "other"}, open(os.path.join(d, "observations.json"), "w"))
        rc = subprocess.call([sys.executable, JUDGE, os.path.join(d, "observations.json"), os.path.join(d, "o.json")],
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.assertEqual(rc, 1)


if __name__ == "__main__":
    unittest.main()
