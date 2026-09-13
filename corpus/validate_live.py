#!/usr/bin/env python3
"""Bounded live-provider contract validation. No answer execution or learning feedback.

The plan names each model explicitly; rates are USD per million tokens. The request
budget is a conservative admission estimate, not a provider invoice reconciliation.
Results contain model output: keep them private and out of git.
"""
import argparse
import concurrent.futures
import hashlib
import json
import math
import os
from pathlib import Path
import time
import urllib.error
import urllib.request
from collections import Counter, defaultdict
from score import GRADERS, check_envelope, text_of


def assemble_sse(lines, sent_at):
    result = {'object': 'chat.completion', 'choices': [{'index': 0, 'message':
              {'role': 'assistant', 'content': ''}, 'finish_reason': None}]}
    metrics = {'first_event_ms': None, 'ttft_ms': None, 'done': False, 'chunks': 0}
    calls = {}
    data = []
    def event(payload):
        if payload == '[DONE]':
            metrics['done'] = True
            return
        chunk = json.loads(payload)  # Malformed JSON must fail, never disappear.
        if not isinstance(chunk, dict):
            raise ValueError('SSE event is not an object')
        if chunk.get('error'):
            error = chunk['error']
            raise ValueError('SSE error: ' + str(error.get('code', error.get('type', 'unknown'))))
        if chunk.get('object') != 'chat.completion.chunk':
            raise ValueError('wrong SSE object')
        elapsed = (time.monotonic() - sent_at) * 1000
        if metrics['first_event_ms'] is None:
            metrics['first_event_ms'] = elapsed
        metrics['chunks'] += 1
        for key in ('id', 'created', 'model', 'usage'):
            if chunk.get(key) is not None:
                result[key] = chunk[key]
        for choice in chunk.get('choices', []):
            if choice.get('index') != 0:
                raise ValueError('unexpected choice index')
            delta = choice.get('delta') or {}
            if delta.get('role') not in (None, 'assistant'):
                raise ValueError('unexpected delta role')
            if delta.get('content') or delta.get('tool_calls'):
                if metrics['ttft_ms'] is None:
                    metrics['ttft_ms'] = elapsed
            result['choices'][0]['message']['content'] += delta.get('content') or ''
            for call in delta.get('tool_calls') or []:
                index = call.get('index')
                if not isinstance(index, int) or index < 0:
                    raise ValueError('missing tool delta index')
                item = calls.setdefault(index, {'id': '', 'type': 'function',
                                                  'function': {'name': '', 'arguments': ''}})
                for key in ('id', 'type'):
                    if call.get(key): item[key] = call[key]
                for key in ('name', 'arguments'):
                    item['function'][key] += (call.get('function') or {}).get(key) or ''
            if choice.get('finish_reason') is not None:
                result['choices'][0]['finish_reason'] = choice['finish_reason']
    for raw in lines:
        line = raw.decode('utf-8').rstrip('\r\n')
        if line == '':
            if data:
                event('\n'.join(data)); data = []
                if metrics['done']: break
        elif line.startswith('data:'):
            data.append(line[5:].lstrip(' '))
    if data and not metrics['done']: event('\n'.join(data))
    if not metrics['done']: raise ValueError('SSE closed without [DONE]')
    if result['choices'][0]['finish_reason'] is None:
        raise ValueError('SSE missing terminal finish_reason')
    if calls:
        if sorted(calls) != list(range(len(calls))): raise ValueError('non-contiguous tool indexes')
        result['choices'][0]['message']['tool_calls'] = [calls[i] for i in sorted(calls)]
    return result, metrics


def tool_violations(response, expected):
    calls = response['choices'][0]['message'].get('tool_calls') or []
    if not calls: return ['expected a tool call']
    problems = []
    for call in calls:
        if not call.get('id') or call.get('type') != 'function': problems.append('invalid tool envelope')
        fn = call.get('function') or {}
        if fn.get('name') != expected['name']: problems.append('wrong tool name')
        try:
            args = json.loads(fn['arguments'])
            if args != expected['arguments']: problems.append('wrong tool arguments')
        except (ValueError, KeyError, TypeError): problems.append('invalid tool argument JSON')
    return problems


def run_one(record, url, key, timeout):
    body = record['body']
    request_id = 'corpus-' + record['id']
    headers = {'Authorization': 'Bearer ' + key, 'Content-Type': 'application/json',
               'X-Cache-Control': 'no-cache', 'X-Request-ID': request_id,
               'X-Task-Type': record.get('task_type', 'chat')}
    started = time.monotonic()
    result = {'id': record['id'], 'suite': record['suite'], 'model_requested': body['model'],
              'stream': bool(body.get('stream')), 'request_id': request_id,
              'input_bytes': len(json.dumps(body, ensure_ascii=False).encode()),
              'message_count': len(body['messages']), 'language': record.get('language'),
              'status': 0, 'error': None, 'violations': [], 'response': None,
              'ttft_ms': None, 'first_event_ms': None}
    req = urllib.request.Request(url.rstrip('/') + '/v1/chat/completions',
                                 data=json.dumps(body).encode(), headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as response:
            result['status'] = response.status
            selected = ('x-request-id','x-served-provider','x-provider-model','x-cache','x-decision-id',
                        'x-usage-source','content-type')
            result['headers'] = {k.lower(): v for k,v in response.headers.items() if k.lower() in selected}
            if body.get('stream'):
                if 'text/event-stream' not in response.headers.get('Content-Type', ''):
                    raise ValueError('stream response has wrong content type')
                result['response'], metrics = assemble_sse(response, started)
                result.update(metrics)
            else:
                result['response'] = json.load(response)
            result['violations'] = check_envelope(result['response'])
            if result['headers'].get('x-request-id') != request_id:
                result['violations'].append('request id not preserved')
            if result['headers'].get('x-cache','').startswith('HIT'):
                result['violations'].append('unexpected cached response')
            if record.get('expect_tool'):
                result['violations'] += tool_violations(result['response'], record['expect_tool'])
            check = record.get('check', {})
            if check.get('type') in ('numeric_exact', 'letter_exact'):
                result['answer_correct'] = bool(GRADERS[check['type']](text_of(result['response']), check))
    except urllib.error.HTTPError as error:
        result['status'] = error.code
        # Retain typed error, without reflecting potentially sensitive prompt fragments.
        try:
            e = json.load(error).get('error', {})
            result['error'] = {'type': e.get('type'), 'code': e.get('code')}
        except (ValueError, AttributeError): result['error'] = 'HTTP error without JSON envelope'
    except Exception as error:
        result['error'] = type(error).__name__ + ': ' + str(error)[:240]
    result['latency_ms'] = (time.monotonic() - started) * 1000
    return result


def percentile(values, p):
    if not values: return None
    return sorted(values)[max(0, math.ceil(len(values)*p)-1)]


def summarize(rows):
    buckets = defaultdict(list)
    for row in rows:
        buckets['all'].append(row)
        buckets['model:' + row['model_requested']].append(row)
        buckets['suite:' + row['suite']].append(row)
        buckets['stream:' + str(row['stream']).lower()].append(row)
    summary = {}
    for name, items in buckets.items():
        good = [r for r in items if r['status']==200 and not r['error'] and not r['violations']]
        usage = [r['response'].get('usage',{}) for r in good]
        graded = [r['answer_correct'] for r in good if 'answer_correct' in r]
        summary[name] = {'requests':len(items),'passed':len(good),
            'statuses':dict(Counter(str(r['status']) for r in items)),
            'errors':dict(Counter(str(r['error']) for r in items if r['error'])),
            'violations':dict(Counter(v for r in items for v in r['violations'])),
            'finish_reasons':dict(Counter(r['response']['choices'][0]['finish_reason'] for r in good)),
            'prompt_tokens':sum(u.get('prompt_tokens',0) for u in usage),
            'completion_tokens':sum(u.get('completion_tokens',0) for u in usage),
            'latency_ms':{str(p):percentile([r['latency_ms'] for r in good],p) for p in (.5,.95,.99)},
            'ttft_ms':{str(p):percentile([r['ttft_ms'] for r in good if r['ttft_ms'] is not None],p) for p in (.5,.95,.99)},
            'graded':len(graded),'answer_correct':sum(graded)}
    return summary


def estimate_plan(records):
    if not records: raise ValueError('plan must not be empty')
    if len({r['id'] for r in records}) != len(records): raise ValueError('duplicate record ids')
    total = 0.0
    for r in records:
        rates = r['rates_per_million']; cap = r['body']['max_tokens']; attempts = r.get('attempt_multiplier', 3)
        if len(rates)!=2 or any(not isinstance(x,(int,float)) or isinstance(x,bool) or not math.isfinite(x) or x<0 for x in rates):
            raise ValueError('rates must be two finite nonnegative numbers')
        if type(cap) is not int or cap<1 or type(attempts) is not int or attempts<1:
            raise ValueError('positive integer output caps and attempt multipliers are required')
        total += ((len(json.dumps(r['body'],ensure_ascii=False).encode())+2048)*rates[0]+cap*rates[1])*attempts/1e6
    return total


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--plan', required=True)
    parser.add_argument('--out', required=True)
    parser.add_argument('--url', default='http://127.0.0.1:8092')
    parser.add_argument('--concurrency',type=int,default=4)
    parser.add_argument('--rps',type=float,default=2)
    parser.add_argument('--timeout',type=float,default=180)
    parser.add_argument('--max-estimated-usd',type=float,default=10)
    parser.add_argument('--max-failures',type=int,default=20)
    args = parser.parse_args()
    if args.concurrency<1 or args.max_failures<1 or any(not math.isfinite(x) or x<=0 for x in (args.rps,args.timeout,args.max_estimated_usd)):
        parser.error('positive finite limits required')
    key = os.environ.get('POINTSMAN_KEY')
    if not key: parser.error('POINTSMAN_KEY is required')
    records = [json.loads(l) for l in Path(args.plan).read_text().splitlines()]
    # Entire-plan estimate uses serialized UTF-8 bytes + framing allowance, output caps,
    # declared rates and an explicit upstream-attempt multiplier. No live retry by this driver.
    try: ceiling = estimate_plan(records)
    except (ValueError, KeyError, TypeError) as error: parser.error(str(error))
    if ceiling > args.max_estimated_usd: parser.error(f'plan estimate ${ceiling:.2f} exceeds budget')
    if Path(args.out).exists(): parser.error('output exists; use a new run name to preserve evidence')
    manifest = {'plan_sha256':hashlib.sha256(Path(args.plan).read_bytes()).hexdigest(),
                'runner_sha256':hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
                'started_utc':time.strftime('%Y-%m-%dT%H:%M:%SZ',time.gmtime()),
                'planned':len(records),'concurrency':args.concurrency,'rps_ceiling':args.rps,
                'estimated_upper_usd':ceiling,'max_estimated_usd':args.max_estimated_usd,
                'feedback':'disabled; contract run, not learning-quality benchmark'}
    Path(args.out+'.manifest.json').write_text(json.dumps(manifest,indent=2))
    rows=[]; failures=0; iterator=iter(records); pending=set(); next_send=time.monotonic()
    with Path(args.out).open('w') as output, concurrent.futures.ThreadPoolExecutor(args.concurrency) as pool:
        exhausted=False
        while pending or not exhausted:
            while len(pending)<args.concurrency and not exhausted and failures<args.max_failures:
                record=next(iterator,None)
                if record is None: exhausted=True;break
                time.sleep(max(0,next_send-time.monotonic()))
                next_send=max(next_send,time.monotonic())+1/args.rps
                pending.add(pool.submit(run_one,record,args.url,key,args.timeout))
            if failures>=args.max_failures: exhausted=True
            if not pending: break
            done,pending=concurrent.futures.wait(pending,return_when=concurrent.futures.FIRST_COMPLETED)
            for future in done:
                row=future.result(); rows.append(row)
                output.write(json.dumps(row,ensure_ascii=False)+'\n');output.flush()
                failures+=int(row['status']!=200 or bool(row['error']) or bool(row['violations']))
                if len(rows)%50==0: print(json.dumps({'completed':len(rows),'failed':failures}),flush=True)
    summary={'manifest':manifest,'completed':len(rows),'incomplete':len(rows)!=len(records),'results':summarize(rows)}
    Path(args.out+'.summary.json').write_text(json.dumps(summary,indent=2))
    print(json.dumps({'completed':len(rows),'failed':failures,'incomplete':summary['incomplete']}),flush=True)
    return int(failures>0 or summary['incomplete'])

if __name__=='__main__': raise SystemExit(main())
