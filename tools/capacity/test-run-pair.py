import contextlib, fcntl, hashlib, importlib.util, io, json, pathlib, sys, tempfile, unittest
from unittest.mock import patch
P=pathlib.Path
spec=importlib.util.spec_from_file_location('pair',P(__file__).with_name('run-pair.py'));mod=importlib.util.module_from_spec(spec);spec.loader.exec_module(mod)
class PairTest(unittest.TestCase):
 def setUp(self):
  self.tmp=tempfile.TemporaryDirectory();self.addCleanup(self.tmp.cleanup);self.root=P(self.tmp.name).resolve()
  self.runner='''import pathlib,sys
a=dict(zip(sys.argv[1::2],sys.argv[2::2]));pathlib.Path(a['--out'],'owned.txt').write_text('done')
'''
  self.verifier='''import pathlib,sys,json
a=dict(zip(sys.argv[1::2],sys.argv[2::2]));pathlib.Path(a['--result']).write_text(json.dumps({'pass':True,'checks':{'fixture':True}}))
'''
  self.stopper='''import pathlib,sys
a=dict(zip(sys.argv[1::2],sys.argv[2::2]));pathlib.Path(a['--out'],'stopped.txt').write_text('owned fixture stopped')
'''
 def plan(self):
  for name,source in [('runner',self.runner),('verifier',self.verifier),('stopper',self.stopper)]: (self.root/(name+'.py')).write_text(source)
  p={'schema':'pointsman.capacity-recipe/v1','scope':'isolated-simulated-single-gateway','maxSpend':0,'reviewed':True,'reviewer':'unit fixture','repetitions':2,'wallSeconds':60,'stopSeconds':1,'minFreeBytes':5*1024**3,'maxLogBytes':1024,'lock':str(self.root/'lock'),'runner':'runner.py','verifier':'verifier.py','stopper':'stopper.py','files':{n+'.py':mod.sha(self.root/(n+'.py')) for n in ('runner','verifier','stopper')}}
  f=self.root/'PLAN.json';f.write_text(json.dumps(p));return f,p
 def run_pair(self,f):
  # Only harmless local fixture scripts; no JVM, Docker or application traffic.
  from types import SimpleNamespace
  with patch.object(sys,'platform','linux'),patch.object(mod.os,'statvfs',return_value=SimpleNamespace(f_bavail=100000000000,f_frsize=1)):
   with contextlib.redirect_stdout(io.StringIO()):mod.run(f,self.root/'out')
 def test_two_executions_and_two_checks_each(self):
  f,_=self.plan();self.run_pair(f);r=json.loads((self.root/'out/RESULT.json').read_text());self.assertTrue(r['pass']);self.assertEqual(r['repetitions'],2)
  self.assertEqual(len(list((self.root/'out').glob('pass-*/verify-*.json'))),4)
 def test_failure_stops_and_keeps_evidence_no_second_run(self):
  self.runner+='raise SystemExit(7)\n';f,_=self.plan()
  with self.assertRaises(AssertionError):self.run_pair(f)
  self.assertTrue((self.root/'out/pass-1/stopped.txt').exists());self.assertTrue((self.root/'out/pass-1/owned.txt').exists());self.assertFalse((self.root/'out/pass-2').exists())
  self.assertFalse(json.loads((self.root/'out/RESULT.json').read_text())['pass'])
 def test_failed_verifier_stops_sequence(self):
  self.verifier=self.verifier.replace("'fixture':True","'fixture':False");f,_=self.plan()
  with self.assertRaises(AssertionError):self.run_pair(f)
  self.assertFalse((self.root/'out/pass-2').exists())
 def test_lock_contention_creates_no_output(self):
  f,p=self.plan()
  with open(p['lock'],'a') as lock:
   fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
   with self.assertRaises(BlockingIOError):self.run_pair(f)
  self.assertFalse((self.root/'out').exists())
 def test_changed_script_refused(self):
  f,p=self.plan();(self.root/'runner.py').write_text('raise SystemExit(0)')
  with self.assertRaises(AssertionError):mod.validate(p,self.root)
 def test_unsafe_scope_cost_and_repetitions(self):
  _,p=self.plan()
  for key,value in [('scope','production'),('maxSpend',1),('repetitions',3),('reviewed',False),('wallSeconds',99999)]:
   bad={**p,key:value}
   with self.assertRaises(AssertionError):mod.validate(bad,self.root)
 def test_existing_run_never_overwritten(self):
  f,_=self.plan();self.run_pair(f);before=(self.root/'out/RESULT.json').read_bytes()
  with self.assertRaises(AssertionError):self.run_pair(f)
  self.assertEqual(before,(self.root/'out/RESULT.json').read_bytes())
 def test_symlink_script_refused(self):
  _,p=self.plan();(self.root/'runner.py').unlink();(self.root/'runner.py').symlink_to(self.root/'verifier.py');p['files']['runner.py']=mod.sha(self.root/'verifier.py')
  with self.assertRaises(AssertionError):mod.validate(p,self.root)
if __name__=='__main__':unittest.main()
