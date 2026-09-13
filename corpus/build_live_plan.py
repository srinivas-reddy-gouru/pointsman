#!/usr/bin/env python3
"""Preserve the 3000 quality inputs; add a separately labelled OASST/contract plan."""
import argparse,collections,gzip,hashlib,json,random
from pathlib import Path

DEFAULT_MODEL_CONFIG=Path(__file__).with_name('live-models.example.json')
TASKS={'gsm8k':'reasoning','mbpp':'code','mmlu':'knowledge','hellaswag':'chat'}
SEED=20260913

def assign(records, models=None):
    if models is None: models=json.loads(DEFAULT_MODEL_CONFIG.read_text())['models']
    counts=collections.Counter()
    for r in records:
        group=(r['suite'],bool(r['body'].get('stream')))
        eligible = [m for m in models if m['supports_tools']] if r['suite'] in ('tool-call','tool-history') else models
        if not eligible: raise ValueError('no tool-capable model configured')
        selected=eligible[counts[group]%len(eligible)];counts[group]+=1
        model,rates=selected['id'],selected['rates_per_million']
        r['body']['model']=model;r['rates_per_million']=rates;r['attempt_multiplier']=3
        if r['body'].get('stream'):r['body']['stream_options']={'include_usage':True}
    return records


def safe_path(path):
    for m in path:
        labels={x['name']:x['value'] for x in m.get('labels',[])} if isinstance(m.get('labels'),list) else {k:v.get('value',0) for k,v in (m.get('labels') or {}).items()}
        if m.get('deleted') or m.get('synthetic') or m.get('review_result') is False: return False
        if any(labels.get(k,0)>0 for k in ('pii','spam','hate_speech','sexual_content')):return False
        if labels.get('toxicity',0)>.2:return False
    return True


def oasst(source,count):
    pools={False:collections.defaultdict(list),True:collections.defaultdict(list)}
    with gzip.open(source,'rt') as f:
        for line in f:
            tree=json.loads(line); paths=[]
            def visit(node,path):
                path=path+[node]
                if node['role']=='prompter' and safe_path(path): paths.append(path)
                for child in node.get('replies',[]): visit(child,path)
            visit(tree['prompt'],[])
            candidates=[p for p in paths if 0<len(p)<=9 and sum(len(m['text']) for m in p)<=12000]
            if not candidates:continue
            # One request per tree; prefer an available multi-turn conversation.
            path=max(candidates,key=len);last=path[-1];multi=len(path)>1
            pools[multi][last['lang']].append((tree['message_tree_id'],path))
    rng=random.Random(SEED);records=[];coverage={}
    for multi in (True,False):
        groups=pools[multi]
        for pool in groups.values():rng.shuffle(pool)
        selected=[]
        while len(selected)<count//2:
            added=False
            for lang in sorted(groups):
                if groups[lang] and len(selected)<count//2:
                    selected.append((lang,*groups[lang].pop()));added=True
            if not added:raise ValueError('not enough eligible conversation trees')
        for i,(lang,tree,path) in enumerate(selected):
            records.append({'id':'oasst-'+path[-1]['message_id'],'suite':'oasst-multiturn' if multi else 'oasst-single',
                'language':lang,'source_tree':tree,'source_messages':[m['message_id'] for m in path],
                'task_type':'chat','body':{'model':'{{MODEL}}','messages':[{'role':'user' if m['role']=='prompter' else 'assistant','content':m['text']} for m in path],
                'max_tokens':128,'temperature':0,'stream':bool(i%2)}})
        coverage[str(multi)]={k:len(v) for k,v in groups.items()}
    return records


def scenarios():
    records=[]
    tool={'type':'function','function':{'name':'lookup_weather','description':'Look up weather for a city',
          'parameters':{'type':'object','properties':{'city':{'type':'string'}},'required':['city'],'additionalProperties':False}}}
    for i in range(24):
        city=['Helsinki','Tokyo','Paris','Chennai'][i%4]
        records.append({'id':f'tool-{i:03}','suite':'tool-call','expect_tool':{'name':'lookup_weather','arguments':{'city':city}},
          'body':{'model':'{{MODEL}}','messages':[{'role':'user','content':f'Use lookup_weather for {city}.'}],
                  'tools':[tool],'tool_choice':{'type':'function','function':{'name':'lookup_weather'}},
                  'max_tokens':128,'temperature':0,'stream':bool(i%2)}})
    for i in range(24):
        records.append({'id':f'tool-history-{i:03}','suite':'tool-history','body':{'model':'{{MODEL}}',
            'messages':[{'role':'user','content':'What is the weather in Helsinki?'},
              {'role':'assistant','content':None,'tool_calls':[{'id':'call_fixture','type':'function','function':{'name':'lookup_weather','arguments':'{"city":"Helsinki"}'}}]},
              {'role':'tool','tool_call_id':'call_fixture','content':'{"temperature_c":12,"condition":"sunny"}'},
              {'role':'user','content':'Summarize the result in one sentence.'}],
            'tools':[tool],'tool_choice':'none','max_tokens':64,'temperature':0,'stream':bool(i%2)}})
    fragments=['{"region":"north","active":true,"count":7}\n','def add(a, b):\n    return a + b\n','これは文脈処理のテストです。\n']
    for i in range(12):
        text=(fragments[i%3]*5000)[:(16000 if i<6 else 64000)]
        records.append({'id':f'long-{i:03}','suite':'synthetic-long-context','body':{'model':'{{MODEL}}',
          'messages':[{'role':'user','content':'Read the following data and reply only with OK.\n'+text}],
          'max_tokens':16,'temperature':0,'stream':bool(i%2)}})
    return records


def main():
    ap=argparse.ArgumentParser(description=__doc__);ap.add_argument('--corpus',required=True);ap.add_argument('--out-dir',required=True)
    ap.add_argument('--model-config',default=str(DEFAULT_MODEL_CONFIG));ap.add_argument('--oasst-source');ap.add_argument('--oasst-count',type=int,default=600);ap.add_argument('--conversation-max-tokens',type=int,default=128);args=ap.parse_args()
    out=Path(args.out_dir);out.mkdir(parents=True,exist_ok=True)
    models=json.loads(Path(args.model_config).read_text())['models']
    if not models or len({m['id'] for m in models})!=len(models): raise ValueError('model config needs distinct model IDs')
    core=[json.loads(l) for l in Path(args.corpus).read_text().splitlines()]
    for r in core:r['task_type']=TASKS[r['suite']]
    plans={'quality-3000':assign(core,models)}
    if args.oasst_source:
        if args.oasst_count<2 or args.oasst_count%2 or args.conversation_max_tokens<1: raise ValueError('positive even conversation count and positive output cap required')
        conversations=oasst(args.oasst_source,args.oasst_count)
        for r in conversations:r['body']['max_tokens']=args.conversation_max_tokens
        plans[f'conversations-{args.oasst_count}']=assign(conversations,models)
    plans['contracts-60']=assign(scenarios(),models)
    manifest={'seed':SEED,'core_sha256':hashlib.sha256(Path(args.corpus).read_bytes()).hexdigest(),
              'oasst_sha256':hashlib.sha256(Path(args.oasst_source).read_bytes()).hexdigest() if args.oasst_source else None,
              'models':models,'model_config_sha256':hashlib.sha256(Path(args.model_config).read_bytes()).hexdigest(),'plans':{}}
    for name,records in plans.items():
        path=out/(name+'.jsonl');path.write_text(''.join(json.dumps(r,ensure_ascii=False)+'\n' for r in records))
        manifest['plans'][name]={'count':len(records),'sha256':hashlib.sha256(path.read_bytes()).hexdigest(),
           'languages':dict(collections.Counter(r.get('language','unspecified') for r in records)),
           'models':dict(collections.Counter(r['body']['model'] for r in records)),
           'streamed':sum(bool(r['body'].get('stream')) for r in records)}
    (out/'plan-manifest.json').write_text(json.dumps(manifest,indent=2));print(json.dumps(manifest,indent=2))

if __name__=='__main__':main()
