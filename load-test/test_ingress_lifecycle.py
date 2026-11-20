"""Shell lifecycle tests with fake commands. No listener, firewall mutation or load."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

STUB = r'''#!/usr/bin/env python3
import json,os,sys
from pathlib import Path
root=Path(os.environ['STUB_STATE'])
cmd=Path(sys.argv[0]).name
args=sys.argv[1:]
with (root/'calls').open('a') as f: f.write(json.dumps([cmd,*args])+'\n')
if cmd=='docker':
    if args[:2]==['ps','--format'] and (root/'nginx').exists(): print('ingress-tls')
    if args[:1]==['run']: (root/'nginx').write_text('running')
    if args[:2]==['rm','-f']:
        if os.environ.get('REFUSE_NGINX_STOP')=='yes': sys.exit(1)
        (root/'nginx').unlink(missing_ok=True)
    if args[:1]==['exec']: print('PONG')
    if args[:1]==['logs'] and os.environ.get('REFUSE_LOGS')=='yes': sys.exit(1)
elif cmd=='iptables':
    path=root/'rules'
    rows=json.loads(path.read_text()) if path.exists() else []
    if args[:1]==['-S']:
        print('\n'.join(' '.join(r) for r in rows))
    elif args[:1]==['-I']:
        if os.environ.get('REFUSE_FIREWALL')=='yes': sys.exit(1)
        rows.append(args[3:]); path.write_text(json.dumps(rows))
    elif args[:1]==['-D']:
        row=args[2:]
        if row not in rows: sys.exit(1)
        rows.remove(row); path.write_text(json.dumps(rows))
elif cmd=='curl':
    if os.environ.get('REFUSE_HEALTH')=='yes' and any('/actuator/health' in a for a in args): sys.exit(22)
    if '-o' in args: Path(args[args.index('-o')+1]).write_text('{"status":"UP"}')
    elif any('ipify' in arg for arg in args): print('198.51.100.10')
    else: print('{"id":"org-id","key":"test-key"}')
'''


class LifecycleTest(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.root=Path(self.tmp.name); self.tree=self.root/'repo'/'load-test'; self.tree.mkdir(parents=True)
        self.bin=self.root/'bin'; self.bin.mkdir()
        self.evidence=self.root/'evidence'; self.evidence.mkdir()
        for name in ('run-ingress.sh','ingress-verdict.py','provenance-guard.sh'):
            shutil.copy(Path(__file__).with_name(name),self.tree/name)
        # The runner now refuses to start traffic from a tree that cannot identify itself, so the
        # staged tree is a real commit rather than loose files. That is the condition under test
        # everywhere else; weakening it here would test a runner nobody deploys.
        subprocess.run(['git','init','-q',str(self.tree.parent)],check=True)
        for name in ('docker','iptables','curl','openssl','flock','sleep'):
            path=self.bin/name; path.write_text(STUB); path.chmod(0o755)
        for name in ('run-gateways.sh','stop-gateways.sh'):
            path=self.tree/name; path.write_text('#!/bin/sh\nexit 0\n'); path.chmod(0o755)
        (self.tree/'evidence-capture.sh').write_text('''capture_evidence() { :; }
reconcile_evidence() { :; }
teardown_allowed() { return 0; }
preserve_stores() { :; }
apply_evidence_verdict() { :; }
''')
        subprocess.run(['git','-C',str(self.tree.parent),'add','-A'],check=True)
        subprocess.run(['git','-C',str(self.tree.parent),'-c','user.email=t@t','-c','user.name=t',
                        '-c','commit.gpgsign=false','commit','-qm','staged'],check=True)
        self.env={**os.environ,'PATH':str(self.bin)+os.pathsep+os.environ['PATH'],
                  'STUB_STATE':str(self.root),'EVIDENCE':str(self.evidence),
                  'INGRESS_ALLOW_IP':'203.0.113.7'}

    def run_mode(self,mode,env=None):
        return subprocess.run(['bash',str(self.tree/'run-ingress.sh'),mode],env=env or self.env,
                              capture_output=True,text=True,timeout=20)

    def calls(self): return [json.loads(r) for r in (self.root/'calls').read_text().splitlines()]

    def test_allowlist_precedes_listener_and_down_restores_original_settings(self):
        up=self.run_mode('up'); self.assertEqual(0,up.returncode,up.stdout+up.stderr)
        config=(self.evidence/'tls'/'nginx.conf').read_text()
        self.assertIn('$http_x_request_id', config)
        self.assertIn('$upstream_addr', config)
        self.assertNotIn('$http_authorization', config)
        calls=self.calls()
        allow=max(i for i,c in enumerate(calls) if c[:2]==['iptables','-I'])
        listen=next(i for i,c in enumerate(calls) if c[:2]==['docker','run'])
        self.assertLess(allow,listen)
        down_env={**self.env,'INGRESS_ALLOW_IP':'203.0.113.99','TLS_PORT_A':'9443','PROJECT':'wrong'}
        down=self.run_mode('down',down_env)
        # Missing traffic evidence fails even though the accounting stub reports no problem.
        self.assertEqual(20,down.returncode,down.stdout+down.stderr)
        calls=self.calls()
        removed=next(i for i,c in enumerate(calls[listen:],listen) if c[:3]==['docker','rm','-f'])
        unguarded=next(i for i,c in enumerate(calls[listen:],listen) if c[:2]==['iptables','-D'])
        captured=next(i for i,c in enumerate(calls[listen:],listen) if c[:2]==['docker','logs'])
        self.assertLess(captured,removed)
        self.assertLess(removed,unguarded)
        self.assertEqual([],json.loads((self.root/'rules').read_text()))
        self.assertIn('FAIL', (self.evidence/'status').read_text())

    def test_runtime_log_capture_failure_cannot_skip_cleanup(self):
        self.assertEqual(0,self.run_mode('up').returncode)
        result=self.run_mode('down',{**self.env,'REFUSE_LOGS':'yes'})
        self.assertEqual(17,result.returncode,result.stdout+result.stderr)
        self.assertFalse((self.root/'nginx').exists())
        self.assertEqual([],json.loads((self.root/'rules').read_text()))

    def test_firewall_failure_never_opens_a_listener(self):
        result=self.run_mode('up',{**self.env,'REFUSE_FIREWALL':'yes'})
        self.assertNotEqual(0,result.returncode)
        self.assertFalse(any(c[:2]==['docker','run'] for c in self.calls()))

    def test_failed_listener_stop_retains_allowlist(self):
        self.assertEqual(0,self.run_mode('up').returncode)
        result=self.run_mode('down',{**self.env,'REFUSE_NGINX_STOP':'yes'})
        self.assertEqual(16,result.returncode)
        self.assertTrue(json.loads((self.root/'rules').read_text()))

    def test_failed_setup_retains_allowlist_if_listener_stop_fails(self):
        result=self.run_mode('up',{**self.env,'REFUSE_HEALTH':'yes','REFUSE_NGINX_STOP':'yes'})
        self.assertEqual(14,result.returncode,result.stdout+result.stderr)
        self.assertTrue(json.loads((self.root/'rules').read_text()))
        self.assertTrue((self.root/'nginx').exists())
        self.assertIn('listener stop unconfirmed, firewall and stores retained',
                      (self.evidence/'status').read_text())

    def test_dirty_tree_cannot_prevent_cleanup_or_rewrite_startup_identity(self):
        self.assertEqual(0, self.run_mode('up').returncode)
        original = (self.evidence/'PROVENANCE.json').read_bytes()
        with (self.tree/'ingress-verdict.py').open('a') as f: f.write('\n# changed after up\n')
        down = self.run_mode('down')
        self.assertEqual(21, down.returncode, down.stdout+down.stderr)
        self.assertFalse((self.root/'nginx').exists())
        self.assertEqual([], json.loads((self.root/'rules').read_text()))
        self.assertEqual(original, (self.evidence/'PROVENANCE.json').read_bytes())
        self.assertTrue(json.loads((self.evidence/'PROVENANCE-END.json').read_text())['problems'])

    def test_second_up_preserves_original_provenance(self):
        self.assertEqual(0, self.run_mode('up').returncode)
        original = (self.evidence/'PROVENANCE.json').read_bytes()
        self.assertNotEqual(0, self.run_mode('up').returncode)
        self.assertEqual(original, (self.evidence/'PROVENANCE.json').read_bytes())

    def test_untracked_source_refuses_startup(self):
        (self.tree/'untracked.py').write_text('print("unreviewed")')
        result = self.run_mode('up')
        self.assertEqual(2, result.returncode)
        self.assertIn('unexpected untracked inputs', result.stderr)
        self.assertFalse((self.root/'nginx').exists())

    def test_ignored_source_refuses_startup(self):
        (self.tree.parent/'.git/info/exclude').write_text('untracked.py\n')
        (self.tree.parent/'untracked.py').write_text('print("unreviewed")')
        self.assertEqual(2, self.run_mode('up').returncode)

    def test_known_build_output_is_allowed(self):
        target = self.tree.parent/'gateway/target'; target.mkdir(parents=True)
        (target/'built.jar').write_text('generated')
        self.assertEqual(0, self.run_mode('up').returncode)
