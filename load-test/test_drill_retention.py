"""Controls for journal-drill-lib.sh drill_finish (review 56): only a PASS tears the fixture down; a FAIL or ERROR with a
complete capture stops it and keeps its containers and volumes; an incomplete capture preserves the stores frozen."""
import os, subprocess, tempfile, unittest

HERE = os.path.dirname(os.path.abspath(__file__))


def finish(verdict, capture_problem="", override=None):
    d = tempfile.mkdtemp()
    script = """
set -u
EVIDENCE=%s; STATUS=$EVIDENCE/status; PROJECT=p; HERE=%s; : > $STATUS
compose() { echo "compose $*" >> $EVIDENCE/calls; }
docker() { echo "docker $*" >> $EVIDENCE/calls; }
stamp() { echo T; }
. %s/evidence-capture.sh; . %s/journal-drill-lib.sh
capture_problem=%r
verdict_word=""; verdict_rc=0; verdict_reason=""
[ -n %r ] && drill_set_verdict %s %s reason
drill_finish
""" % (d, HERE, HERE, HERE, capture_problem, verdict, verdict or "X", 0 if verdict == "PASS" else 1)
    env = dict(os.environ)
    if override:
        env["DRILL_TEARDOWN_ON_FAIL"] = "1"
    subprocess.run(["bash", "-c", script], env=env, capture_output=True, text=True, timeout=60)
    calls = open(os.path.join(d, "calls")).read() if os.path.exists(os.path.join(d, "calls")) else ""
    return calls, open(os.path.join(d, "status")).read()


class Retention(unittest.TestCase):
    def test_a_pass_tears_down(self):
        calls, status = finish("PASS")
        self.assertIn("compose down --volumes", calls)

    def test_a_fail_with_complete_evidence_is_stopped_and_retained(self):
        calls, status = finish("FAIL")
        self.assertNotIn("down", calls)
        self.assertIn("compose stop", calls)
        self.assertIn("failed fixture retained", status)

    def test_an_error_is_retained_too(self):
        calls, _ = finish("ERROR")
        self.assertNotIn("down", calls)

    def test_an_incomplete_capture_preserves_the_stores(self):
        calls, status = finish("FAIL", capture_problem="lost")
        self.assertNotIn("down", calls)
        self.assertIn("stores preserved", status)

    def test_the_explicit_override_may_discard_a_sealed_failure(self):
        calls, _ = finish("FAIL", override=True)
        self.assertIn("compose down --volumes", calls)


if __name__ == "__main__":
    unittest.main()
