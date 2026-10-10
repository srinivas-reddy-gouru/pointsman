"""Controls for journal-drill-lib.sh drill_finish (review 56, review 57 F1): only a PASS tears the fixture down; a FAIL or
ERROR with a complete capture stops it and keeps its containers and volumes, and says "stopped" ONLY when the stop
command succeeded AND every container the project owns was inspected and is not running - a failed stop, a container
still running, or an inspection that failed or answered nothing is a cleanup problem (ERROR 15, the original verdict
kept as context), never a fallback teardown; an incomplete capture preserves the stores frozen.

The stubs stand in for compose and docker (no real container is involved):
  STUB_STOP_RC     exit of `compose stop` (default 0)
  STUB_PS          container ids the project owns, space-separated (default "c1 c2"); STUB_PS_RC its exit (default 0)
  STUB_STATE       "id=state,..." answers of `docker inspect` (default every id exited); a state of "-" prints nothing
  STUB_INSPECT_RC  "id=rc,..." exits of `docker inspect` (default 0)
`compose down` removes the project's containers and volumes from the stub's view, as it does for real.
"""
import os, subprocess, tempfile, unittest

HERE = os.path.dirname(os.path.abspath(__file__))

STUBS = r"""
compose() { echo "compose $*" >> $EVIDENCE/calls; case "$1" in stop) return "${STUB_STOP_RC:-0}";; down) touch $EVIDENCE/.down;; esac; return 0; }
docker() {
  echo "docker $*" >> $EVIDENCE/calls
  case "$1" in
    ps) [ "${STUB_PS_RC:-0}" = 0 ] || return "$STUB_PS_RC"; [ -e $EVIDENCE/.down ] && return 0   # down removed them
        for i in ${STUB_PS-c1 c2}; do echo "$i"; done ;;
    inspect)
      local id="${@: -1}" s rc
      rc=$(echo ",${STUB_INSPECT_RC:-}," | sed -n "s/.*,$id=\([0-9]*\),.*/\1/p"); [ -z "$rc" ] || [ "$rc" = 0 ] || return "$rc"
      s=$(echo ",${STUB_STATE:-}," | sed -n "s/.*,$id=\([^,]*\),.*/\1/p"); [ -n "$s" ] || s=exited
      [ "$s" = - ] || echo "$s" ;;
    volume) [ -e $EVIDENCE/.down ] || { echo v1; echo v2; } ;;
  esac
}
"""


def finish(verdict, capture_problem="", override=None, **stub):
    d = tempfile.mkdtemp()
    script = """
set -u
EVIDENCE=%s; STATUS=$EVIDENCE/status; PROJECT=p; HERE=%s; : > $STATUS
%s
stamp() { echo T; }
. %s/evidence-capture.sh; . %s/journal-drill-lib.sh
capture_problem=%r
verdict_word=""; verdict_rc=0; verdict_reason=""
[ -n %r ] && drill_set_verdict %s %s reason
drill_finish
""" % (d, HERE, STUBS, HERE, HERE, capture_problem, verdict, verdict or "X", 0 if verdict == "PASS" else 1)
    env = dict(os.environ)
    if override:
        env["DRILL_TEARDOWN_ON_FAIL"] = "1"
    env.update({k.upper(): v for k, v in stub.items()})
    subprocess.run(["bash", "-c", script], env=env, capture_output=True, text=True, timeout=60)
    def read(n):
        f = os.path.join(d, n)
        if not os.path.exists(f):
            return ""
        with open(f) as h:
            return h.read()
    return read("calls"), read("status"), read("facts.txt")


def terminal(status):
    return [l for l in status.splitlines() if l.startswith("TERMINAL")]


class Retention(unittest.TestCase):
    def test_a_pass_tears_down(self):
        calls, status, _ = finish("PASS")
        self.assertIn("compose down --volumes", calls)
        self.assertTrue(terminal(status)[0].startswith("TERMINAL PASS rc=0"), status)

    def test_a_fail_with_complete_evidence_is_stopped_and_retained(self):
        calls, status, facts = finish("FAIL")
        self.assertNotIn("down", calls)
        self.assertIn("compose stop", calls)
        self.assertIn("failed fixture retained", status)
        self.assertIn("verified stopped", facts)
        self.assertTrue(terminal(status)[0].startswith("TERMINAL FAIL rc=1"), status)   # the scenario's own verdict stands

    def test_an_error_is_retained_too(self):
        calls, _, _ = finish("ERROR")
        self.assertNotIn("down", calls)

    def test_an_incomplete_capture_preserves_the_stores(self):
        calls, status, _ = finish("FAIL", capture_problem="lost")
        self.assertNotIn("down", calls)
        self.assertIn("stores preserved", status)

    def test_the_explicit_override_may_discard_a_sealed_failure(self):
        calls, _, _ = finish("FAIL", override=True)
        self.assertIn("compose down --volumes", calls)

    # ---- review 57 F1: "stopped" must be verified, and a cleanup problem must reach the verdict ----

    def assertCleanupError(self, status, facts, calls, needle):
        t = terminal(status)
        self.assertEqual(len(t), 1, status)
        self.assertTrue(t[0].startswith("TERMINAL ERROR rc=15"), t[0])
        self.assertIn("drill verdict was: FAIL rc=1", t[0])          # the original scenario failure is kept as context
        self.assertIn(needle, t[0])
        self.assertNotIn("failed fixture retained (project p stopped)", status)
        self.assertNotIn("verified stopped", facts)
        self.assertNotIn("down", calls)                               # never a fallback teardown of failed evidence

    def test_a_failed_stop_command_is_a_cleanup_error_not_stopped(self):
        calls, status, facts = finish("FAIL", stub_stop_rc="42")
        self.assertCleanupError(status, facts, calls, "stop-failed(rc=42)")

    def test_a_container_still_running_after_a_successful_stop_is_a_cleanup_error(self):
        calls, status, facts = finish("FAIL", stub_state="c2=running")
        self.assertCleanupError(status, facts, calls, "running-after-stop=c2")

    def test_a_failed_container_listing_is_unknown_not_stopped(self):
        calls, status, facts = finish("FAIL", stub_ps_rc="1")
        self.assertCleanupError(status, facts, calls, "state-unknown(list-failed)")

    def test_a_failed_container_inspection_is_unknown_not_stopped(self):
        calls, status, facts = finish("FAIL", stub_inspect_rc="c1=1")
        self.assertCleanupError(status, facts, calls, "state-unknown=c1")

    def test_an_empty_inspection_answer_is_unknown_not_stopped(self):
        calls, status, facts = finish("FAIL", stub_state="c1=-")
        self.assertCleanupError(status, facts, calls, "state-unknown=c1")

    def test_a_project_with_no_containers_left_retained_nothing(self):
        calls, status, facts = finish("FAIL", stub_ps="")
        self.assertCleanupError(status, facts, calls, "no-containers-retained")

    def test_paused_and_restarting_are_not_stopped(self):
        calls, status, facts = finish("FAIL", stub_state="c1=paused,c2=restarting")
        self.assertCleanupError(status, facts, calls, "running-after-stop=c1,c2")


if __name__ == "__main__":
    unittest.main()
