"""Step 3, B5 / review 49: the recovery acceptance oracle. Pure; no containers. Every expected number is written by hand.

The negative controls review 49 asks for are here: deleting only an organisation counter, deleting only a key counter,
an empty population, an omitted membership, an in-flight liability above the reservation - each must FAIL; the valid
fixture must PASS.
"""
import importlib.util
import json
import pathlib
import subprocess
import sys
import tempfile
import unittest

HERE = pathlib.Path(__file__).parent
SPEC = importlib.util.spec_from_file_location("recovery_oracle", HERE / "recovery-oracle.py")
oracle = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(oracle)

ORG_A, ORG_B, ORG_C = ("5f2ada64-ee93-4d7f-a915-a2e7eee9a910", "1b683f1e-52bb-47e3-b111-6e06718f3865",
                       "0c0c0c0c-0000-4000-8000-000000000003")
KA, KA2, KB, KC = ("f91741ed-b8be-431d-8ebf-10ce84606031", "aaaaaaaa-0000-4000-8000-000000000002",
                   "acf319fd-8f80-4553-bae0-3d89cafea1f0", "cccccccc-0000-4000-8000-000000000001")
KREVOKED = "dddddddd-0000-4000-8000-000000000009"
BUCKET = "m24321"
FIXTURE = {"bucket": BUCKET, "orgs": [{"id": ORG_A}, {"id": ORG_B}, {"id": ORG_C}],
           "keys": [{"id": KA, "org": ORG_A}, {"id": KA2, "org": ORG_A}, {"id": KB, "org": ORG_B},
                    {"id": KC, "org": ORG_C}, {"id": KREVOKED, "org": ORG_A}]}
LOG = [
    {"label": "pre-a", "key_id": KA, "kind": "ack", "actual_micros": 35},
    {"label": "pre-a", "key_id": KA, "kind": "ack", "actual_micros": 35},
    {"label": "pre-a2", "key_id": KA2, "kind": "ack", "actual_micros": 35},
    {"label": "refused", "key_id": KA2, "kind": "refused"},
    {"label": "revoked", "key_id": KREVOKED, "kind": "refused"},
    {"label": "post-a", "key_id": KA, "kind": "ack", "actual_micros": 35},
    {"label": "held+", "key_id": KA, "kind": "held", "actual_micros": 305},
    {"label": "held-", "key_id": KA2, "kind": "held", "actual_micros": 8},
    # the stub's contract says 35; the gateway reserved only 34 - the liability, not the reservation, is the truth
    {"label": "inflight", "key_id": KA, "kind": "inflight", "liability_max_micros": 35, "reserved_micros": 34},
    {"label": "b", "key_id": KB, "kind": "ack", "actual_micros": 35},
    {"label": "c-first-after-backup", "key_id": KC, "kind": "ack", "actual_micros": 35},
]
ORG_A_CAP = oracle.org_cap(ORG_A, BUCKET)
KA_CAP = oracle.key_cap(ORG_A, KA, BUCKET)
KA2_CAP = oracle.key_cap(ORG_A, KA2, BUCKET)
ORG_B_CAP, KB_CAP = oracle.org_cap(ORG_B, BUCKET), oracle.key_cap(ORG_B, KB, BUCKET)
ORG_C_CAP, KC_CAP = oracle.org_cap(ORG_C, BUCKET), oracle.key_cap(ORG_C, KC, BUCKET)
EXPECTED = {ORG_A_CAP, KA_CAP, KA2_CAP, ORG_B_CAP, KB_CAP, ORG_C_CAP, KC_CAP}


def build(log=LOG, fixture=FIXTURE):
    return oracle.truth(oracle.read_log(json.dumps(r) for r in log), oracle.read_fixture(json.dumps(fixture)))


def capture(names, values=None):
    values = values or {}
    return [f"{n}\tstring\t-1\t{values.get(n, 999)}\n" for n in names] + ["rl:tb:x\thash\t-1\tx\n"]


class NamingTest(unittest.TestCase):
    def test_the_names_are_the_gateways_as_observed_on_the_host(self):
        # batch 47's host capture (cqb47-restore-20261009T012018Z, failure point): org A and org B as the gateway named them
        self.assertEqual(oracle.org_cap(ORG_A, BUCKET),
                         "{13e453f4-ddd0-324f-2f37-88624da2743d}:limitrule:dfdb178b-9a0d-e397-79f8-eed6c987e703:m24321")
        self.assertEqual(oracle.key_cap(ORG_A, KA, BUCKET),
                         "{13e453f4-ddd0-324f-2f37-88624da2743d}:limitrule:1f536038-205e-b5db-611f-4e574d3bde16"
                         ":credential=f91741ed-b8be-431d-8ebf-10ce84606031:m24321")
        self.assertEqual(oracle.org_cap(ORG_B, BUCKET),
                         "{aca28802-b2bf-45ba-84b0-37f34972422b}:limitrule:de748a0a-93fe-dc5a-62cd-e4cde6f6a010:m24321")
        self.assertEqual(oracle.bucket_of(2026, 10), BUCKET)


class TruthTest(unittest.TestCase):
    def setUp(self):
        self.t = build()
        self.c = self.t["counters"]

    def test_the_population_comes_from_the_fixture_not_from_any_capture(self):
        self.assertEqual(set(self.c), EXPECTED)   # the revoked key never had a liability: no counter expected for it

    def test_the_org_cap_holds_every_key_of_the_org_once(self):
        self.assertEqual(self.c[ORG_A_CAP]["ack"], 140)
        self.assertEqual(self.c[ORG_A_CAP]["held"], 313)
        self.assertEqual(self.c[ORG_A_CAP]["lower"], 453)
        self.assertEqual(self.c[ORG_A_CAP]["upper"], 488)   # + the stub's 35, not the reservation's 34

    def test_each_key_cap_holds_only_its_key(self):
        self.assertEqual(self.c[KA_CAP]["upper"], 35 * 3 + 305 + 35)
        self.assertEqual(self.c[KA2_CAP]["upper"], 35 + 8)
        self.assertEqual(self.c[KB_CAP]["upper"], 35)
        self.assertEqual(self.c[ORG_C_CAP]["upper"], 35)

    def test_f2_the_in_flight_liability_is_the_stub_contract_and_the_reservation_is_only_reported(self):
        self.assertEqual(self.c[KA_CAP]["inflight_liability_max"], 35)
        self.assertEqual(self.c[KA_CAP]["inflight_reserved_info"], 34)
        log = [dict(r) for r in LOG]
        log[8] = {"label": "inflight", "key_id": KA, "kind": "inflight", "reserved_micros": 34}
        with self.assertRaises(oracle.OracleError):   # a reservation alone is never accepted as the liability
            build(log)


class CoverageTest(unittest.TestCase):
    def setUp(self):
        self.t = build()

    def failed(self, names, allow=()):
        return [v[1] for v in oracle.coverage(self.t, names, set(allow)) if v[0] == "FAIL"]

    def test_the_exact_population_passes(self):
        self.assertEqual(self.failed(sorted(EXPECTED)), [])

    def test_f1_deleting_only_the_organisation_counter_fails(self):
        self.assertEqual(self.failed(sorted(EXPECTED - {ORG_A_CAP})), ["present." + ORG_A_CAP])

    def test_f1_deleting_only_a_key_counter_fails(self):
        self.assertEqual(self.failed(sorted(EXPECTED - {KA2_CAP})), ["present." + KA2_CAP])

    def test_f1_an_empty_observed_population_fails_for_every_counter(self):
        self.assertEqual(len(self.failed([])), len(EXPECTED))

    def test_unexpected_and_duplicated_counters_fail(self):
        stray = "{%s}:limitrule:%s:%s" % (oracle.org_tag(ORG_A), "00000000-0000-0000-0000-000000000000", BUCKET)
        failed = self.failed(sorted(EXPECTED) + [stray, KB_CAP])
        self.assertIn("unexpected." + stray, failed)
        self.assertIn("duplicate." + KB_CAP, failed)

    def test_an_explicit_stage_allowance_is_skip_and_a_stray_allowance_fails(self):
        self.assertEqual(self.failed(sorted(EXPECTED - {ORG_C_CAP, KC_CAP}), allow=[ORG_C_CAP, KC_CAP]), [])
        self.assertEqual(self.failed(sorted(EXPECTED), allow=["{x}:limitrule:y:m1"]),
                         ["allowance_names_no_expected_counter.{x}:limitrule:y:m1"])


class RefusalsTest(unittest.TestCase):
    def test_f1_an_empty_fixture_is_refused(self):
        for bad in ({"bucket": BUCKET, "orgs": [], "keys": []},
                    {"bucket": BUCKET, "orgs": [{"id": ORG_A}], "keys": []},
                    {"bucket": "2026-10", "orgs": [{"id": ORG_A}], "keys": [{"id": KA, "org": ORG_A}]},
                    {"bucket": BUCKET, "orgs": [{"id": ORG_A}, {"id": ORG_A}], "keys": [{"id": KA, "org": ORG_A}]},
                    {"bucket": BUCKET, "orgs": [{"id": ORG_A}], "keys": [{"id": KA, "org": ORG_B}]}):
            with self.assertRaises(oracle.OracleError):
                oracle.read_fixture(json.dumps(bad))

    def test_a_log_with_no_liability_is_refused(self):
        with self.assertRaises(oracle.OracleError):
            build([{"label": "x", "key_id": KA, "kind": "refused"}])

    def test_a_logged_key_the_fixture_does_not_declare_is_refused(self):
        with self.assertRaises(oracle.OracleError):
            build(LOG + [{"label": "stray", "key_id": "eeeeeeee-0000-4000-8000-000000000001", "kind": "ack",
                          "actual_micros": 1}])

    def test_malformed_log_lines_are_refused(self):
        for bad in ({"label": "x", "key_id": KA, "kind": "ack"},
                    {"label": "x", "key_id": KA, "kind": "guess", "actual_micros": 1},
                    {"key_id": KA, "kind": "ack", "actual_micros": 1}):
            with self.assertRaises(oracle.OracleError):
                oracle.read_log([json.dumps(bad)])


class CompareTest(unittest.TestCase):
    def setUp(self):
        self.t = build()
        self.upper = {k: v["upper"] for k, v in self.t["counters"].items()}

    def failed(self, live, attested=None, plus=None, members=None, allow=()):
        v = oracle.compare(self.t, live, self.upper if attested is None else attested, plus or {},
                           set(EXPECTED) if members is None else members, set(allow))
        return [x[1] for x in v if x[0] == "FAIL"]

    def test_reopened_at_the_truth_passes(self):
        self.assertEqual(self.failed(dict(self.upper)), [])

    def test_a_regrant_below_the_truth_fails(self):
        live = dict(self.upper); live[ORG_A_CAP] = 452
        failed = self.failed(live, attested=live)
        self.assertIn("attested_is_truth_upper." + ORG_A_CAP, failed)
        self.assertIn("live_not_below_truth." + ORG_A_CAP, failed)

    def test_attesting_the_reservation_instead_of_the_liability_fails(self):
        attested = dict(self.upper); attested[KA_CAP] -= 1   # 34 in place of 35
        self.assertIn("attested_is_truth_upper." + KA_CAP, self.failed(dict(attested), attested=attested))

    def test_a_missing_attestation_fails_rather_than_comparing_none(self):
        attested = dict(self.upper); del attested[KB_CAP]
        self.assertIn("attested_is_truth_upper." + KB_CAP, self.failed(dict(self.upper), attested=attested))

    def test_f1_an_omitted_membership_fails_unless_explicitly_allowed(self):
        members = set(EXPECTED) - {KA2_CAP}
        self.assertEqual(self.failed(dict(self.upper), members=members), ["member." + KA2_CAP])
        self.assertEqual(self.failed(dict(self.upper), members=members, allow=[KA2_CAP]), [])
        # an allowance cannot excuse a counter the drill spent on after reopening
        self.assertEqual(self.failed(dict(self.upper), members=members, allow=[KA2_CAP], plus={KA2_CAP: 35}),
                         ["member." + KA2_CAP])

    def test_spend_after_reopening_is_added_exactly_and_an_undeclared_increase_fails(self):
        live = dict(self.upper); live[ORG_B_CAP] += 35; live[KB_CAP] += 35
        self.assertEqual(self.failed(live, plus={ORG_B_CAP: 35, KB_CAP: 35}), [])
        self.assertIn("live_equals_attested_plus_sent." + ORG_B_CAP, self.failed(live))

    def test_unexpected_members_and_plus_names_fail(self):
        stray = "{x}:limitrule:y:m1"
        self.assertIn("unexpected_member." + stray, self.failed(dict(self.upper), members=set(EXPECTED) | {stray}))
        self.assertIn("plus_names_no_expected_counter." + stray, self.failed(dict(self.upper), plus={stray: 1}))

    def test_f1_an_empty_truth_is_an_error_not_a_pass(self):
        with self.assertRaises(oracle.OracleError):
            oracle.compare({"counters": {}}, {}, {}, {}, set())


class CliTest(unittest.TestCase):
    def run_cli(self, *args):
        return subprocess.run([sys.executable, str(HERE / "recovery-oracle.py"), *args], capture_output=True, text=True)

    def test_truth_coverage_and_compare_through_the_command_line(self):
        with tempfile.TemporaryDirectory() as d:
            d = pathlib.Path(d)
            (d / "fixture.json").write_text(json.dumps(FIXTURE))
            (d / "log.jsonl").write_text("".join(json.dumps(r) + "\n" for r in LOG))
            (d / "failure.tsv").write_text("".join(capture(sorted(EXPECTED))))
            ok = self.run_cli("truth", "--fixture", str(d / "fixture.json"), "--log", str(d / "log.jsonl"),
                              "--observed", str(d / "failure.tsv"))
            self.assertEqual(ok.returncode, 0, ok.stderr)
            (d / "truth.json").write_text(ok.stdout)
            (d / "partial.tsv").write_text("".join(capture(sorted(EXPECTED - {ORG_A_CAP}))))
            self.assertEqual(self.run_cli("truth", "--fixture", str(d / "fixture.json"), "--log", str(d / "log.jsonl"),
                                          "--observed", str(d / "partial.tsv")).returncode, 1)
            upper = {k: v["upper"] for k, v in json.loads(ok.stdout)["counters"].items()}
            (d / "live.tsv").write_text("".join(capture(sorted(upper), upper)))
            (d / "attested.tsv").write_text("".join(f"{k}\t{v}\n" for k, v in upper.items()))
            (d / "members.txt").write_text("".join(k + "\n" for k in upper))
            args = ["compare", "--truth", str(d / "truth.json"), "--counters", str(d / "live.tsv"),
                    "--attested", str(d / "attested.tsv"), "--members", str(d / "members.txt")]
            self.assertEqual(self.run_cli(*args).returncode, 0)
            (d / "members.txt").write_text("")
            self.assertEqual(self.run_cli(*args).returncode, 1)


if __name__ == "__main__":
    unittest.main()


class RawInputCliTest(unittest.TestCase):
    """Review 50, A: post-restore inputs are validated RAW, through the actual CLI, before any map or set exists."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.d = pathlib.Path(self.tmp.name)
        t = build()
        self.upper = {k: v["upper"] for k, v in t["counters"].items()}
        (self.d / "truth.json").write_text(json.dumps(t))

    def tearDown(self):
        self.tmp.cleanup()

    def run_compare(self, live=None, attested=None, members=None, extra=()):
        live = live if live is not None else "".join(capture(sorted(self.upper), self.upper))
        attested = attested if attested is not None else "".join(f"{k}\t{v}\n" for k, v in self.upper.items())
        members = members if members is not None else "".join(k + "\n" for k in self.upper)
        (self.d / "live.tsv").write_text(live)
        (self.d / "attested.tsv").write_text(attested)
        (self.d / "members.txt").write_text(members)
        r = subprocess.run([sys.executable, str(HERE / "recovery-oracle.py"), "compare", "--truth", str(self.d / "truth.json"),
                            "--counters", str(self.d / "live.tsv"), "--attested", str(self.d / "attested.tsv"),
                            "--members", str(self.d / "members.txt"), *extra], capture_output=True, text=True)
        return r.returncode, [l.split("\t")[1] for l in r.stdout.splitlines() if l.startswith("FAIL\t")]

    def test_the_valid_inputs_pass(self):
        self.assertEqual(self.run_compare(), (0, []))

    def test_a_conflicting_duplicate_live_counter_fails_whichever_comes_first(self):
        for zero_first in (True, False):
            rows = capture(sorted(self.upper), self.upper)
            dup = f"{ORG_A_CAP}\tstring\t-1\t0\n"
            rc, failed = self.run_compare(live="".join([dup] + rows if zero_first else rows + [dup]))
            self.assertEqual(rc, 1)
            self.assertIn("live_conflicting." + ORG_A_CAP, failed)

    def test_an_identical_duplicate_live_counter_fails_too(self):
        rows = capture(sorted(self.upper), self.upper)
        rc, failed = self.run_compare(live="".join(rows + [rows[0]]))
        self.assertEqual(rc, 1)
        self.assertTrue(any(f.startswith("live_duplicated.") for f in failed))

    def test_a_conflicting_duplicate_attestation_fails(self):
        attested = f"{KB_CAP}\t0\n" + "".join(f"{k}\t{v}\n" for k, v in self.upper.items())
        rc, failed = self.run_compare(attested=attested)
        self.assertEqual(rc, 1)
        self.assertIn("attested_conflicting." + KB_CAP, failed)

    def test_a_duplicated_membership_line_fails(self):
        rc, failed = self.run_compare(members="".join(k + "\n" for k in self.upper) + KA_CAP + "\n")
        self.assertEqual(rc, 1)
        self.assertIn("member_duplicated." + KA_CAP, failed)

    def test_an_unexpected_live_counter_or_attestation_fails(self):
        stray = "{other}:limitrule:unexpected:m24321"
        rc, failed = self.run_compare(live="".join(capture(sorted(self.upper), self.upper)) + f"{stray}\tstring\t-1\t7\n")
        self.assertEqual((rc, failed), (1, ["unexpected_live_counter." + stray]))
        rc, failed = self.run_compare(attested="".join(f"{k}\t{v}\n" for k, v in self.upper.items()) + f"{stray}\t7\n")
        self.assertEqual(rc, 1)
        self.assertIn("unexpected_attestation." + stray, failed)

    def test_a_declared_stale_key_is_allowed_only_when_present(self):
        stray = "{other}:limitrule:stale:m24320"
        live = "".join(capture(sorted(self.upper), self.upper)) + f"{stray}\tstring\t-1\t7\n"
        self.assertEqual(self.run_compare(live=live, extra=("--allow-unexpected-live", stray)), (0, []))
        rc, failed = self.run_compare(extra=("--allow-unexpected-live", stray))
        self.assertEqual((rc, failed), (1, ["allowance_unused." + stray]))

    def test_a_non_integer_or_negative_value_fails(self):
        for bad in ("abc", "-5"):
            rows = capture(sorted(self.upper), self.upper)
            rows[0] = rows[0].rsplit("\t", 1)[0] + f"\t{bad}\n"
            rc, failed = self.run_compare(live="".join(rows))
            self.assertEqual(rc, 1, bad)
            self.assertTrue(any(f.startswith("live_value_not_a_nonnegative_integer.") for f in failed), (bad, failed))

    def test_a_malformed_attestation_line_is_an_input_error(self):
        rc, _ = self.run_compare(attested="no-tab-here\n")
        self.assertEqual(rc, 2)
