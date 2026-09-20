import importlib.util
from pathlib import Path
import tempfile
import unittest
from types import SimpleNamespace
spec=importlib.util.spec_from_file_location('live',Path(__file__).with_name('live-matrix.py'))
live=importlib.util.module_from_spec(spec); spec.loader.exec_module(live)


class LiveGuardTest(unittest.TestCase):
    def test_unreadable_spend_never_defaults_to_zero(self):
        with self.assertRaises(OSError): live.read_spend('/nonexistent/pointsman-spend')

    def test_invalid_or_stale_spend_is_refused(self):
        with tempfile.TemporaryDirectory() as root:
            p=Path(root,'spend')
            for value in ('', 'NaN', 'inf', '-1', 'invalid'):
                p.write_text(value)
                with self.assertRaises(ValueError): live.read_spend(str(p))
            p.write_text('0.01')
            self.assertEqual(.01, live.read_spend(str(p)))
            live.os.utime(p,(1,1))
            with self.assertRaises(ValueError): live.read_spend(str(p))

    def test_ceiling_stop_is_an_incomplete_matrix_not_a_pass(self):
        with tempfile.TemporaryDirectory() as root:
            p=Path(root,'spend'); p.write_text('5')
            run=live.Run(root,5)
            args=SimpleNamespace(spend=str(p),meter_max_age_seconds=15)
            live.live_cases(None,run,'test','model',{},args)
            self.assertEqual(1,len(run.failures()))

    def test_prose_only_does_not_qualify_tools(self):
        self.assertFalse(live.valid_tool_calls(None))
        self.assertFalse(live.valid_tool_calls([]))
        self.assertFalse(live.valid_tool_calls([{'id':'id','type':'function','function':{'name':'get_weather','arguments':'bad'}}]))
        self.assertTrue(live.valid_tool_calls([{'id':'id','type':'function','function':{'name':'get_weather','arguments':'{"city":"Helsinki"}'}}]))


    def test_provider_failure_does_not_pass_accepted_controls(self):
        class UnavailableGateway:
            def chat(self, *args, **kwargs): return 503, {}, {}, 'database_unavailable'
            def get(self, path): return 200, {'data':[{'id':'model'}]}
            def post_raw(self, path, body): return 404
        with tempfile.TemporaryDirectory() as root:
            run=live.Run(root,5)
            live.contract_cases(UnavailableGateway(),run,'model')
            positive=[r for r in run.results if r['case'].endswith('_accepted')]
            self.assertEqual(4,len(positive))
            self.assertTrue(all(not r['ok'] for r in positive))


class FallbackMembershipTest(unittest.TestCase):
    """An unknown model must resolve to a member of the ALLOW SET, not merely to some name.

    The shipped policy is unknown-model: fallback-to-allowed - "never 400 while E(r) has a
    member". The promise is membership. A check that only asks "did a model name come back"
    passes a gateway that resolved to something nobody granted, which is the failure mode worth
    catching: silent substitution outside the permitted set."""

    class Gateway:
        def __init__(self, served):
            self.served = served
            self.listed = ['gpt-4o-mini', 'claude-haiku-4-5-20251001']

        def chat(self, body, cid, **kw):
            if 'model' not in body or body['model'] == 'model-that-does-not-exist':
                return 200, {}, {'model': self.served, 'choices': [{'message': {'content': 'ok'}}],
                                 'usage': {'total_tokens': 3}}, None
            return 400, {}, {}, 'unsupported_request_control'

        def get(self, path):
            return 200, {'data': [{'id': m} for m in self.listed]}

        def post_raw(self, path, body):
            return 404

    def cases_named(self, served):
        with tempfile.TemporaryDirectory() as root:
            run = live.Run(root, 5)
            live.contract_cases(self.Gateway(served), run, 'gpt-4o-mini')
            return {r['case']: r for r in run.results if 'falls_back' in r['case']}

    def test_fallback_to_a_model_outside_the_allow_set_fails(self):
        results = self.cases_named('a-model-nobody-granted')
        self.assertTrue(results, 'the fallback cases must exist')
        for name, r in results.items():
            self.assertFalse(r['ok'], '%s passed on a non-member model: %s' % (name, r['detail']))

    def test_fallback_to_a_member_of_the_allow_set_passes(self):
        results = self.cases_named('gpt-4o-mini')
        self.assertTrue(results)
        for name, r in results.items():
            self.assertTrue(r['ok'], '%s failed on a legitimate member: %s' % (name, r['detail']))


class StreamedToolCallShapeTest(unittest.TestCase):
    """A streamed tool call must be WELL FORMED, not merely present.

    The non-streaming path validates structure through valid_tool_calls. The streamed path only
    parsed the arguments string, so a delta carrying a call with no function name, or no id, or
    the wrong type counted as a complete tool call. A client cannot dispatch any of those."""

    class Gateway:
        def __init__(self, deltas):
            self.deltas = deltas

        def chat(self, body, cid, stream=False, read_chunks=None):
            if not stream:
                return 200, {}, {'choices': [{'finish_reason': 'tool_calls', 'message': {
                    'tool_calls': [{'id': 'c1', 'type': 'function', 'function': {
                        'name': 'get_weather', 'arguments': '{"city":"Helsinki"}'}}]}}],
                    'usage': {'total_tokens': 5}}, None
            return 200, {}, {'events': [__import__('json').dumps(d) for d in self.deltas],
                             'done': True, 'cancelled': False}, None

        def get(self, path):
            return 200, {'data': [{'id': 'model'}]}

        def post_raw(self, path, body):
            return 404

    @staticmethod
    def delta(calls):
        return {'choices': [{'delta': {'tool_calls': calls}}]}

    def shape_case(self, deltas):
        with tempfile.TemporaryDirectory() as root:
            meter = Path(root, 'spend')
            meter.write_text('0.01')          # a fresh, valid meter: the guard refuses a stale one
            run = live.Run(root, 5)
            args = SimpleNamespace(spend=str(meter), meter_max_age_seconds=3600, max_tokens=64,
                                   tool_max_tokens=256, tool_choice='auto')
            live.live_cases(self.Gateway(deltas), run, 'openai', 'model', {'usd': 0.0}, args)
            found = [r for r in run.results if r['case'].endswith('_streamed_tool_call_assembled')]
            self.assertEqual(1, len(found), 'the streamed shape case must run exactly once')
            return found[0]

    def test_a_call_with_no_function_name_is_not_a_tool_call(self):
        r = self.shape_case([self.delta([{'id': 'c1', 'type': 'function',
                                          'function': {'arguments': '{"city":"Oslo"}'}}])])
        self.assertFalse(r['ok'], 'a nameless call was accepted: %s' % r['detail'])

    def test_unparseable_arguments_are_not_a_tool_call(self):
        r = self.shape_case([self.delta([{'id': 'c1', 'type': 'function',
                                          'function': {'name': 'get_weather', 'arguments': '{not json'}}])])
        self.assertFalse(r['ok'], 'malformed arguments were accepted: %s' % r['detail'])

    def test_progressive_fragments_are_not_an_assembled_chunk(self):
        r = self.shape_case([
            self.delta([{'id': 'c1', 'type': 'function', 'function': {'name': 'get_weather', 'arguments': '{"ci'}}]),
            self.delta([{'id': 'c1', 'type': 'function', 'function': {'arguments': 'ty":"Oslo"}'}}]),
        ])
        self.assertFalse(r['ok'], 'progressive fragments were accepted: %s' % r['detail'])

    def test_one_well_formed_assembled_call_passes(self):
        r = self.shape_case([self.delta([{'id': 'c1', 'type': 'function',
                                          'function': {'name': 'get_weather', 'arguments': '{"city":"Oslo"}'}}])])
        self.assertTrue(r['ok'], 'a well-formed assembled call was rejected: %s' % r['detail'])


class OnboardingPayloadSchemaTest(unittest.TestCase):
    """The payloads this harness actually sends, checked against the schema the registry enforces.

    A whole matrix run was lost to `capabilities: {"tools": true}`, which is not the schema:
    CapabilityVector accepts input_modalities, output_modalities and features, with tool support
    expressed as TOOLS inside features. The registry refused four of five providers and the run
    cost six minutes and a rebuild to discover it.

    The vocabulary is read FROM THE JAVA SOURCE rather than restated here, so the day someone adds
    a capability or renames a feature this test follows them instead of quietly going stale."""

    def setUp(self):
        self.script = Path(__file__).with_name('run-live-matrix.sh').read_text()
        root = Path(__file__).resolve().parents[1]
        self.vector = (root / 'gateway/src/main/java/dev/pointsman/gateway/registry'
                              '/CapabilityVector.java').read_text()

    def schema_keys(self):
        import re
        m = re.search(r'SCHEMA_V1_KEYS\s*=\s*Set\.of\(([^)]*)\)', self.vector, re.S)
        self.assertIsNotNone(m, 'SCHEMA_V1_KEYS not found in CapabilityVector.java')
        return set(re.findall(r'"([^"]+)"', m.group(1)))

    def feature_names(self):
        import re
        m = re.search(r'enum Feature \{(.*?)\}', self.vector, re.S)
        self.assertIsNotNone(m, 'enum Feature not found in CapabilityVector.java')
        body = re.sub(r'//[^\n]*', '', m.group(1))
        return {t.strip() for t in body.split(',') if t.strip() and t.strip().isupper()}

    def model_payloads(self):
        """Every model payload the script sends, with shell variables neutralised."""
        import json
        import re
        out = []
        for raw in re.findall(r'"(\{\\"provider_name.*?\})"', self.script):
            text = raw.replace('\\"', '"')
            text = re.sub(r'\$[A-Z_]+', 'PLACEHOLDER', text)
            out.append(json.loads(text))
        return out

    def test_the_script_actually_sends_model_payloads(self):
        self.assertGreaterEqual(len(self.model_payloads()), 5,
                                'expected one model payload per onboarded vendor')

    def test_every_capability_key_is_in_the_registry_schema(self):
        allowed = self.schema_keys()
        self.assertIn('features', allowed)
        for payload in self.model_payloads():
            for key in (payload.get('capabilities') or {}):
                self.assertIn(key, allowed,
                              "model %s declares capability key %r; the registry accepts only %s"
                              % (payload.get('model_id'), key, sorted(allowed)))

    def test_every_declared_feature_is_a_real_feature(self):
        known = self.feature_names()
        self.assertIn('TOOLS', known)
        for payload in self.model_payloads():
            for feature in (payload.get('capabilities') or {}).get('features', []):
                self.assertIn(feature, known,
                              "model %s declares feature %r; CapabilityVector defines %s"
                              % (payload.get('model_id'), feature, sorted(known)))

    def test_no_claude_row_declares_tools(self):
        # The write door refuses a claude-* row claiming tools, and the adapter answers in prose.
        # Declaring it would be refused at onboarding, which is how the matrix lost a vendor once.
        for payload in self.model_payloads():
            if str(payload.get('model_id', '')).startswith('claude'):
                features = (payload.get('capabilities') or {}).get('features', [])
                self.assertNotIn('TOOLS', features,
                                 'the Anthropic row must not declare TOOLS; the door refuses it')


class ToolProfileRecordedTest(unittest.TestCase):
    """The tool profile must reach the structured evidence, not only the console.

    It did not, the first time: the assignment was written against a line of console text that
    had since changed, so live-matrix.json carried an empty profile while the status line looked
    correct. A tool result cannot be interpreted without the profile that produced it - the same
    vendor returns a call with tool_choice auto and is refused outright with required - so an
    empty one is a silently unusable result rather than a cosmetic gap."""

    def test_the_profile_is_written_into_the_evidence(self):
        import json
        with tempfile.TemporaryDirectory() as root:
            run = live.Run(root, 5)
            run.tool_profile = {'tool_choice': 'auto', 'tool_max_tokens': 256,
                                'general_max_tokens': 64}
            run.write()
            written = json.loads(Path(root, 'live-matrix.json').read_text())
            self.assertEqual(run.tool_profile, written.get('tool_profile'))

    def test_main_sets_the_profile_from_the_arguments(self):
        # Guards the wiring itself: the console print and the recorded value must come from the
        # same arguments, which is exactly what drifted apart.
        source = Path(live.__file__).read_text()
        after_run = source[source.index('run = Run(args.evidence'):]
        self.assertIn('run.tool_profile', after_run.split('contract_cases')[0],
                      'main() must set run.tool_profile before any case runs')
        for field in ('args.tool_choice', 'args.tool_max_tokens', 'args.max_tokens'):
            self.assertIn(field, after_run.split('contract_cases')[0],
                          'the recorded profile must come from %s' % field)


class OnboardingTest(unittest.TestCase):
    def exercise(self, seeded, adapter='openai'):
        import os
        import subprocess
        script = Path(__file__).with_name('run-live-matrix.sh').read_text()
        function = script[script.index('onboard() {'):script.index('\nsay "ONBOARD"')]
        with tempfile.TemporaryDirectory() as root:
            stub=Path(root,'curl')
            stub.write_text('''#!/usr/bin/env python3
import json,os,sys
args=sys.argv[1:]; method=args[args.index('-X')+1] if '-X' in args else 'GET'
url=next(a for a in args if a.startswith('http'))
seeded=os.environ['SEEDED']=='yes'
if method=='GET' and url.endswith('/providers'):
 print(json.dumps([{'id':'provider-id','name':'openai'}] if seeded else []))
elif method=='GET' and url.endswith('/models'):
 print(json.dumps([{'id':'model-id','provider_name':'openai','model_id':'gpt-test'}] if seeded else []))
elif method=='POST' and url.endswith('/probe?model=gpt-test'):
 if os.environ['ADAPTER']!='openai_compatible': sys.exit(22)
 from pathlib import Path
 Path(os.environ['PROBE_MARKER']).write_text('probed named model')
 print('{"probe_status":"ok"}')
elif method=='POST' and url.endswith('/providers'):
 if seeded: sys.exit(22)
 print('{"id":"new-provider-id"}')
elif method=='POST' and url.endswith('/models'):
 if seeded: sys.exit(22)
 print('{}')
elif method=='PUT': print('{}')
else: sys.exit(22)
''')
            stub.chmod(0o755)
            code='set -euo pipefail\nAPI=http://fixture/admin/registry\nADMIN=(-u fixture:fixture)\nONBOARDED=""\nsay() { :; }\n'
            code+=function+f'''\nonboard openai '{{"adapter_type":"{adapter}"}}' '{{}}' '{{}}' gpt-test\n[ "$ONBOARDED" = "openai=gpt-test," ]\n'''
            result=subprocess.run(['bash','-c',code],capture_output=True,text=True,
                                  env={**os.environ,'PATH':root+os.pathsep+os.environ['PATH'],
                                       'SEEDED':'yes' if seeded else 'no','ADAPTER':adapter,
                                       'PROBE_MARKER':str(Path(root,'probed'))})
            self.assertEqual(0,result.returncode,result.stderr)
            self.assertEqual(adapter=='openai_compatible',Path(root,'probed').exists())

    def test_migration_seeded_provider_and_model_are_updated(self): self.exercise(True)
    def test_unseeded_provider_and_model_are_created(self): self.exercise(False)

    def test_compatible_adapter_probes_the_declared_model(self): self.exercise(False,'openai_compatible')


class RestrictedAuthorizationTest(unittest.TestCase):
    def exercise(self, served='permitted', listed='permitted', deny=True):
        class Gateway:
            def get(self, path): return 200, {'data':[{'id':listed,'object':'model'}]}
            def chat(self, body, cid):
                if body.get('model') == 'forbidden' and deny:
                    return 403, {}, {}, 'model_not_allowed'
                return 200, {'x-request-id':cid}, {'model':served,'choices':[{}]}, None
        with tempfile.TemporaryDirectory() as root:
            run=live.Run(root,5)
            live.restricted_cases(Gateway(),run,{'permitted'},'forbidden')
            return run.results

    def test_shared_listing_and_routing_bug_does_not_define_its_own_expectation(self):
        results=self.exercise(served='forbidden',listed='forbidden',deny=False)
        self.assertTrue(all(not r['ok'] for r in results))

    def test_restricted_discovery_fallbacks_and_denial_pass(self):
        self.assertTrue(all(r['ok'] for r in self.exercise()))
