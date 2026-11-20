import csv,importlib.util,json,pathlib,tempfile,unittest
from unittest.mock import patch
P=pathlib.Path
sp=importlib.util.spec_from_file_location('loopback',P(__file__).with_name('loopback.py'));m=importlib.util.module_from_spec(sp);sp.loader.exec_module(m)
class VerifierTest(unittest.TestCase):
 def setUp(self):
  self.tmp=tempfile.TemporaryDirectory();self.addCleanup(self.tmp.cleanup);self.d=P(self.tmp.name);self.ev=self.d/'evidence';self.ev.mkdir()
  self.b={'sourceRoot':'/fixture','measuredSeconds':120,'criteria':{'maxMemoryBytes':2*1024**3,'minDiskBytes':60*1024**3,'maxQueueGrowthPerSecond':0,'syncP99Ms':8000,'streamFirstTokenP99Ms':8000,'streamCompletionP99Ms':15000}}
  self.write('status','TERMINAL PASS rc=0 fixture\n')
  lines=['PASS\tfixture'+str(i)+'\texpected=1\tactual=1' for i in range(31)]
  lines+=['PASS\taccounting.ingress_judge_pass\texpected=0\tactual=0','PASS\taccounting.journal_drained\texpected=0\tactual=0','PASS\taccounting.counter_equals_ledger\texpected=10\tactual=10'];self.write('verdicts.tsv','\n'.join(lines)+'\n')
  self.csv('accounting/capture/provider_dispatches.csv',[{'dispatch_id':'d1','outcome':'ANSWERED'},{'dispatch_id':'d2','outcome':'ANSWERED'}])
  self.obj('accounting/capture/provider-receipts.json',{'requestJournalDisabled':False,'requests':[{'request':{'headers':{'X-Pointsman-Dispatch-Id':v}}} for v in ('d1','d2')]})
  self.csv('accounting/capture/counter_reservation.csv',[{'state':'SETTLED'},{'state':'RELEASED'}])
  self.csv('gen/ingress-phases.csv',[{'client_request_id':cid,'phase':'measured','cohort':cohort,'started_at_ms':1000000,'latency_ms':delay,'lag_ms':0,'http_status':status,'error_code':error} for cid,cohort,delay,status,error in [('s','syn',5000,200,'(none)'),('t','sse',6000,200,'(none)'),('c','syc',100,-1,'client_abort')]])
  self.write('gen/ingress-diagnostics.jsonl',json.dumps({'client_request_id':'t','content_chunks':3,'first_content_ms':200,'last_content_ms':5000})+'\n')
  self.csv('gen/client-outcomes.csv',[{'client_request_id':'s','stream_done':'no'},{'client_request_id':'t','stream_done':'yes'},{'client_request_id':'c','stream_done':'no'}])
  self.samples=[{'at':1000+i*2,'memoryBytes':1024**3,'freeBytes':70*1024**3,'queue':0} for i in range(61)];self.resources()
  self.obj('occupancy.json',{'overload':{'max_in_flight':384,'shed_delta':12},'recovery':{'shed_delta':0}})
  self.seal()
 def write(self,n,s):p=self.ev/n;p.parent.mkdir(parents=True,exist_ok=True);p.write_text(s)
 def obj(self,n,o):self.write(n,json.dumps(o))
 def csv(self,n,rows):
  p=self.ev/n;p.parent.mkdir(parents=True,exist_ok=True)
  with p.open('w') as f:w=csv.DictWriter(f,fieldnames=list(rows[0]));w.writeheader();w.writerows(rows)
 def resources(self):(self.d/'resources.jsonl').write_text(''.join(json.dumps(x)+'\n' for x in self.samples))
 def seal(self):m.write(self.d/'SEAL.json',{str(p.relative_to(self.ev)):m.sha(p) for p in self.ev.rglob('*') if p.is_file()})
 def verify(self,expected=True):
  out=self.d/'result.json'
  with patch.object(m,'inputs'),patch.object(m.subprocess,'run') as run:
   run.return_value.returncode=0
   if expected:m.verify(self.b,self.d,self.d,1,out)
   else:
    with self.assertRaises(AssertionError):m.verify(self.b,self.d,self.d,1,out)
  return json.loads(out.read_text())
 def test_valid_raw_fixture(self):self.assertTrue(self.verify()['pass'])
 def test_unknown(self):self.csv('accounting/capture/provider_dispatches.csv',[{'dispatch_id':'d1','outcome':'UNKNOWN'},{'dispatch_id':'d2','outcome':'ANSWERED'}]);self.seal();self.assertFalse(self.verify(False)['checks']['zero_unknown'])
 def test_missing_receipt(self):self.obj('accounting/capture/provider-receipts.json',{'requestJournalDisabled':False,'requests':[]});self.seal();self.assertFalse(self.verify(False)['checks']['every_dispatch_receipted'])
 def test_open_reservation(self):self.csv('accounting/capture/counter_reservation.csv',[{'state':'ADMITTED'}]);self.seal();self.assertFalse(self.verify(False)['checks']['terminal_reservations'])
 def test_buffered_stream(self):self.write('gen/ingress-diagnostics.jsonl',json.dumps({'client_request_id':'t','content_chunks':1,'first_content_ms':5000,'last_content_ms':5000})+'\n');self.seal();self.assertFalse(self.verify(False)['checks']['incremental_streams'])
 def test_no_recovery(self):self.obj('occupancy.json',{'overload':{'max_in_flight':384,'shed_delta':12},'recovery':{'shed_delta':1}});self.seal();self.assertFalse(self.verify(False)['checks']['bounded_overload_recovery'])
 def test_memory_breach(self):self.samples[30]['memoryBytes']=3*1024**3;self.resources();self.assertFalse(self.verify(False)['checks']['resource_limits'])
 def test_growing_queue(self):
  for i,s in enumerate(self.samples):s['queue']=i
  self.resources();self.assertFalse(self.verify(False)['checks']['resource_limits'])
 def test_collection_failure(self):self.samples[2]['error']='Timeout';self.resources();self.assertFalse(self.verify(False)['checks']['resource_coverage'])
 def test_changed_seal(self):self.write('extra','unsealed');self.assertFalse(self.verify(False)['checks']['seal'])
 def test_accounting_gate_failure(self):self.write('verdicts.tsv',(self.ev/'verdicts.tsv').read_text().replace('PASS\taccounting.counter','FAIL\taccounting.counter'));self.seal();self.assertFalse(self.verify(False)['checks']['original_gates'])
if __name__=='__main__':unittest.main()
