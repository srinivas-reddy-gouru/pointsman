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
            code='set -euo pipefail\nAPI=http://fixture/admin/registry\nADMIN=()\nONBOARDED=""\nsay() { :; }\n'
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
