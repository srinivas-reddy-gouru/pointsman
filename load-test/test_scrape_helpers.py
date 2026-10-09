"""Controls for the drills' metric readers (batch 55, B4). Run c3 (batch 53) died with rc 23: `curl | awk '{...; exit}'`
under `set -o pipefail` - awk exits at the first match, curl takes SIGPIPE writing the rest, and the pipeline's failure
ended the drill. Each reader is extracted VERBATIM from its drill and run under the drill's own shell options against a
local exporter whose metric sits on the FIRST line of a large body (so an early-exit reader would break), then against a
dead port and an exporter missing the metric. A reader must print the value or nothing, and never fail the shell."""
import http.server
import os
import re
import shutil
import subprocess
import tempfile
import threading
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
BODY = ("gateway_usage_journal_volume_usable_bytes 9.5E8\npointsman_budget_reservation_unresolved 3.0\n"
        + "".join("filler_metric_%d{a=\"b\"} %d\n" % (i, i) for i in range(60000))).encode()


class Exporter(http.server.BaseHTTPRequestHandler):
    body = BODY

    def log_message(self, *a):
        pass

    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Length", str(len(self.body)))
        self.end_headers()
        self.wfile.write(self.body)


def function(path, name):
    """The shell function `name() { ... }` from the drill, as written there (one-line or block form)."""
    src = open(os.path.join(HERE, path)).read()
    m = re.search(r"^%s\(\) \{.*?^\}" % re.escape(name), src, re.M | re.S) or re.search(r"^%s\(\) \{.*\}$" % re.escape(name), src, re.M)
    assert m, "%s not found in %s" % (name, path)
    return m.group(0)


def run(fn_src, call, port, tmp):
    script = "set -Eeuo pipefail\nGATEWAY_PORT=%d\nEVIDENCE=%s\n%s\nv=\"$(%s)\"\necho \"value=[$v]\"\n" % (port, tmp, fn_src, call)
    p = subprocess.run(["bash", "-c", script], capture_output=True, text=True, timeout=60)
    return p.returncode, p.stdout.strip()


class Readers(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Exporter)
        cls.port = cls.srv.server_address[1]
        threading.Thread(target=cls.srv.serve_forever, daemon=True).start()
        cls.tmp = tempfile.mkdtemp(prefix="scrape-test-")   # never inside the checkout: the launcher refuses a dirty tree

    @classmethod
    def tearDownClass(cls):
        cls.srv.shutdown()
        shutil.rmtree(cls.tmp, ignore_errors=True)

    CASES = [("run-lowspace-drill.sh", "usable", "usable", "9.5E8"),
             ("run-crash-resolution-drill.sh", "gauge", "gauge pointsman_budget_reservation_unresolved", "3.0")]

    def test_value_read_from_a_large_body_without_failing_the_shell(self):
        for path, name, call, want in self.CASES:
            rc, out = run(function(path, name), call, self.port, self.tmp)
            self.assertEqual((rc, out), (0, "value=[%s]" % want), path)

    def test_a_dead_exporter_reads_as_nothing_and_never_fails_the_shell(self):
        for path, name, call, _ in self.CASES:
            rc, out = run(function(path, name), call, 1, self.tmp)
            self.assertEqual((rc, out), (0, "value=[]"), path)

    def test_a_missing_metric_reads_as_nothing(self):
        Exporter.body = b"other_metric 1\n" * 1000
        try:
            for path, name, call, _ in self.CASES:
                rc, out = run(function(path, name), call, self.port, self.tmp)
                self.assertEqual((rc, out), (0, "value=[]"), path)
        finally:
            Exporter.body = BODY

    def test_the_old_reader_is_red_under_the_same_conditions(self):
        """The batch 53 shape, as a control that the exporter really provokes the failure."""
        old = ('usable() { curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/prometheus" 2>/dev/null '
               "| awk '/^gateway_usage_journal_volume_usable_bytes/ {print $2; exit}'; }")
        rc, out = run(old, "usable", self.port, self.tmp)
        self.assertNotEqual(rc, 0, out)


if __name__ == "__main__":
    unittest.main()
