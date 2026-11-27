"""Control tests. Compose rendering is real; engine/HTTP startup is explicitly simulated."""
import contextlib
import hashlib
import importlib.machinery
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch

HERE = Path(__file__).resolve().parents[1]
loader = importlib.machinery.SourceFileLoader('installer', str(HERE / 'pointsman'))
spec = importlib.util.spec_from_loader(loader.name, loader)
m = importlib.util.module_from_spec(spec); loader.exec_module(m)
BUNDLE = Path(os.environ['POINTSMAN_TEST_BUNDLE'])
# Capture the fixture's initial trust anchor once; mutation tests must not recompute it.
m.BASE_SUMS = hashlib.sha256((BUNDLE/'SHA256SUMS').read_bytes()).hexdigest()
COMPOSE = shutil.which('docker-compose')
HOST = {'engine_id':'test-engine', 'endpoint':'unix:///test.sock', 'available_memory_bytes':32*m.GIB, 'free_bytes':64*m.GIB}

class OfflineCommands(m.Commands):
    def __init__(self): super().__init__(); self.calls=[]; self.resources={}; self.fail_up=False
    def docker(self, *args, **kw):
        self.calls.append([str(x) for x in args])
        if args[0] in ('container','volume','network'):
            if args[1]=='ls': return '\n'.join(self.resources.get(args[0],{}))
            return json.dumps(list(self.resources.get(args[0],{}).values()))
        if args[0]=='compose':
            if 'up' in args:
                if self.fail_up: raise m.InstallError('COMMAND_FAILED','Injected startup failure')
                return ''
            if 'stop' in args: return ''
            if 'config' in args:
                return super().run([COMPOSE, *args[1:]], **kw)
        raise AssertionError(('Unexpected Docker operation',args))
    def run(self, args, **kw):
        args=list(map(str,args)); self.calls.append(args)
        if any(x.endswith('/publication_verify.py') for x in args):
            # Artifact network verification is not tested by this local stub.
            Path(args[7]).write_text(json.dumps({'pass':True,'fixture':'not-live-image-proof'}))
            return ''
        if any(x.endswith('/local_image_verify.py') for x in args):
            Path(args[-1]).write_text(json.dumps({'pass':True,'fixture':'not-live-image-proof'}))
            return ''
        return super().run(args,**kw)

class InstallerTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='pm-installer-controls-')
        self.base=Path(self.temp.name).resolve(); self.root=self.base/'install'
        self.args=m.parser().parse_args(['install','--directory',str(self.root),'--bundle',str(BUNDLE),'--yes','--project','pm-control','--port','18931','--dashboard-port','18932'])
        self.commands=OfflineCommands(); self.inst=m.Installation(self.args,self.commands)
        self.config={'environment':'test','admin_username':'tester','admin_password':"strong-'quote-$dollar\\backslash-password",'provider_credentials':{'OPENAI_API_KEY':"fixture-$token-'quote-\\backslash"}}
        self.patches=[patch.object(m,'doctor',return_value=HOST),patch.object(m,'get_config',return_value=self.config),patch.object(m,'free_ports')]
        for p in self.patches:p.start()
        self.stdout=io.StringIO(); self.output=contextlib.redirect_stdout(self.stdout);self.output.__enter__()
    def tearDown(self):
        self.output.__exit__(None,None,None)
        for p in self.patches:p.stop()
        self.temp.cleanup()
    def initialized(self):
        with self.inst.lock(create=True):self.inst.initial()
    def rendered(self):
        self.initialized()
        with self.inst.lock():self.inst.prepare()
    def test_original_bundle_passes(self):
        self.assertEqual(m.verify_bundle(BUNDLE),1+len((BUNDLE/'SHA256SUMS').read_text().splitlines()))
    def test_local_mode_is_explicit_and_persisted(self):
        self.args.local_images=True;self.initialized()
        self.assertEqual(self.inst.state['image_source'],'local')
        self.args.local_images=False
        with self.inst.lock():self.inst.prepare()
        self.assertTrue(any(any(x.endswith('/local_image_verify.py') for x in a) for a in self.commands.calls))
        self.assertFalse(any(any(x.endswith('/publication_verify.py') for x in a) for a in self.commands.calls))
    def test_registry_remains_default(self):
        self.initialized();self.assertEqual(self.inst.state['image_source'],'registry')
    def test_changed_bundle_refused(self):
        target=self.base/'bundle';shutil.copytree(BUNDLE,target);(target/'pin_deployment.py').write_text('tampered')
        with self.assertRaises(m.InstallError):m.verify_bundle(target)
    def test_unlisted_bundle_file_refused(self):
        target=self.base/'bundle';shutil.copytree(BUNDLE,target);(target/'unexpected').write_text('extra')
        with self.assertRaises(m.InstallError):m.verify_bundle(target)
    def test_bundle_symlink_refused(self):
        target=self.base/'bundle';shutil.copytree(BUNDLE,target);(target/'pin_deployment.py').unlink();(target/'pin_deployment.py').symlink_to(BUNDLE/'pin_deployment.py')
        with self.assertRaises(m.InstallError):m.verify_bundle(target)
    def test_manifest_change_refused(self):
        target=self.base/'bundle';shutil.copytree(BUNDLE,target);(target/'SHA256SUMS').write_text('')
        with self.assertRaises(m.InstallError):m.verify_bundle(target)
    def test_settings_refuse_runtime_override(self):
        for value in ({'environment':'test','JAVA_TOOL_OPTIONS':'unsafe'},{'environment':'prod'},{'environment':'test','provider_credentials':{'JAVA_API_KEY':'x'}}):
            with self.assertRaises(m.InstallError):m.settings(value)
    def test_settings_refuse_multiline(self):
        with self.assertRaises(m.InstallError):m.settings({'environment':'test','provider_credentials':{'OPENAI_API_KEY':'one\ntwo'}})
    def test_password_bcrypt_byte_limit(self):
        with self.assertRaises(m.InstallError):m.settings({'environment':'test','admin_password':'é'*40})
        self.assertEqual(m.settings({'environment':'test','admin_password':'é'*36})['POINTSMAN_ADMIN_PASSWORD'],'é'*36)
    def test_metrics_token_is_separate_and_unpredictable(self):
        a=m.settings(self.config);b=m.settings(self.config)
        self.assertGreaterEqual(len(a['POINTSMAN_METRICS_TOKEN']),32)
        self.assertNotEqual(a['POINTSMAN_METRICS_TOKEN'],b['POINTSMAN_METRICS_TOKEN'])
        self.assertNotEqual(a['POINTSMAN_METRICS_TOKEN'],a['POINTSMAN_ADMIN_PASSWORD'])
    def test_config_file_permissions(self):
        p=self.base/'setup.json';p.write_text('{}');p.chmod(0o644)
        with self.assertRaises(m.InstallError):m.private_file(p)
        p.chmod(0o600);m.private_file(p)
    def test_symlink_directory_refused(self):
        (self.base/'link').symlink_to(self.base,target_is_directory=True);self.args.directory=str(self.base/'link/install')
        with self.assertRaises(m.InstallError):m.Installation(self.args,self.commands)
    def test_occupied_project_preserved(self):
        self.commands.resources={'volume':{'old-volume':{'Labels':{'com.docker.compose.project':'pm-control'}}}}
        with self.assertRaises(m.InstallError):self.initialized()
        self.assertFalse((self.root/'credentials.json').exists());self.assertFalse(any('rm' in c for c in self.commands.calls))
    def test_setup_can_retry_after_prestate_refusal(self):
        self.commands.resources={'volume':{'old':{'Labels':{}}}}
        with self.assertRaises(m.InstallError):self.initialized()
        self.commands.resources={};self.initialized();self.assertEqual(self.inst.state['phase'],'configured')
    @unittest.skipUnless(COMPOSE,'standalone Compose required for offline rendering')
    def test_real_render_preserves_runtime_and_secret_characters(self):
        self.rendered();doc=json.loads((self.root/'rendered/compose.json').read_text())
        self.assertEqual(doc['services']['gateway-a']['environment']['POINTSMAN_ADMIN_PASSWORD'],self.config['admin_password'].replace('$','$$'))
        self.assertEqual(doc['services']['gateway-b']['environment']['OPENAI_API_KEY'],self.config['provider_credentials']['OPENAI_API_KEY'].replace('$','$$'))
        self.assertEqual(doc['services']['gateway']['ports'][0]['host_ip'],'127.0.0.1')
        self.assertEqual(doc['services']['dashboard']['ports'][0]['host_ip'],'127.0.0.1')
        proxy=(self.root/'rendered/haproxy.cfg').read_text();self.assertIn('retries 0',proxy)
        self.assertNotIn(self.config['admin_password'],self.stdout.getvalue())
        self.assertEqual((self.root/'credentials.json').stat().st_mode & 0o777,0o600)
    def test_second_install_does_not_rotate_secrets(self):
        self.initialized();before=m.digest(self.root/'credentials.json');self.inst.dispatch()
        self.assertEqual(m.digest(self.root/'credentials.json'),before)
        self.assertFalse(any('up' in c for c in self.commands.calls))
    def test_modified_secret_refuses_resume(self):
        self.initialized();(self.root/'credentials.json').write_text('{}')
        self.args.command='resume'
        with self.assertRaises(m.InstallError):self.inst.dispatch()
        self.assertFalse(any('up' in c for c in self.commands.calls))
    def test_changed_engine_refused(self):
        self.initialized()
        with patch.object(m,'doctor',return_value={**HOST,'engine_id':'other'}):
            with self.assertRaises(m.InstallError):self.inst.dispatch()
    def test_unrelated_resource_refused_on_management(self):
        self.initialized();self.commands.resources={'network':{'alien':{'Labels':{}}}}
        with self.assertRaises(m.InstallError):self.inst.dispatch()
    def test_ambient_overrides_removed(self):
        with patch.dict(os.environ,{'POINTSMAN_INTAKE_MAX_IN_FLIGHT':'999','COMPOSE_PROFILES':'demo','PYTHONPATH':'unsafe'}):
            env=m.clean_env();self.assertNotIn('POINTSMAN_INTAKE_MAX_IN_FLIGHT',env);self.assertNotIn('COMPOSE_PROFILES',env);self.assertNotIn('PYTHONPATH',env)
    @unittest.skipUnless(COMPOSE,'standalone Compose required')
    def test_failed_start_retains_every_file_and_volume(self):
        self.rendered();before=m.digest(self.root/'credentials.json');self.commands.fail_up=True
        with self.inst.lock():
            with self.assertRaises(m.InstallError):self.inst.start()
        self.assertEqual(m.digest(self.root/'credentials.json'),before);self.assertEqual(self.inst.state['phase'],'starting')
        self.assertFalse(any('rm' in c or 'down' in c for c in self.commands.calls))
    @unittest.skipUnless(COMPOSE,'standalone Compose required')
    def test_lifecycle_has_no_paid_probe_or_delete(self):
        self.rendered()
        with patch.object(self.inst,'inspect_ready',return_value=(True,[])):
            with self.inst.lock():self.inst.start()
        before=m.digest(self.root/'credentials.json');self.args.command='stop';self.inst.dispatch()
        self.assertEqual(self.inst.state['phase'],'stopped');self.assertEqual(m.digest(self.root/'credentials.json'),before)
        self.assertFalse(any('rm' in c or 'down' in c for c in self.commands.calls))
    @unittest.skipUnless(COMPOSE,'standalone Compose required')
    def test_render_mutation_refused_before_start(self):
        self.rendered();p=self.root/'rendered/compose.json';doc=json.loads(p.read_text());doc['services']['gateway-a']['environment']['POINTSMAN_USAGE_JOURNAL_REQUIRE_VOLUME']='false';p.write_text(json.dumps(doc))
        with self.inst.lock():
            with self.assertRaises(m.InstallError):self.inst.start()
        self.assertFalse(any('up' in c for c in self.commands.calls))

    @unittest.skipUnless(COMPOSE,'standalone Compose required')
    def test_compose_secret_roundtrips(self):
        variants = ["plain", "$value-${VALUE}-$$", "one'quote", "back\\slash", "trailing\\", "back\\'quote", 'double"quote', "#hash: space", "ユニコード"]
        for value in variants:
            with self.subTest(value=value):
                private = self.base/'env';private.write_text(m.dotenv({'KEY':value}))
                compose = self.base/'compose.json';compose.write_text(json.dumps({'services':{'example':{'image':'example.invalid/pinned','environment':{'KEY':'${KEY}'}}}}))
                args=[COMPOSE,'-p','secret-control','--env-file',str(private),'-f',str(compose),'config','--format','json']
                doc=json.loads(m.Commands().run(args))
                self.assertEqual(doc['services']['example']['environment']['KEY'],value.replace('$','$$'))
                compose.write_text(json.dumps(doc))
                doc2=json.loads(m.Commands().run(args))
                self.assertEqual(doc2['services']['example']['environment']['KEY'],value.replace('$','$$'))
    def test_same_installation_lock_refuses_second_operator(self):
        with self.inst.lock(create=True):
            other=m.Installation(self.args,self.commands)
            with self.assertRaises(m.InstallError) as caught:
                with other.lock(create=True):pass
            self.assertEqual(caught.exception.code,'INSTALLATION_BUSY')
    def test_resume_retains_secret_identity(self):
        self.initialized();before=m.digest(self.root/'credentials.json')
        self.inst.state['phase']='bundle';self.inst.state['files'].pop('release/docker/.env');self.inst.save()
        (self.root/'release/docker/.env').unlink()
        with self.inst.lock():self.inst.recover_prepare()
        self.assertEqual(m.digest(self.root/'credentials.json'),before)
        self.assertEqual(self.inst.state['phase'],'configured')
    def test_command_failure_never_prints_secret_stderr(self):
        with self.assertRaises(m.InstallError) as caught:
            m.Commands().run([m.sys.executable,'-c',"import sys;sys.stderr.write('private-secret-value');sys.exit(7)"])
        self.assertNotIn('private-secret-value',str(caught.exception))
    @unittest.skipUnless(COMPOSE,'standalone Compose required')
    def test_already_ready_start_does_not_recreate(self):
        self.rendered();self.inst.save('ready');before=len(self.commands.calls)
        with patch.object(self.inst,'inspect_ready',return_value=(True,[])):
            with self.inst.lock():self.inst.start()
        self.assertFalse(any('up' in c for c in self.commands.calls[before:]))
    @unittest.skipUnless(COMPOSE,'standalone Compose required')
    def test_readiness_failure_keeps_state_and_credentials(self):
        self.rendered();before=m.digest(self.root/'credentials.json')
        with patch.object(self.inst,'inspect_ready',return_value=(False,['gateway-b'])),patch.object(m.time,'monotonic',side_effect=[0,10000]):
            with self.inst.lock():
                with self.assertRaises(m.InstallError) as caught:self.inst.start()
        self.assertEqual(caught.exception.code,'STARTUP_FAILED');self.assertEqual(self.inst.state['phase'],'starting')
        self.assertEqual(m.digest(self.root/'credentials.json'),before)
        self.assertFalse(any('rm' in c or 'down' in c for c in self.commands.calls))

    @unittest.skipUnless(COMPOSE,'standalone Compose required')
    def test_readiness_checks_real_admin_route_and_both_replicas(self):
        self.rendered();doc=json.loads((self.root/'rendered/compose.json').read_text())
        names=[n for n,v in doc['services'].items() if not v.get('profiles')]
        rows=[{'Service':n,'State':'running','Health':'healthy'} for n in names]
        calls=[]
        class Response:
            status=200
            def __enter__(self):return self
            def __exit__(self,*args):pass
        class Http:
            def open(self,req,**kwargs):
                calls.append(req if isinstance(req,str) else req.full_url)
                return Response()
        original=self.commands.docker
        def docker(*args,**kwargs):
            if 'ps' in args:return json.dumps(rows)
            return original(*args,**kwargs)
        with patch.object(self.commands,'docker',side_effect=docker),patch.object(m.urllib.request,'build_opener',return_value=Http()):
            self.assertEqual(self.inst.inspect_ready(),(True,[]))
            self.assertTrue(calls[-1].endswith('/admin/registry/providers'))
            next(r for r in rows if r['Service']=='gateway-b')['Health']='unhealthy'
            calls.clear();self.assertEqual(self.inst.inspect_ready(),(False,['gateway-b']));self.assertEqual(calls,[])

class DoctorTests(unittest.TestCase):
    def setUp(self):
        self.mem=32*m.GIB;self.disk=64*m.GIB;self.version='2.24.0'
        class Fake(m.Commands):
            def docker(inner,*args,**kw):
                if args[0]=='context':return json.dumps([{'Endpoints':{'docker':{'Host':'unix:///test.sock'}}}])
                if args[0]=='info':return json.dumps({'ID':'engine','OSType':'linux','Architecture':'x86_64','DockerRootDir':'/','MemTotal':32*m.GIB})
                if args[:2]==('compose','version'):return self.version
                if args[0]=='buildx':return 'buildx version'
                raise AssertionError(args)
        self.commands=Fake();self.commands.env={}
    def invoke(self):
        def read(path,*args,**kw):
            if str(path)=='/proc/meminfo':return 'MemAvailable: %s kB'% (self.mem//1024)
            if str(path)=='/proc/cpuinfo':return 'flags : cx16 lahf_lm popcnt ssse3 sse4_1 sse4_2 pni'
            raise AssertionError(str(path))
        from types import SimpleNamespace
        with patch.object(m.platform,'system',return_value='Linux'),patch.object(m.platform,'machine',return_value='x86_64'),patch.object(m.shutil,'which',return_value='/bin/docker'),patch.object(m.Path,'read_text',read),patch.object(m.shutil,'disk_usage',return_value=SimpleNamespace(free=self.disk)):
            return m.doctor(self.commands,Path('/'))
    def test_sufficient_host(self):self.assertEqual(self.invoke()['engine_id'],'engine')
    def test_low_disk_refused(self):
        self.disk=29*m.GIB
        with self.assertRaises(m.InstallError):self.invoke()
    def test_low_memory_refused(self):
        self.mem=15*m.GIB
        with self.assertRaises(m.InstallError):self.invoke()
    def test_old_compose_refused(self):
        self.version='2.23.9'
        with self.assertRaises(m.InstallError):self.invoke()
    def test_remote_context_refused(self):
        self.commands.env={'DOCKER_HOST':'ssh://elsewhere'}
        with self.assertRaises(m.InstallError):self.invoke()

class PortTests(unittest.TestCase):
    def test_active_listener_is_refused(self):
        with m.socket.socket() as listener:
            listener.setsockopt(m.socket.SOL_SOCKET,m.socket.SO_REUSEADDR,1)
            listener.bind(('127.0.0.1',0));listener.listen()
            with self.assertRaises(m.InstallError):m.free_ports(listener.getsockname()[1])
    def test_recently_closed_connection_does_not_block_restart(self):
        with m.socket.socket() as listener:
            listener.setsockopt(m.socket.SOL_SOCKET,m.socket.SO_REUSEADDR,1)
            listener.bind(('127.0.0.1',0));port=listener.getsockname()[1];listener.listen()
            with m.socket.create_connection(('127.0.0.1',port)) as client:
                accepted,_=listener.accept();accepted.close()
                self.assertEqual(client.recv(1),b'')
        m.free_ports(port)

if __name__=='__main__':unittest.main(verbosity=2)
