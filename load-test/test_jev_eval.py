import copy
import importlib.util
import json
import os
import tempfile
import unittest
from pathlib import Path

spec_loader = importlib.util.spec_from_file_location('jev_eval', Path(__file__).with_name('jev-eval.py'))
jev = importlib.util.module_from_spec(spec_loader); spec_loader.loader.exec_module(jev)

HERE = Path(__file__).parent
SPEC = json.loads((HERE / 'jev-eval-spec.v1.json').read_text())
CASES = (HERE / 'jev-eval-cases.example.jsonl').read_text()


def runnable_spec(**over):
    s = copy.deepcopy(SPEC)
    s['dataset'].update({'identity': 'example-synthetic-r1', 'license': 'synthetic; no rights involved', 'provenance': 'shape example written by hand'})
    s.update(over)
    return s


class Files:
    def __init__(self, spec, cases=CASES):
        self.dir = tempfile.TemporaryDirectory()
        self.spec = os.path.join(self.dir.name, 'spec.json'); Path(self.spec).write_text(json.dumps(spec))
        self.cases = os.path.join(self.dir.name, 'cases.jsonl'); Path(self.cases).write_text(cases)
        self.out = os.path.join(self.dir.name, 'out')

    def run(self, *extra):
        rc = jev.main(['--spec', self.spec, '--cases', self.cases, '--out', self.out, *extra])
        result = json.loads(Path(self.out, 'results.json').read_text()) if rc == 0 else None
        return rc, result


class RefusalsTest(unittest.TestCase):
    def test_live_mode_refuses_before_any_work(self):
        f = Files(runnable_spec())
        rc, result = f.run('--mode', 'live')
        self.assertEqual(2, rc); self.assertIsNone(result)
        self.assertFalse(Path(f.out).exists())

    def test_the_shipped_spec_placeholders_refuse_a_run(self):
        with self.assertRaises(SystemExit): Files(copy.deepcopy(SPEC)).run()
        for field in ('identity', 'license', 'provenance'):
            s = runnable_spec(); s['dataset'][field] = '  '
            with self.assertRaises(SystemExit): Files(s).run()

    def test_a_label_outside_the_vocabulary_is_refused(self):
        odd = CASES + '{"id": "ex-odd", "split": "dev", "stratum": "plain", "label": "poetry", "outcomes": {"model-a": {"success": true, "cost_usd": 0, "latency_ms": 1}, "model-b": {"success": true, "cost_usd": 0, "latency_ms": 1}}}\n'
        with self.assertRaises(SystemExit): Files(runnable_spec(), odd).run()

    def test_a_case_in_two_splits_is_refused(self):
        dup = CASES + '{"id": "ex-001", "split": "held_out", "stratum": "plain", "label": "code", "outcomes": {"model-a": {"success": true, "cost_usd": 0, "latency_ms": 1}, "model-b": {"success": true, "cost_usd": 0, "latency_ms": 1}}}\n'
        with self.assertRaises(SystemExit): Files(runnable_spec(), dup).run()


class FakeRunTest(unittest.TestCase):
    def setUp(self):
        self.rc, self.result = Files(runnable_spec()).run()

    def test_runs_and_every_output_is_marked_synthetic_with_zero_paid_calls(self):
        self.assertEqual(0, self.rc)
        r = self.result
        self.assertTrue(r['synthetic']); self.assertEqual('synthetic-fake-transport', r['evidence_class'])
        self.assertEqual(0, r['calls']['live_calls']); self.assertEqual(0, r['calls']['paid_calls'])
        self.assertEqual(0, r['calls']['hint_arm_classifier_calls'])
        # two populations, like the gateway: every entry vs. what would reach the wire (skips excluded)
        self.assertEqual(8, r['calls']['fake_classifier_invocations'])
        self.assertEqual(6, r['calls']['fake_classifier_admitted_calls'])   # ex-004 tools, ex-005 unsupported
        self.assertIsNone(r['classification_cost']['usd'])
        self.assertIn('NONE', r['claim'])
        self.assertTrue(any('Java routing implementation' in l for l in r['limits']))
        self.assertTrue(any('priority only' in l for l in r['limits']))

    def test_deterministic_for_a_seed_and_different_across_seeds(self):
        a = Files(runnable_spec()).run('--seed', '7')[1]; b = Files(runnable_spec()).run('--seed', '7')[1]
        for k in ('splits', 'calls', 'policy_sha256'): self.assertEqual(a[k], b[k])
        c = Files(runnable_spec()).run('--seed', '8')[1]
        self.assertNotEqual(a['seed'], c['seed'])

    def test_dev_and_held_out_are_separate_and_held_out_is_invalid_while_unfrozen(self):
        splits = self.result['splits']
        self.assertEqual({'dev', 'held_out'}, set(splits))
        self.assertEqual(5, splits['dev']['cases']); self.assertEqual(3, splits['held_out']['cases'])
        self.assertTrue(splits['dev']['held_out_valid']); self.assertFalse(splits['held_out']['held_out_valid'])
        frozen = Files(runnable_spec(policy={**SPEC['policy'], 'frozen': True})).run()[1]
        self.assertTrue(frozen['splits']['held_out']['held_out_valid']); self.assertTrue(frozen['policy_frozen'])

    def test_tools_and_unsupported_cases_are_skipped_never_classified(self):
        dev = self.result['splits']['dev']
        self.assertGreaterEqual(dev['skip_rate'] * dev['cases'], 2 - 1e-9)   # ex-004 tools, ex-005 unsupported
        self.assertNotIn('extract', dev['confusion'])                         # the unsupported case never got a label

    def test_arms_report_success_with_an_interval_cost_and_latency(self):
        for split in self.result['splits'].values():
            for arm in ('baseline', 'hint', 'jev'):
                a = split['arms'][arm]
                self.assertIn('task_success_interval', a); self.assertEqual('wilson-95', a['task_success_interval']['method'])
                self.assertLessEqual(a['task_success_interval']['low'], a['task_success_rate'])
                self.assertGreaterEqual(a['task_success_interval']['high'], a['task_success_rate'])
                self.assertIsNotNone(a['latency_ms_p50']); self.assertGreaterEqual(a['cost_usd_total'], 0)
            self.assertIn('decisions_moved_off_first', split['arms']['jev'])


class RuleTest(unittest.TestCase):
    def test_the_pick_never_leaves_the_candidates(self):
        self.assertEqual(('model-b', 'ranked'), jev.pick({'code': ['not-here', 'model-b']}, 'code', ['model-a', 'model-b']))
        self.assertEqual(('model-a', 'first'), jev.pick({'code': ['not-here']}, 'code', ['model-a', 'model-b']))
        self.assertEqual(('model-a', 'first'), jev.pick({'code': ['model-a', 'model-b']}, 'code', ['model-a', 'model-b']))
        self.assertEqual(('model-a', 'first'), jev.pick({}, None, ['model-a', 'model-b']))

    def test_wilson_interval_is_bounded_and_empty_for_no_cases(self):
        self.assertIsNone(jev.wilson(0, 0))
        w = jev.wilson(30, 30); self.assertLess(w['low'], 1.0); self.assertEqual(1.0, w['high'])
        z = jev.wilson(0, 30); self.assertEqual(0.0, z['low']); self.assertGreater(z['high'], 0.0)

    def test_the_fake_classifier_marks_itself_and_abstains_on_unknown_and_low_confidence(self):
        c = jev.FakeClassifier(runnable_spec(), 1)
        v = c.classify({'id': 'x', 'label': 'unknown', 'outcomes': {}})
        self.assertTrue(v['synthetic']); self.assertEqual('abstained', v['outcome']); self.assertEqual('unknown_task', v['reason'])
        outcomes = {c.classify({'id': f'c{i}', 'label': 'code', 'outcomes': {}})['outcome'] for i in range(200)}
        self.assertTrue(outcomes <= {'classified', 'abstained'})
        self.assertIn('abstained', outcomes)   # low confidence is reachable in the synthetic distribution
        self.assertEqual('skipped', c.classify({'id': 't', 'label': 'code', 'tools': True, 'outcomes': {}})['outcome'])


class LiveSeamTest(unittest.TestCase):
    """Quality-guarded routing S1: the live arm reads the served model from the gateway, never from pick()."""

    def test_a_response_without_the_served_model_is_refused(self):
        with self.assertRaises(SystemExit):
            jev.live_observation('c1', 200, {'X-Pointsman-Request-ID': 'r1'})
        with self.assertRaises(SystemExit):
            jev.live_observation('c1', 200, {'X-Provider-Model': 'm'})

    def test_the_served_model_is_the_gateway_header(self):
        o = jev.live_observation('c1', 200, {'X-Provider-Model': 'model-b', 'X-Pointsman-Request-ID': 'r1'}, True)
        self.assertEqual(o['served_model'], 'model-b')
        self.assertEqual(jev.summarize_live([o]), {'model-b': {'n': 1, 'labelled': 1, 'success': 1}})

    def test_summarize_live_never_routes_locally(self):
        import ast, inspect
        tree = ast.parse(inspect.getsource(jev.summarize_live) + inspect.getsource(jev.live_observation))
        called = {n.func.id for n in ast.walk(tree) if isinstance(n, ast.Call) and isinstance(n.func, ast.Name)}
        self.assertNotIn('pick', called)
        self.assertNotIn('FakeClassifier', called)

    def test_a_non_gateway_observation_is_refused(self):
        with self.assertRaises(SystemExit):
            jev.summarize_live([{'case': 'c', 'served_model': 'm', 'success': True, 'source': 'simulation'}])


if __name__ == '__main__':
    unittest.main()
