"""Offline analysis of retained Prometheus boundary snapshots; never sends requests."""
import json, re, math, csv, pathlib, argparse
LINE=re.compile(r'^([a-zA-Z_:][a-zA-Z0-9_:]*)(?:\{(.*)\})?\s+([^\s]+)(?:\s+.*)?$')
LABEL=re.compile(r'(\w+)="((?:[^"\\]|\\.)*)"')
def parse(text):
 data={}
 for line in text.splitlines():
  if line.startswith('#'):continue
  m=LINE.match(line)
  if not m:continue
  name,labels,value=m.groups()
  try:v=float(value)
  except ValueError:continue
  key=(name,tuple(sorted(LABEL.findall(labels or ''))))
  if key in data:raise ValueError('duplicate metric series')
  data[key]=v
 return data

def quantile(buckets,q):
 total=buckets.get(math.inf,0)
 if total<=0:return None
 goal=total*q;prev_bound=0;prev_count=0
 for bound,count in sorted(buckets.items()):
  if count<prev_count-1e-6:raise ValueError('nonmonotonic buckets')
  if count>=goal:
   if not math.isfinite(bound):return {'unbounded':True}
   est=prev_bound+(bound-prev_bound)*(goal-prev_count)/(count-prev_count) if count>prev_count else bound
   return {'estimate_ms':est*1000,'lower_ms':prev_bound*1000,'upper_ms':bound*1000}
  prev_bound=bound;prev_count=count
 return None

def analyze(before,after):
 timers={};counters={}
 for key,value in after.items():
  name,labels=key;delta=value-before.get(key,0);tags=dict(labels)
  if name.endswith(('_count','_sum','_bucket')) and name.startswith(('gateway_stage_seconds','gateway_cache_l2_op_seconds','pointsman_budget_manifest_seconds','gateway_usage_journal_io_duration_seconds','gateway_usage_journal_io_wait_seconds','gateway_usage_journal_admission_duration_seconds')):
   if delta < -1e-6:raise ValueError('timer reset in measured window')
   suffix=name.rsplit('_',1)[1];base=name.rsplit('_',1)[0]
   lab=tuple((k,v) for k,v in labels if k!='le')
   timer=timers.setdefault((base,lab),{'buckets':{}})
   if suffix=='bucket':timer['buckets'][float(tags['le'].replace('+Inf','inf'))]=delta
   else:timer[suffix]=delta
  if name.endswith('_total') and delta!=0:counters[name+str(labels)]=delta
 result=[]
 for (base,labels),v in timers.items():
  if v.get('count',0)<=0:continue
  n=v['count'];total=v.get('sum')
  if total is None:raise ValueError('timer count without sum')
  result.append({'metric':base,'labels':dict(labels),'count':n,'total_ms':total*1000,'mean_ms':total*1000/n,'p50':quantile(v['buckets'],.5),'p99':quantile(v['buckets'],.99)})
 return {'timers':result,'changed_counters':counters}

def main():
 ap=argparse.ArgumentParser();ap.add_argument('root',type=pathlib.Path);ap.add_argument('--output',required=True,type=pathlib.Path);args=ap.parse_args()
 result={}
 for run in sorted(args.root.glob('run-*')):
  if not (run/'overhead.csv').exists():continue
  rows=list(csv.DictReader((run/'overhead.csv').open()));assert len(rows)==1
  legs={}
  for before in sorted((run/'metrics').glob('*-before.prom')):
   stem=before.name.removesuffix('-before.prom');after=before.with_name(stem+'-after.prom')
   assert after.exists(),after
   legs[stem]=analyze(parse(before.read_text()),parse(after.read_text()))
   legs[stem]['before_utc']=before.with_suffix('.utc').read_text()
   legs[stem]['after_utc']=after.with_suffix('.utc').read_text()
  result[run.name]={'client':rows[0],'legs':legs}
 args.output.write_text(json.dumps(result,indent=2,sort_keys=True)+'\n')
if __name__=='__main__':main()
