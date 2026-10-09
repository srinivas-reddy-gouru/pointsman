"""Step 3, B5: the recovery acceptance oracle. Pure; no containers. Every expected number is written by hand."""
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

KA = "aaaaaaaa-0000-0000-0000-000000000001"
KA2 = "aaaaaaaa-0000-0000-0000-000000000002"
KB = "bbbbbbbb-0000-0000-0000-000000000001"
KC = "cccccccc-0000-0000-0000-000000000001"
TA, TB, TC = "tag-a", "tag-b", "tag-c"
ORG_RULE, KEY_RULE = "11111111", "22222222"
B = "2026-10"


def cap(tag):
    return "{%s}:limitrule:%s:%s" % (tag, ORG_RULE, B)


def keycap(tag, key):
    return "{%s}:limitrule:%s:credential=%s:%s" % (tag, KEY_RULE, key, B)


COUNTERS = [cap(TA), keycap(TA, KA), keycap(TA, KA2), cap(TB), keycap(TB, KB), cap(TC), keycap(TC, KC)]


def capture(values=None):
    values = values or {}
    return [f"{k}\tstring\t-1\t{values.get(k, 999)}\n" for k in COUNTERS] + [
        "rl:tb:x\thash\t-1\tirrelevant\n", "{tag-a}:budget:epoch\thash\t-1\tg|1\n",
        "{tag-a}:limitrule:%s:%s:applied:1\tset\t-1\tx\n" % (ORG_RULE, B)]


LOG = [
    {"label": "pre-a", "key_id": KA, "kind": "ack", "actual_micros": 35},
    {"label": "pre-a", "key_id": KA, "kind": "ack", "actual_micros": 35},
    {"label": "pre-a2", "key_id": KA2, "kind": "ack", "actual_micros": 35},
    {"label": "refused", "key_id": KA2, "kind": "refused"},
    {"label": "post-a", "key_id": KA, "kind": "ack", "actual_micros": 35},
    {"label": "held+", "key_id": KA, "kind": "held", "actual_micros": 305},
    {"label": "held-", "key_id": KA2, "kind": "held", "actual_micros": 8},
    {"label": "inflight", "key_id": KA, "kind": "inflight", "reserved_micros": 41},
    {"label": "b", "key_id": KB, "kind": "ack", "actual_micros": 35},
    {"label": "c-first-after-backup", "key_id": KC, "kind": "ack", "actual_micros": 35},
]


class TruthTest(unittest.TestCase):
    def setUp(self):
        self.t = oracle.truth(oracle.read_log(json.dumps(r) + "\n" for r in LOG), oracle.parse_counters(capture()))
        self.c = self.t["counters"]

    def test_only_cost_counter_strings_are_taken(self):
        self.assertEqual(sorted(self.c), sorted(COUNTERS))

    def test_the_org_cap_holds_every_key_of_the_org_once(self):
        # 35+35+35 (KA) + 35 (KA2) acknowledged, 305 + 8 held, 41 in flight; the refusal costs nothing
        self.assertEqual(self.c[cap(TA)]["ack"], 140)
        self.assertEqual(self.c[cap(TA)]["held"], 313)
        self.assertEqual(self.c[cap(TA)]["lower"], 453)
        self.assertEqual(self.c[cap(TA)]["upper"], 494)

    def test_each_key_cap_holds_only_its_key(self):
        self.assertEqual(self.c[keycap(TA, KA)]["lower"], 35 * 3 + 305)
        self.assertEqual(self.c[keycap(TA, KA)]["upper"], 35 * 3 + 305 + 41)
        self.assertEqual(self.c[keycap(TA, KA2)]["lower"], 35 + 8)
        self.assertEqual(self.c[keycap(TA, KA2)]["upper"], 35 + 8)

    def test_other_tags_are_isolated_including_one_first_budgeted_after_the_backup(self):
        self.assertEqual(self.c[cap(TB)]["upper"], 35)
        self.assertEqual(self.c[keycap(TB, KB)]["upper"], 35)
        self.assertEqual(self.c[cap(TC)]["upper"], 35)
        self.assertEqual(self.t["keys_without_counters"], [])


class RefusalsTest(unittest.TestCase):
    def test_a_counter_no_logged_key_maps_to_is_an_error(self):
        names = oracle.parse_counters(capture()) + ["{platform}:limitrule:%s:%s" % (ORG_RULE, B)]
        with self.assertRaises(oracle.OracleError):
            oracle.truth(oracle.read_log(json.dumps(r) + "\n" for r in LOG), names)

    def test_a_period_rollover_inside_the_drill_is_an_error(self):
        names = oracle.parse_counters(capture()) + ["{%s}:limitrule:%s:2026-11" % (TA, ORG_RULE)]
        with self.assertRaises(oracle.OracleError):
            oracle.truth(oracle.read_log(json.dumps(r) + "\n" for r in LOG), names)

    def test_malformed_log_lines_are_refused(self):
        for bad in ({"label": "x", "key_id": KA, "kind": "ack"},
                    {"label": "x", "key_id": KA, "kind": "inflight"},
                    {"label": "x", "key_id": KA, "kind": "guess", "actual_micros": 1},
                    {"key_id": KA, "kind": "ack", "actual_micros": 1}):
            with self.assertRaises(oracle.OracleError):
                oracle.read_log([json.dumps(bad)])

    def test_a_key_whose_requests_reach_no_counter_is_reported(self):
        log = LOG + [{"label": "stray", "key_id": "dddddddd-0000-0000-0000-000000000001", "kind": "ack", "actual_micros": 1}]
        t = oracle.truth(oracle.read_log(json.dumps(r) + "\n" for r in log), oracle.parse_counters(capture()))
        self.assertEqual(t["keys_without_counters"], ["dddddddd-0000-0000-0000-000000000001"])


class CompareTest(unittest.TestCase):
    def setUp(self):
        self.t = oracle.truth(oracle.read_log(json.dumps(r) + "\n" for r in LOG), oracle.parse_counters(capture()))

    def verdicts(self, live, attested=None, plus=None):
        return oracle.compare(self.t, oracle.counter_values(capture(live)), attested, plus or {})

    def test_reopened_at_the_truth_passes(self):
        upper = {k: v["upper"] for k, v in self.t["counters"].items()}
        v = self.verdicts(upper, attested=upper)
        self.assertTrue(all(x[0] == "PASS" for x in v), v)

    def test_a_regrant_below_the_truth_fails(self):
        live = {k: v["upper"] for k, v in self.t["counters"].items()}
        live[cap(TA)] = 452   # one micro below the acknowledged + held spend
        v = self.verdicts(live, attested=live)
        failed = [x[1] for x in v if x[0] == "FAIL"]
        self.assertIn("attested_is_truth_upper." + cap(TA), failed)
        self.assertIn("live_not_below_truth." + cap(TA), failed)

    def test_spend_after_reopening_is_added_exactly(self):
        upper = {k: v["upper"] for k, v in self.t["counters"].items()}
        live = dict(upper)
        live[cap(TB)] += 35
        live[keycap(TB, KB)] += 35
        v = self.verdicts(live, attested=upper, plus={cap(TB): 35, keycap(TB, KB): 35})
        self.assertTrue(all(x[0] == "PASS" for x in v), v)
        v = self.verdicts(live, attested=upper)   # without declaring it, the extra 35 is a failure
        self.assertIn("live_equals_attested_plus_sent." + cap(TB), [x[1] for x in v if x[0] == "FAIL"])


class MembershipTest(unittest.TestCase):
    def setUp(self):
        self.t = oracle.truth(oracle.read_log(json.dumps(r) + "\n" for r in LOG), oracle.parse_counters(capture()))
        self.upper = {k: v["upper"] for k, v in self.t["counters"].items()}

    def test_a_counter_outside_its_epoch_set_is_skipped_not_passed(self):
        live = dict(self.upper)
        live[keycap(TA, KA2)] = 0   # a leftover value the gateway does not read
        members = set(self.upper) - {keycap(TA, KA2)}
        v = oracle.compare(self.t, oracle.counter_values(capture(live)), self.upper, {}, members)
        self.assertEqual([x[0] for x in v if x[1].endswith(keycap(TA, KA2))], ["PASS", "SKIP"])
        self.assertFalse([x for x in v if x[0] == "FAIL"])

    def test_a_counter_sent_to_after_reopening_must_be_a_member(self):
        members = set(self.upper) - {cap(TB)}
        v = oracle.compare(self.t, oracle.counter_values(capture(self.upper)), self.upper, {cap(TB): 35}, members)
        self.assertIn("sent_after_reopening_but_not_a_member." + cap(TB), [x[1] for x in v if x[0] == "FAIL"])


class CliTest(unittest.TestCase):
    def test_truth_then_compare_through_the_command_line(self):
        with tempfile.TemporaryDirectory() as d:
            d = pathlib.Path(d)
            (d / "log.jsonl").write_text("".join(json.dumps(r) + "\n" for r in LOG))
            (d / "failure.tsv").write_text("".join(capture()))
            truth = subprocess.run([sys.executable, str(HERE / "recovery-oracle.py"), "truth", "--log", str(d / "log.jsonl"),
                                    "--counters", str(d / "failure.tsv")], capture_output=True, text=True, check=True)
            (d / "truth.json").write_text(truth.stdout)
            upper = {k: v["upper"] for k, v in json.loads(truth.stdout)["counters"].items()}
            (d / "after.tsv").write_text("".join(capture(upper)))
            (d / "attested.tsv").write_text("".join(f"{k}\t{v}\n" for k, v in upper.items()))
            ok = subprocess.run([sys.executable, str(HERE / "recovery-oracle.py"), "compare", "--truth", str(d / "truth.json"),
                                 "--counters", str(d / "after.tsv"), "--attested", str(d / "attested.tsv")],
                                capture_output=True, text=True)
            self.assertEqual(ok.returncode, 0, ok.stdout + ok.stderr)
            (d / "after.tsv").write_text("".join(capture({**upper, cap(TA): 0})))
            bad = subprocess.run([sys.executable, str(HERE / "recovery-oracle.py"), "compare", "--truth", str(d / "truth.json"),
                                  "--counters", str(d / "after.tsv"), "--attested", str(d / "attested.tsv")],
                                 capture_output=True, text=True)
            self.assertEqual(bad.returncode, 1)


if __name__ == "__main__":
    unittest.main()
