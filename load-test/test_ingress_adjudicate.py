"""Controls for ingress-adjudicate.py (review 52, P1): status 0 is never 'not dispatched' by status alone."""
import csv, json, os, subprocess, sys, tempfile, unittest

HERE = os.path.dirname(os.path.abspath(__file__))
HEAD = ["client_request_id", "cohort", "phase", "replica", "started_at_ms", "latency_ms", "http_status", "error_code",
        "id_echoed", "cache_header", "stream_chunks", "stream_done", "cancelled", "prompt_chars"]


def run(clients, ledger_ids, nginx_lines):
    d = tempfile.mkdtemp(); os.makedirs(os.path.join(d, "capture"))
    with open(os.path.join(d, "client-outcomes.csv"), "w", newline="") as f:
        w = csv.writer(f); w.writerow(HEAD)
        for cid, status, err in clients:
            w.writerow([cid, "syn", "WARMUP", "A", 0, 1, status, err, "yes", "", 0, "no", "no", 1])
    with open(os.path.join(d, "capture", "usage_events.csv"), "w", newline="") as f:
        w = csv.writer(f); w.writerow(["client_request_id", "cost_usd"])
        for cid in ledger_ids: w.writerow([cid, "0.000035"])
    log = os.path.join(d, "nginx.log")
    with open(log, "w") as f:
        f.write("2026/10/09 [notice] startup line\n")
        for e in nginx_lines: f.write(json.dumps(e) + "\n")
    rc = subprocess.call([sys.executable, os.path.join(HERE, "ingress-adjudicate.py"), d, log], stdout=subprocess.DEVNULL)
    return rc, json.load(open(os.path.join(d, "adjudication.json")))


class AdjudicateTest(unittest.TestCase):
    def test_settled_and_typed_no_dispatch_pass(self):
        rc, r = run([("a", "200", "(none)"), ("b", "503", "overloaded"), ("c", "413", ""), ("d", "0", "")], ["a"],
                    [{"request_id": "c", "status": 413, "upstream_status": ""}])
        self.assertEqual(rc, 0, r); self.assertEqual(r["classes"], {"settled": 1, "intake_shed": 1, "proxy_rejected": 1, "not_reached": 1})

    def test_status_zero_that_reached_the_proxy_is_unknown_not_erased(self):
        rc, r = run([("z", "0", "")], [], [{"request_id": "z", "status": 499, "upstream_status": "200"}])
        self.assertEqual(rc, 1); self.assertEqual(r["unexplained"], {"unknown_transport": 1})

    def test_status_zero_that_was_billed_stays_counted(self):
        rc, r = run([("z", "0", "")], ["z"], [{"request_id": "z", "status": 499, "upstream_status": "200"}])
        self.assertEqual(rc, 0); self.assertEqual(r["classes"], {"settled": 1})

    def test_413_without_proxy_evidence_is_unexplained(self):
        rc, r = run([("c", "413", "")], [], [])
        self.assertEqual(rc, 1); self.assertEqual(r["unexplained"], {"unexplained": 1})

    def test_413_that_nginx_forwarded_is_not_a_proxy_rejection(self):
        rc, r = run([("c", "413", "")], [], [{"request_id": "c", "status": 413, "upstream_status": "413"}])
        self.assertEqual(rc, 1)

    def test_no_blanket_503_exemption(self):
        rc, r = run([("x", "503", "accounting_unavailable"), ("y", "503", "budget_recovering")], [], [])
        self.assertEqual(rc, 1); self.assertEqual(r["unexplained"], {"unexplained": 2})

    def test_duplicates_fail(self):
        self.assertEqual(run([("a", "200", "")], ["a", "a"], [])[0], 1)
        self.assertEqual(run([("a", "200", ""), ("a", "200", "")], ["a"], [])[0], 1)

    def test_empty_population_fails(self):
        self.assertEqual(run([], [], [])[0], 1)


if __name__ == "__main__":
    unittest.main()
