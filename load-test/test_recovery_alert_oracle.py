"""The R10 alert oracle of recovery-acceptance.sh, run against fixed sink records.

The two functions are EXTRACTED from recovery-acceptance.sh, so this tests the text that runs, with acc_sink replaced
by a fixture. The timeline replays campaign 78's 5,000,000-row restore B: BudgetEvidenceHeld fired at the restore,
resolved 10 s later (after org A's attestation included the archived records), and never fired again. R9's unrelated
kill/restart of org B came afterwards. An anchor taken after R9 missed that real resolution; the corrected anchor is the
start of org A's attestation, plus a separate check that the latest record is a resolution.
"""
import json
import subprocess
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "recovery-acceptance.sh"

RESTORE_B = [  # campaign 78 c1 sink, restore B (received_at epochs as recorded)
    {"alertname": "BudgetEvidenceHeld", "status": "firing", "received_at": 1791808325.40},
    {"alertname": "BudgetTagFenced", "status": "firing", "received_at": 1791808325.40},
    {"alertname": "BudgetEvidenceHeld", "status": "resolved", "received_at": 1791808335.40},
    {"alertname": "BudgetTagFenced", "status": "resolved", "received_at": 1791808335.40},
    {"alertname": "BudgetTagFenced", "status": "firing", "received_at": 1791808350.40},
    {"alertname": "BudgetTagFenced", "status": "resolved", "received_at": 1791808370.40},
]
ORG_A_ATTEST_STARTED = 1791808327   # before the response at ~1791808328
AFTER_R9 = 1791808361               # the old anchor: after the last attestation and R9's restart


def extract(name):
    lines = SCRIPT.read_text().splitlines()
    start = next(i for i, l in enumerate(lines) if l.startswith(f"{name}() {{"))
    end = next(i for i in range(start, len(lines)) if lines[i] == "}")
    return "\n".join(lines[start:end + 1])


def run(records, call):
    with tempfile.NamedTemporaryFile("w", suffix=".jsonl", delete=False) as f:
        for r in records:
            f.write(json.dumps(r) + "\n")
    prog = "\n".join([f"acc_sink() {{ cat '{f.name}'; }}", "sleep() { :; }",
                      extract("acc_wait_alert"), extract("acc_last_alert_status"), call])
    out = subprocess.run(["bash", "-c", prog], capture_output=True, text=True, check=True).stdout.strip()
    Path(f.name).unlink()
    return out


class RecoveryAlertOracleTest(unittest.TestCase):
    def test_the_real_resolution_after_org_a_attestation_is_seen(self):
        self.assertEqual("yes", run(RESTORE_B, f"acc_wait_alert BudgetEvidenceHeld resolved {ORG_A_ATTEST_STARTED} 2"))

    def test_the_old_anchor_after_r9_misses_it(self):
        # the campaign 78 c1 failure, reproduced: the resolution precedes an anchor taken after R9
        self.assertEqual("no", run(RESTORE_B, f"acc_wait_alert BudgetEvidenceHeld resolved {AFTER_R9} 2"))

    def test_a_resolution_only_before_the_attestation_is_not_accepted(self):
        early = [{"alertname": "BudgetEvidenceHeld", "status": "firing", "received_at": 1791808300.0},
                 {"alertname": "BudgetEvidenceHeld", "status": "resolved", "received_at": 1791808310.0}]
        self.assertEqual("no", run(early, f"acc_wait_alert BudgetEvidenceHeld resolved {ORG_A_ATTEST_STARTED} 2"))

    def test_latest_record_resolved(self):
        self.assertEqual("resolved", run(RESTORE_B, "acc_last_alert_status BudgetEvidenceHeld"))

    def test_a_refire_left_firing_is_caught(self):
        refire = RESTORE_B + [{"alertname": "BudgetEvidenceHeld", "status": "firing", "received_at": 1791808365.0}]
        self.assertEqual("firing", run(refire, "acc_last_alert_status BudgetEvidenceHeld"))
        # ...even though a resolution after the anchor exists
        self.assertEqual("yes", run(refire, f"acc_wait_alert BudgetEvidenceHeld resolved {ORG_A_ATTEST_STARTED} 2"))

    def test_no_record_is_none(self):
        self.assertEqual("none", run(RESTORE_B, "acc_last_alert_status SomeOtherAlert"))


if __name__ == "__main__":
    unittest.main()
