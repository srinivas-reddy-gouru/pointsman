import asyncio,importlib.util,json,pathlib,tempfile,types,unittest
from unittest.mock import patch
P=pathlib.Path
HERE=P(__file__).resolve().parent;ROOT=HERE.parents[1]
spec=importlib.util.spec_from_file_location('loopback',HERE/'loopback.py');m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)
class RecipeTest(unittest.TestCase):
 def setUp(self):
  self.tmp=tempfile.TemporaryDirectory();self.addCleanup(self.tmp.cleanup);self.root=P(self.tmp.name).resolve();r=self.root/'source';r.mkdir()
  for name in ('load-test/run-loopback-ingress.sh','load-test/ingress-generator.py','load-test/ingress-verdict.py','docker/docker-compose.qualified.yml','gateway/src/main/resources/application.yml'):
   p=r/name;p.parent.mkdir(parents=True,exist_ok=True);p.write_bytes((ROOT/name).read_bytes())
  (r/'load-test/target/classes').mkdir(parents=True);dep=self.root/'oracle.jar';dep.write_bytes(b'fixture-no-jvm');(r/'load-test/target/reconciler-classpath.txt').write_text(str(dep))
  self.original_read=P.read_text
  self.read_host=lambda p,*a,**kw: 'model name : fixture CPU\n' if str(p)=='/proc/cpuinfo' else 'MemTotal: 32000000 kB\n' if str(p)=='/proc/meminfo' else self.original_read(p,*a,**kw)
  self.b={'sourceRoot':str(r),'reviewer':'test fixture','maxSpend':0,'gatewayImage':'sha256:'+'a'*64,'policyImage':'sha256:'+'b'*64,'jarSha256':'c'*64,'javaSha256':'d'*64,'javaVersion':'21.0.13.1','modelCacheVolume':'fixture','rate':8,'overloadMultiple':16,'measuredSeconds':120,'subnets':['10.251.40.0/24','10.251.41.0/24'],'criteria':{'minDurationSeconds':120,'offeredTolerance':.02,'syncP99Ms':8000,'streamFirstTokenP99Ms':8000,'streamCompletionP99Ms':15000,'maxMemoryBytes':2147483648,'minDiskBytes':5*1024**3,'maxQueueGrowthPerSecond':0,'headroomFraction':.2},'minFreeBytes':5*1024**3,'lock':'/tmp/fixture-lock'}
 def prepare(self):
  f=self.root/'binding.json';f.write_text(json.dumps(self.b));real_sha=m.sha
  with patch.object(m.P,'read_text',self.read_host),patch.object(m,'sha',side_effect=lambda p:'f'*64 if str(p)=='/etc/machine-id' else real_sha(p)),patch.object(m,'output',return_value='sha256:'+'e'*64):m.prepare(f,self.root/'recipe')
  return self.root/'recipe'
 def test_anchored_real_harness_derivation(self):
  r=self.prepare();h=(r/'harness.sh').read_text();p=json.loads((r/'PLAN.json').read_text())
  self.assertIn('capacity.network_owner',h);self.assertIn('--pull never',h);self.assertIn('pointsman.capacity.project',h);self.assertNotIn('--detach --build',h)
  self.assertIn(str(r/'generator.py'),h)
  for k,v in p['files'].items():self.assertEqual(m.sha(r/k),v)
  self.assertEqual(json.loads((r/'profile.json').read_text())['networks']['default']['internal'],False)
 def test_support_stores_use_current_builds_and_frozen_ids(self):
  r=self.prepare();b=json.loads((r/'BINDING.json').read_text());profile=json.loads((r/'profile.json').read_text())
  self.assertEqual(set(b['supportImages']),{'pointsman-postgres:local','pointsman-redis-cache:local','pointsman-redis-counter:local','wiremock/wiremock:3.9.1','nginx:1.27-alpine'})
  for service,tag in {'postgres':'pointsman-postgres:local','redis-stack':'pointsman-redis-cache:local','redis-counter':'pointsman-redis-counter:local','wiremock':'wiremock/wiremock:3.9.1'}.items():
   self.assertEqual(profile['services'][service],{'image':b['supportImages'][tag],'pull_policy':'never'})
 def test_changed_support_tag_refused_before_run(self):
  r=self.prepare();b=json.loads((r/'BINDING.json').read_text())
  with patch.object(m,'output',return_value='sha256:'+'0'*64):
   with self.assertRaisesRegex(AssertionError,'support image changed'):m.inputs(b)
 def test_generator_sibling_judge_shipped_and_pinned(self):
  r=self.prepare();p=json.loads((r/'PLAN.json').read_text());judge=r/'ingress-verdict.py'
  self.assertEqual(judge.read_bytes(),(ROOT/'load-test/ingress-verdict.py').read_bytes())
  self.assertEqual(p['files'][judge.name],m.sha(judge))
  import subprocess,sys
  self.assertEqual(subprocess.run([sys.executable,str(judge),'--help'],capture_output=True).returncode,0)
 def test_all_eight_settings_visible_before_any_fixture_traffic(self):
  r=self.prepare();h=(r/'harness.sh').read_text()
  self.assertIn('REDIS_COUNTER_COMMAND_TIMEOUT_MS=)',h)
  self.assertLess(h.index('pre-traffic binding or configuration failed'),h.index('step FIXTURE_CONTROL'))
  self.assertEqual(h.count('check capacity.setting.'),8)
  self.assertIn('hostHardware',json.loads((r/'BINDING.json').read_text()))
 def test_original_accounting_gates_unchanged(self):
  r=self.prepare();original=(ROOT/'load-test/run-loopback-ingress.sh').read_text();h=(r/'harness.sh').read_text()
  self.assertEqual(original[original.index('step TRAFFIC'):].replace('python3 \"$HERE/ingress-generator.py\"','python3 '+str(r/'generator.py')),h[h.index('step TRAFFIC'):])
 def test_changed_anchor_refused(self):
  p=P(self.b['sourceRoot'])/'load-test/run-loopback-ingress.sh';p.write_text(p.read_text().replace('step FIXTURE_CONTROL','step NEW'))
  with self.assertRaises(AssertionError):self.prepare()
 def test_repetitions_have_disjoint_loopback_ports(self):
  a=m.ports_for(1);b=m.ports_for(2)
  self.assertEqual(set(a),{'GATEWAY','POSTGRES','REDIS','WIREMOCK','TLS'});self.assertFalse(set(a.values())&set(b.values()))
  self.assertTrue(all(1024<p<65536 for p in [*a.values(),*b.values()]))
  with self.assertRaises(AssertionError):m.ports_for(3)
 def test_fractional_headroom_rate_can_be_prepared(self):
  self.b['rate']=6.4;r=self.prepare();self.assertEqual(json.loads((r/'BINDING.json').read_text())['rate'],6.4)
 def test_unbounded_inputs_refused(self):
  for key,v in [('rate',51),('rate',float('nan')),('rate',float('inf')),('rate',True),('rate',0),('overloadMultiple',129),('measuredSeconds',901),('maxSpend',1)]:
   old=self.b[key];self.b[key]=v
   with self.assertRaises(AssertionError):self.prepare()
   self.b[key]=old
 def test_stopper_handles_owned_exit_trap_race(self):
  project='pm-cap-'+'a'*12+'-1';state={'exists':True};record={'Id':'b'*64,'Config':{'Labels':{'pointsman.capacity.project':project}},'State':{'Running':True,'Paused':False}}
  def out(cmd):
   if '-q' in cmd:return ''
   return record['Id'] if state['exists'] else ''
  def run(cmd,**kwargs):
   if cmd[1]=='inspect':return types.SimpleNamespace(returncode=0,stdout=json.dumps([record]))
   if cmd[1]=='stop':state['exists']=False;return types.SimpleNamespace(returncode=1)
   return types.SimpleNamespace(returncode=0)
  with patch.object(m,'output',side_effect=out),patch.object(m.subprocess,'run',side_effect=run):m.stop(project,self.root)
  self.assertTrue(json.loads((self.root/'STOPPED.json').read_text())['containers_stopped'])
 def test_stopper_refuses_wrong_owner(self):
  record={'Id':'b'*64,'Config':{'Labels':{'pointsman.capacity.project':'other'}},'State':{'Running':True,'Paused':False}}
  with patch.object(m,'output',return_value=record['Id']),patch.object(m.subprocess,'run',return_value=types.SimpleNamespace(returncode=0,stdout=json.dumps([record]))) as call:
   with self.assertRaisesRegex(AssertionError,'ownership'):m.stop('pm-cap-'+'a'*12+'-1',self.root)
   self.assertTrue(all(c.args[0][1]=='inspect' for c in call.call_args_list))
 def test_stream_content_clock_runs_on_incremental_events(self):
  r=self.prepare();sp=importlib.util.spec_from_file_location('derived_generator',r/'generator.py');g=importlib.util.module_from_spec(sp);sp.loader.exec_module(g)
  class Writer:
   def write(self,b):pass
   async def drain(self):pass
   def close(self):pass
  class EP:
   letter='A';host='loopback'
   async def acquire(self):return object(),Writer()
   def release(self,*args):pass
  async def headers(*args):return 200,{'transfer-encoding':'chunked'}
  async def lines(*args):
   for value in ['data: {"choices":[{"delta":{"role":"assistant"}}]}','data: {"choices":[{"delta":{"content":"a"}}]}','data: {"choices":[{"delta":{"content":"b"}}]}','data: [DONE]']:
    await asyncio.sleep(.015);yield value
  cfg=types.SimpleNamespace(timeout=5,large_words=5,run_id='unit',slow_pause_ms=0)
  with patch.object(g,'read_headers',headers),patch.object(g,'stream_lines',lines):out,kind=asyncio.run(g._one_request(EP(),'sse',1,'measured','id','key','model',cfg,7))
  self.assertTrue(out.done);self.assertEqual(out.diagnostic['content_chunks'],2);self.assertGreater(out.diagnostic['last_content_ms'],out.diagnostic['first_content_ms']);self.assertGreaterEqual(out.diagnostic['first_content_ms'],7)
if __name__=='__main__':unittest.main()
