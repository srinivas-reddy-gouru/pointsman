#!/usr/bin/env python3
"""Grade MBPP results in disposable, networkless Docker containers. Never on the host."""
import argparse,concurrent.futures,json,re,subprocess,uuid
from pathlib import Path


def grade(record, result, image, timeout):
    response=result.get('response')
    if result.get('error') or result.get('violations') or not response:
        return {'id':record['id'],'outcome':'request_failed'}
    text=response['choices'][0]['message'].get('content') or ''
    match=re.search(r'```(?:python)?\s*(.*?)```',text,re.S)
    code=match.group(1) if match else text
    script='\n'.join([code,record['check'].get('setup','')]+record['check']['asserts'])
    name='pointsman-grade-'+uuid.uuid4().hex
    cmd=['docker','run','--rm','--name',name,'--network','none','--read-only',
         '--cap-drop','ALL','--security-opt','no-new-privileges','--pids-limit','32',
         '--memory','128m','--memory-swap','128m','--cpus','1','--user','65534:65534',
         '--tmpfs','/tmp:rw,noexec,nosuid,size=8m','-i',image,'python3','-I','-']
    try:
        # Model stdout goes to /dev/null: a print loop cannot fill host memory.
        r=subprocess.run(cmd,input=script.encode(),stdout=subprocess.DEVNULL,
                         stderr=subprocess.DEVNULL,timeout=timeout)
        outcome='pass' if r.returncode==0 else 'container_error' if r.returncode in (125,126,127) else 'fail'
    except subprocess.TimeoutExpired:outcome='timeout'
    finally:
        subprocess.run(['docker','rm','-f',name],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    return {'id':record['id'],'model':result['model_requested'],'outcome':outcome}


def main():
    ap=argparse.ArgumentParser(description=__doc__);ap.add_argument('--corpus',required=True);ap.add_argument('--results',required=True)
    ap.add_argument('--out',required=True);ap.add_argument('--image',required=True);ap.add_argument('--timeout',type=int,default=15)
    ap.add_argument('--workers',type=int,default=2);args=ap.parse_args()
    corpus={r['id']:r for r in (json.loads(l) for l in Path(args.corpus).read_text().splitlines()) if r.get('check',{}).get('type')=='python_asserts'}
    results=[json.loads(l) for l in Path(args.results).read_text().splitlines()]
    with concurrent.futures.ThreadPoolExecutor(args.workers) as pool:
        rows=list(pool.map(lambda r:grade(corpus[r['id']],r,args.image,args.timeout),[r for r in results if r['id'] in corpus]))
    Path(args.out).write_text(json.dumps({'image':args.image,'timeout_seconds':args.timeout,'workers':args.workers,'results':rows},indent=2))
    from collections import Counter
    print(dict(Counter(r['outcome'] for r in rows)))
    return int(any(r['outcome']=='container_error' for r in rows))

if __name__=='__main__':raise SystemExit(main())
