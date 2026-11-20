import copy
import unittest
from clean_refusals_v1 import verify

RID = "00000000-0000-0000-0000-000000000001"
BOOT = "00000000-0000-0000-0000-000000000002"
DID = "00000000-0000-0000-0000-000000000003"


def clean():
    return {"schema": "pointsman.clean-refusal-check.v1",
            "coverage": {k: True for k in ("client_complete", "provider_complete", "database_snapshot_after_drain", "evidence_sealed")},
            "clients": [{"request_id": RID, "status": 503, "error_code": "accounting_unavailable", "expected_reservation_rules": ["rule"]}],
            "proofs": [{"request_id": RID, "version": 1, "boot": BOOT, "sequence": 1, "cleanup_returned": True,
                        "reason": "admission_wait_timeout", "path": "sync", "status": 503}],
            "usage": [], "charges": [], "dispatches": [], "provider_receipts": [],
            "reservations": [{"request_id": RID, "rule_id": "rule", "state": "RELEASED", "apply_status": "released", "settled_micros": None}]}


class RefusalProofTest(unittest.TestCase):
    def test_clean_explanation_never_waives_availability(self):
        r = verify(clean())
        self.assertEqual(r["explained_clean_refusals"], [RID])
        self.assertEqual(r["unexplained"], [])
        self.assertEqual(r["measured_client_failures"], 1)
        self.assertIs(r["availability_waiver"], False)

    def test_missing_duplicate_and_restart_lost_evidence_fail_closed(self):
        for proofs in ([], clean()["proofs"] * 2):
            b = clean(); b["proofs"] = proofs
            self.assertFalse(verify(b)["explained_clean_refusals"])
            self.assertTrue(verify(b)["unexplained"])

    def test_contradictions_cannot_be_explained(self):
        mutations = [
            lambda b: b["dispatches"].append({"request_id": RID, "dispatch_id": DID}),
            lambda b: b["provider_receipts"].append({"dispatch_id": DID}),
            lambda b: b["charges"].append({"request_id": RID, "micros": 1}),
            lambda b: b["reservations"][0].update(state="SETTLED", settled_micros=1),
            lambda b: b["reservations"][0].update(apply_status="release_pending"),
            lambda b: b["reservations"][0].update(apply_status="release_fenced"),
            lambda b: b["reservations"].clear(),
            lambda b: b["proofs"][0].update(reason="ordinary_io_failure"),
            lambda b: b["proofs"][0].update(cleanup_returned=False),
            lambda b: b["proofs"][0].update(status=400),
            lambda b: b["clients"][0].update(error_code="budget_recovering"),
            lambda b: b["clients"].append(copy.deepcopy(b["clients"][0])),
        ]
        for mutation in mutations:
            with self.subTest(mutation=mutation):
                b = clean(); mutation(b); r = verify(b)
                self.assertFalse(r["explained_clean_refusals"])
                self.assertTrue(r["unexplained"] or r["violations"])

    def test_served_missing_row_is_not_a_refusal(self):
        b = clean(); b["clients"][0]["status"] = 200
        self.assertTrue(verify(b)["unexplained"])
        self.assertTrue(verify(b)["violations"])

    def test_provider_capture_is_mandatory(self):
        for key in clean()["coverage"]:
            b = clean(); del b["coverage"][key]
            with self.assertRaises(ValueError): verify(b)
        b = clean(); del b["provider_receipts"]
        with self.assertRaises(ValueError): verify(b)

    def test_stream_and_blocked_delivery_keep_their_outcomes(self):
        b = clean(); b["proofs"][0]["path"] = "stream"
        self.assertEqual(verify(b)["explained_clean_refusals"], [RID])
        b = clean(); b["clients"][0]["status"] = b["proofs"][0]["status"] = 400
        self.assertEqual(verify(b)["explained_clean_refusals"], [RID])


if __name__ == "__main__": unittest.main()


class ManifestUnrecorded(unittest.TestCase):
    """Fast-refusal (9 Nov 2026): the manifest's UNRECORDED refusal never wrote a PostgreSQL reservation row, so its
    proof expects none; anything else about it is judged exactly as a journal refusal."""
    def manifest_bundle(self):
        b = clean()
        b["proofs"][0]["reason"] = "manifest_unrecorded"
        b["reservations"] = []
        return b

    def test_manifest_refusal_without_reservation_rows_is_explained(self):
        r = verify(self.manifest_bundle())
        self.assertEqual(r["explained_clean_refusals"], [RID]); self.assertEqual(r["unexplained"], []); self.assertIs(r["availability_waiver"], False)

    def test_manifest_refusal_with_a_reservation_row_is_unexplained(self):
        b = self.manifest_bundle()
        b["reservations"] = [{"request_id": RID, "rule_id": "rule", "state": "RELEASED", "apply_status": "released", "settled_micros": None}]
        r = verify(b)
        self.assertEqual(r["explained_clean_refusals"], []); self.assertIn("manifest refusal with reservation rows", r["unexplained"][0]["reason"])

    def test_manifest_refusal_with_a_dispatch_or_usage_row_is_not_clean(self):
        b = self.manifest_bundle(); b["dispatches"].append({"request_id": RID, "dispatch_id": DID})
        self.assertEqual(verify(b)["explained_clean_refusals"], [])
        b = self.manifest_bundle(); b["usage"].append({"request_id": RID})
        self.assertEqual(verify(b)["explained_clean_refusals"], [])

    def test_journal_refusal_rules_unchanged(self):
        r = verify(clean())
        self.assertEqual(r["explained_clean_refusals"], [RID])
