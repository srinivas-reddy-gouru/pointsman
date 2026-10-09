"""Review 49, F3: an acceptance case can never PASS without its complete frozen assertion set."""
import importlib.util
import json
import pathlib
import unittest

HERE = pathlib.Path(__file__).parent
SPEC = importlib.util.spec_from_file_location("summary", HERE / "recovery-acceptance-summary.py")
summary = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(summary)
MANIFEST = json.loads((HERE / "recovery-acceptance-cases.json").read_text())
EXTERNAL = {t for c in MANIFEST["cases"].values() for t in c.get("external", [])}


def all_pass():
    names = []
    for case in MANIFEST["cases"].values():
        for n in summary.required(case):
            if n not in names:
                names.append(n)
    return [f"PASS\t{n}\texpected=x\tactual=x\n" for n in names]


def results(lines, external=EXTERNAL):
    return dict((c, v) for c, v, _ in summary.decide(MANIFEST, lines, external))


class SummaryTest(unittest.TestCase):
    def test_the_frozen_manifest_has_every_case_and_a_complete_run_passes(self):
        self.assertEqual(set(MANIFEST["cases"]),
                         {"seed", "oracle", "R1", "R2", "R3", "R4", "R5", "R6", "R7", "R8", "R9", "R10", "F4"})
        self.assertEqual(set(results(all_pass()).values()), {"PASS"})

    def test_removing_any_single_critical_assertion_prevents_acceptance(self):
        lines = all_pass()
        for i in range(len(lines)):
            r = results(lines[:i] + lines[i + 1:])
            self.assertIn("INCOMPLETE", r.values(), lines[i])

    def test_a_failed_or_duplicated_assertion_is_fail(self):
        lines = all_pass()
        failed = [l.replace("PASS", "FAIL", 1) if "lease_probe_window" in l else l for l in lines]
        self.assertEqual(results(failed)["R9"], "FAIL")
        dup = lines + [l for l in lines if "attest.org_a" in l][:1]
        self.assertIn("FAIL", results(dup).values())

    def test_r9_missing_its_lease_window_is_incomplete(self):
        # the drill emits none of the three lease checks when the restart outlasts the lease
        lines = [l for l in all_pass() if "lease_probe_window" not in l and "refused_inside_the_lease" not in l
                 and "no_provider_call_inside_the_lease" not in l]
        self.assertEqual(results(lines)["R9"], "INCOMPLETE")

    def test_r7_without_the_expired_replay_evidence_is_incomplete(self):
        self.assertEqual(results(all_pass(), external=None)["R7"], "INCOMPLETE")
        self.assertEqual(results(all_pass(), external=EXTERNAL - {sorted(EXTERNAL)[0]})["R7"], "INCOMPLETE")

    def test_a_case_requiring_nothing_fails(self):
        self.assertEqual(summary.decide({"cases": {"X": {"labels": [], "checks": []}}}, [], set())[0][1], "FAIL")


if __name__ == "__main__":
    unittest.main()


class ManifestMatchesTheDrillTest(unittest.TestCase):
    """Every mandatory check the manifest names is emitted by some `check` call in the drill (static), so a typo cannot
    leave a case permanently INCOMPLETE on the host."""

    # longest-prefix variables first: "$role" and "$r9" before "$r"
    VARS = (("$role", r"(org_[abc]|held_pos|held_neg)"), ("$r9", r"acceptance\.restore-[ab]\.r9"),
            ("$r", r"acceptance\.restore-[ab]"), ("acceptance.$1", r"acceptance\.restore-[ab]"),
            ("$label", r"restore-[ab]"), ("$2", r"after-(reopen|restart)"), ("$1", r"[0-9]"), ("$i", r"[0-9]+"))

    def patterns(self):
        import re
        pats = []
        for f in ("recovery-acceptance.sh", "run-backup-restore.sh"):
            for m in re.finditer(r'\bcheck (?:"([^"]+)"|([A-Za-z0-9_.$-]+))', (HERE / f).read_text()):
                t = m.group(1) or m.group(2)
                holders = {}
                for n, (var, rx) in enumerate(self.VARS):
                    if var in t:
                        holders[f"@{n}@"] = rx
                        t = t.replace(var, f"@{n}@")
                p = re.escape(t)
                for h, rx in holders.items():
                    p = p.replace(re.escape(h), rx)
                pats.append(re.compile("^" + p + "$"))
        return pats

    def test_every_required_check_has_an_emitter(self):
        pats = self.patterns()
        missing = [name for case in MANIFEST["cases"].values() for name in summary.required(case)
                   if not any(p.match(name) for p in pats)]
        self.assertEqual(missing, [])

    def test_the_matcher_itself_rejects_a_misspelled_name(self):
        pats = self.patterns()
        self.assertFalse(any(p.match("acceptance.restore-b.r9.lease_probe_windw") for p in pats))
