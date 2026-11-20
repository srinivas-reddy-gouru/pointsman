import copy,json,tempfile,unittest
from pathlib import Path
import sys
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
from render_multi_instance import render,proxy_config,monitoring_config,REQUIRED
P='sha256:'+'a'*64
class RenderTest(unittest.TestCase):
 def setUp(self):
  self.doc={'services':{'gateway':{'image':P,'environment':dict(REQUIRED,POINTSMAN_AUTH_PEPPER='test-secret',POSTGRES_HOST='postgres',REDIS_COUNTER_HOST='counter',REDIS_CACHE_HOST='cache'), 'volumes':[{'type':'volume','source':'j','target':'/data/usage'},{'type':'volume','source':'c','target':'/home/pointsman/.djl.ai'}],'ports':[{'target':8080,'published':'8080'}],'hostname':'unsafe-static'},'dashboard':{'image':P,'depends_on':{'gateway':{'condition':'service_healthy'}}},'prometheus':{'image':P,'volumes':[{'type':'bind','source':'/old','target':'/etc/prometheus/prometheus.yml'}]}},'volumes':{'j':{},'c':{}}}
 def run_render(self):return render(self.doc,Path('/rendered'),P,prometheus_config=(Path(__file__).resolve().parents[2]/'docker/grafana/prometheus.yml').read_bytes())
 def test_private_journals_shared_authority(self):
  original=copy.deepcopy(self.doc);d,c=self.run_render();self.assertEqual(self.doc,original)
  a=d['services']['gateway-a'];b=d['services']['gateway-b'];self.assertEqual(a['environment'],b['environment']);self.assertNotEqual(a['volumes'][0]['source'],b['volumes'][0]['source'])
  self.assertNotIn('hostname',a);self.assertNotIn('ports',a);self.assertTrue(a['read_only']);self.assertEqual(a['cap_drop'],['ALL']);self.assertIn('no-new-privileges:true',a['security_opt'])
 def test_no_automatic_request_replay(self):
  _,c=self.run_render();self.assertIn('retries 0',c);self.assertIn('no option redispatch',c);self.assertNotIn('http-buffer-request',c)
 def test_active_health_and_sticky_admin(self):
  _,c=self.run_render();self.assertEqual(c.count('http-check expect status 200'),2);self.assertIn('balance source',c);self.assertIn('balance roundrobin',c);self.assertNotIn('X-Test-Upstream',c)
 def test_per_instance_monitoring(self):
  d,c=self.run_render();p=d['services']['prometheus'];self.assertNotIn('profiles',p);self.assertEqual(p['volumes'][0]['source'],'/rendered/prometheus.json');self.assertIn('gateway-a:8080',json.dumps(monitoring_config()));self.assertIn('gateway-b:8080',json.dumps(monitoring_config()))
 def test_dashboard_dependency_still_valid(self):
  d,_=self.run_render();self.assertEqual(d['services']['dashboard']['depends_on']['gateway']['condition'],'service_started')
 def test_gateway_tag_refused(self):
  self.doc['services']['gateway']['image']='gateway:latest'
  with self.assertRaises(AssertionError):self.run_render()
 def test_dependency_tag_refused(self):
  self.doc['services']['dashboard']['image']='dashboard:latest'
  with self.assertRaises(AssertionError):self.run_render()
 def test_build_refused(self):
  self.doc['services']['dashboard']['build']='.'
  with self.assertRaises(AssertionError):self.run_render()
 def test_proxy_tag_refused(self):
  with self.assertRaises(AssertionError):render(self.doc,Path('/x'),'haproxy:latest')
 def test_fail_open_refused(self):
  self.doc['services']['gateway']['environment']['POINTSMAN_BUDGET_FAILURE_MODE']='allow'
  with self.assertRaises(AssertionError):self.run_render()
 def test_missing_authority_refused(self):
  del self.doc['services']['gateway']['environment']['REDIS_COUNTER_HOST']
  with self.assertRaises(AssertionError):self.run_render()
 def test_bind_journal_refused(self):
  self.doc['services']['gateway']['volumes'][0]['type']='bind'
  with self.assertRaises(AssertionError):self.run_render()
 def test_host_network_refused(self):
  self.doc['services']['gateway']['network_mode']='host'
  with self.assertRaises(AssertionError):self.run_render()
 def test_existing_scratch_override_requires_review(self):
  self.doc['services']['gateway']['environment']['JAVA_TOOL_OPTIONS']='-Djava.io.tmpdir=/other'
  with self.assertRaises(AssertionError):self.run_render()
 def test_custom_prometheus_requires_review(self):
  self.doc['services']['prometheus']['volumes']=[]
  with self.assertRaises(AssertionError):self.run_render()
 def test_custom_monitoring_refused(self):
  with self.assertRaises(AssertionError):render(self.doc,Path('/rendered'),P,prometheus_config=b'custom authenticated monitoring')
 def test_learner_internal_and_hardened(self):
  self.doc['services']['policy-service']={'image':P,'ports':[{'target':8081,'published':'8081'}]}
  d,_=self.run_render();p=d['services']['policy-service'];self.assertNotIn('ports',p);self.assertTrue(p['read_only']);self.assertEqual(p['cap_drop'],['ALL'])
 def test_runtime_override_refused(self):
  self.doc['services']['gateway']['entrypoint']=['sh']
  with self.assertRaises(AssertionError):self.run_render()
 def test_runtime_mount_refused(self):
  self.doc['services']['gateway']['volumes'].append({'type':'bind','source':'/unsafe','target':'/app'})
  with self.assertRaises(AssertionError):self.run_render()
 def test_native_preload_refused(self):
  self.doc['services']['gateway']['environment']['LD_PRELOAD']='/unsafe.so'
  with self.assertRaises(AssertionError):self.run_render()
 def test_mitigation_override_refused(self):
  self.doc['services']['gateway']['environment']['JAVA_TOOL_OPTIONS']='-XX:+UseBASE64Intrinsics'
  with self.assertRaises(AssertionError):self.run_render()
 def test_shared_network_alias_only_on_proxy(self):
  self.doc['services']['gateway']['networks']={'default':{'aliases':['gateway-service']}}
  d,_=self.run_render();self.assertNotIn('aliases',d['services']['gateway-a']['networks']['default']);self.assertEqual(d['services']['gateway']['networks']['default']['aliases'],['gateway-service'])
 def test_property_precedence_override_refused(self):
  self.doc['services']['gateway']['environment']['SPRING_APPLICATION_JSON']=json.dumps({'pointsman':{'budget':{'failure-mode':'allow'}}})
  with self.assertRaises(AssertionError):self.run_render()
 def test_external_properties_refused(self):
  self.doc['services']['gateway']['environment']['SPRING_CONFIG_LOCATION']='/other.yml'
  with self.assertRaises(AssertionError):self.run_render()
 def test_routing_only_json_preserved(self):
  value=json.dumps({'pointsman':{'routing':{'groups':{}}},'resilience4j':{'retry':{'configs':{'default':{'max-attempts':1}}}}})
  self.doc['services']['gateway']['environment']['SPRING_APPLICATION_JSON']=value
  d,_=self.run_render();self.assertEqual(d['services']['gateway-a']['environment']['SPRING_APPLICATION_JSON'],value)
 def test_config_injection_refused(self):
  with self.assertRaises(AssertionError):proxy_config(['a\nretries 3','b'])
if __name__=='__main__':unittest.main()
