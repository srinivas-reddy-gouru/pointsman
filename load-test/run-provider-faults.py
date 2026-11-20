#!/usr/bin/env python3
"""PROVIDER FAULTS ON THE v1 ACCOUNTING PROFILE (v1 qualification gate 4, Q04.13-Q04.15, 25 September 2026).

Two controllable OpenAI-compatible fake providers (fake-provider.py, :8095 and :8096) serve a model and its explicit
fallback (model ids are globally unique, so the alternative is the ladder's fallback rung) behind the gateway (host JVM :8080 from run-gateways.sh, v1 accounting flags, journal on). A healthy
baseline shows which deployment is primary; each scenario then faults the primary, the second deployment stays healthy,
and every verdict is read from the fake providers' OWN request logs and the ledger, never from the gateway's view alone:

  S1 baseline        all served
  S2 429+Retry-After all served by the secondary; the primary sees at most a couple of attempts while cooling down
                     (no retry storm) and serves again as soon as Retry-After has passed (429 opens no breaker)
  S3 5xx             all served by the secondary; the primary's attempts stop once its breaker opens; after the open
                     window it serves again
  S4 both 5xx        every request refused, with a bounded latency, a bounded number of attempts and no charge
  S5 connect timeout a deployment on an unroutable address: requests are served, latency bounded
  S6 partial stream  the primary sends two chunks and closes: the caller gets those chunks and an in-band end, the
                     answer is NOT replayed on the secondary, and the ledger row states its usage truthfully
     garbage stream  the primary sends non-SSE bytes before any chunk: falling back is allowed (nothing was delivered)
  S7 client abort    the caller leaves a slow stream after two chunks: the primary's connection is closed (the fake
                     records the failed write), one ledger row, and the in-flight gauge returns to zero

Exit 0 only when every check held; evidence in $EVIDENCE (results.json, provider logs, ledger rows).
"""
import base64, json, os, pathlib, socket, subprocess, sys, time, urllib.error, urllib.request, uuid

HERE = pathlib.Path(__file__).resolve().parent
EVIDENCE = pathlib.Path(os.environ['EVIDENCE']); EVIDENCE.mkdir(parents=True, exist_ok=True)
PROJECT = os.environ.get('FAULTS_PROJECT', 'pointsman-provider-faults')
AUTH = 'Basic ' + base64.b64encode(b'loadadmin:loadpass123').decode()
RUN = 'pf-' + uuid.uuid4().hex[:10]
V1_ENV = ('POINTSMAN_BUDGET_MANIFEST_ENABLED=true POINTSMAN_BUDGET_RECONCILE_APPLY_ENABLED=true '
          'POINTSMAN_BUDGET_RECONCILE_TRANSACTION_FIRST=true POINTSMAN_BUDGET_FAILURE_MODE=deny POINTSMAN_TOKENS_MODE=tokenizer')
FAKES = {'fake-a': 8095, 'fake-b': 8096}
results = {'run': RUN, 'checks': {}, 'problems': [], 'scenarios': {}}
procs = []


def log(msg):
    line = time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()) + ' ' + msg
    print(line, flush=True)
    with open(EVIDENCE / 'status', 'a') as f:
        f.write(line + '\n')


def check(name, ok, detail):
    results['checks'][name] = {'pass': bool(ok), 'detail': detail}
    if not ok:
        results['problems'].append('%s: %s' % (name, detail))
    log(('PASS ' if ok else 'FAIL ') + name + ': ' + str(detail))



def subnet_overlay():
    """FAULTS_SUBNET (7 Oct 2026, as run-dependency-outage.sh's OUTAGE_SUBNET): an explicit subnet for the project network on a
    host whose predefined Docker address pools are exhausted by retained projects. Unset = the original behaviour."""
    subnet = os.environ.get('FAULTS_SUBNET')
    if not subnet:
        return []
    path = EVIDENCE / 'subnet.compose.yml'
    path.write_text('networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' % subnet)
    return ['-f', str(path)]

def compose(*args):
    return subprocess.run(['docker', 'compose', '-p', PROJECT, '-f', 'docker-compose.yml', '-f', 'soak-stores.compose.yml', *subnet_overlay(), *args],
                          cwd=HERE, text=True, capture_output=True)


def psql(sql):
    r = compose('exec', '-T', 'postgres', 'psql', '-U', 'postgres', '-d', 'pointsman', '-Atc', sql)
    if r.returncode:
        raise RuntimeError('psql: ' + r.stderr[-400:])
    return r.stdout.strip()


def http(method, url, body=None, headers=None, timeout=60):
    req = urllib.request.Request(url, method=method, data=None if body is None else json.dumps(body).encode(),
                                 headers={'Content-Type': 'application/json', **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else None), dict(r.headers)
    except urllib.error.HTTPError as h:
        raw = h.read()
        try:
            return h.code, json.loads(raw), dict(h.headers)
        except ValueError:
            return h.code, raw.decode()[:300], dict(h.headers)


def admin(method, path, body=None):
    return http(method, 'http://127.0.0.1:8080' + path, body, {'Authorization': AUTH})


def fake(name, method, path, body=None):
    return http(method, 'http://127.0.0.1:%d%s' % (FAKES[name], path), body)[1]


def chat(key, model, label, timeout=60):
    cid = '%s-%s-%s' % (RUN, label, uuid.uuid4().hex[:6])
    t = time.time()
    st, body, hdr = http('POST', 'http://127.0.0.1:8080/v1/chat/completions',
                         {'model': model, 'max_tokens': 50, 'messages': [{'role': 'user', 'content': '%s: say hello' % cid}]},
                         {'Authorization': 'Bearer ' + key, 'X-Cache-Control': 'no-store', 'X-Request-ID': cid}, timeout)
    code = body.get('error', {}).get('code') if isinstance(body, dict) and 'error' in body else None
    return {'cid': cid, 'status': st, 'code': code, 'latency_ms': round((time.time() - t) * 1000),
            'attempted': hdr.get('X-Attempted-Models'), 'resolution': hdr.get('X-Model-Resolution')}


def dechunk(raw):
    """The body so far of an HTTP/1.1 response: headers stripped and chunked transfer decoded (an incomplete last chunk
    is left out). Run 1 of this fixture split SSE lines on chunk-size lines and read every content chunk as empty."""
    head, sep, rest = raw.partition(b'\r\n\r\n')
    if not sep:
        return b''
    if b'transfer-encoding: chunked' not in head.lower():
        return rest
    out = b''
    while True:
        line, sep, rest2 = rest.partition(b'\r\n')
        if not sep:
            return out
        try:
            size = int(line.split(b';')[0].strip() or b'0', 16)
        except ValueError:
            return out
        if size == 0 or len(rest2) < size:
            return out   # the end of the body, or a chunk not yet complete
        out += rest2[:size]
        rest = rest2[size + 2:]


def stream(key, model, label, read_chunks=None, timeout=60):
    """A raw SSE client: returns the status, the data lines received and how it ended. read_chunks = leave after N."""
    cid = '%s-%s-%s' % (RUN, label, uuid.uuid4().hex[:6])
    body = json.dumps({'model': model, 'max_tokens': 50, 'stream': True,
                       'messages': [{'role': 'user', 'content': '%s: say hello' % cid}]}).encode()
    s = socket.create_connection(('127.0.0.1', 8080), timeout=timeout)
    s.sendall(('POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n'
               'Authorization: Bearer %s\r\nX-Cache-Control: no-store\r\nX-Request-ID: %s\r\nContent-Length: %d\r\n'
               'Connection: close\r\n\r\n' % (key, cid, len(body))).encode() + body)
    buf, data, t, status, left_at = b'', [], time.time(), None, None
    try:
        while True:
            part = s.recv(65536)
            if not part:
                break
            buf += part
            if status is None and b'\r\n' in buf:
                status = int(buf.split(b'\r\n', 1)[0].split()[1])
            data = [l[5:].strip() for l in dechunk(buf).decode(errors='replace').split('\n') if l.startswith('data:')]
            content = [d for d in data if d.startswith('{') and '"content"' in d]
            if read_chunks is not None and len(content) >= read_chunks:
                left_at = time.time()
                break
    except socket.timeout:
        data.append('<client timeout>')
    finally:
        s.close()
    raw = dechunk(buf).decode(errors='replace')
    data = [l[5:].strip() for l in raw.split('\n') if l.startswith('data:')]
    return {'cid': cid, 'status': status, 'data': data[:20], 'raw': raw[:1500], 'done': any(d == '[DONE]' for d in data),
            'error_event': 'event: error' in raw or any('"error"' in d for d in data),
            'content_chunks': sum(1 for d in data if d.startswith('{') and '"content"' in d),
            'latency_ms': round((time.time() - t) * 1000), 'left_at': left_at}


def ledger(cid, wait_s=15):
    """The request's ledger rows; waits (bounded) for delivery, which is asynchronous to the response (run 1 read one
    row before it was written)."""
    end = time.time() + wait_s
    while True:
        rows = ledger_now(cid)
        if rows or time.time() >= end:
            return rows
        time.sleep(0.5)


def ledger_now(cid):
    return psql("select status || '|' || coalesce(error_type,'-') || '|' || usage_provenance || '|' || cost_usd || '|' ||"
                " total_tokens from usage_events where client_request_id = '%s'" % cid).splitlines()


def attempts(name, since):
    return [e for e in fake(name, 'GET', '/__log') if e['at'] >= since]


def main():
    log('STORES AND GATEWAYS')
    compose('down', '--volumes', '--remove-orphans')
    up = compose('up', '-d', 'postgres', 'redis', 'redis-counter', 'wiremock')
    (EVIDENCE / 'compose-up.log').write_text(up.stdout + up.stderr)
    if up.returncode:
        raise RuntimeError('stores did not start')
    time.sleep(8)
    for name, port in FAKES.items():
        procs.append(subprocess.Popen([sys.executable, str(HERE / 'fake-provider.py'), str(port)],
                                      stdout=open(EVIDENCE / ('%s.log' % name), 'w'), stderr=subprocess.STDOUT))
    env = dict(os.environ, COUNTER_REDIS_PORT='6381', BUDGET_STORE_CHECKS='enforce', CACHE_STORE_CHECKS='enforce',
               JOURNAL='on', GATEWAY_EXTRA_ENV=V1_ENV, OTEL_ENABLED='false')
    g = subprocess.run(['./run-gateways.sh'], cwd=HERE, env=env, text=True, capture_output=True, timeout=900)
    (EVIDENCE / 'run-gateways.log').write_text(g.stdout + g.stderr)
    if g.returncode:
        raise RuntimeError('gateways did not start: ' + g.stdout[-600:])
    results['gateway_build'] = [l for l in g.stdout.splitlines() if l.startswith('-- jar')]

    log('SETUP')
    for name, port in list(FAKES.items()) + [('fake-dead', None)]:
        base = 'http://127.0.0.1:%d' % port if port else 'http://10.255.255.1:9'
        st, body, _ = admin('POST', '/admin/registry/providers', {
            'name': name, 'adapter_type': 'openai_compatible', 'base_url': base, 'credential_ref': 'env:OPENAI_API_KEY',
            'quirks': {'streamUsage': 'stream_options'}, 'timeout_ms': 3000 if name == 'fake-dead' else 10000, 'enabled': True})
        if st not in (200, 201):
            raise RuntimeError('provider %s: %s %s' % (name, st, body))
    # Model ids are globally unique in the registry, so the healthy alternative is the ladder's EXPLICIT FALLBACK rung:
    # gpt-fault (fake-a) and gpt-dead (the unroutable deployment) both fall back to gpt-fault-b (fake-b).
    for model, provider, fallback in (('gpt-fault-b', 'fake-b', None), ('gpt-fault', 'fake-a', 'gpt-fault-b'),
                                      ('gpt-dead', 'fake-dead', 'gpt-fault-b')):
        row = {'provider_name': provider, 'model_id': model, 'input_per1k': 0.0002, 'output_per1k': 0.0006,
               'context_window': 128000, 'capabilities': {'token_encoding': 'cl100k_base'}, 'enabled': True}
        if fallback:
            row['fallback_model'] = fallback
        st, body, _ = admin('POST', '/admin/registry/models', row)
        if st not in (200, 201):
            raise RuntimeError('model %s/%s: %s %s' % (provider, model, st, body))
    st, org, _ = admin('POST', '/admin/organizations', {'name': 'faults-' + RUN, 'max_budget': 100})
    st, key, _ = admin('POST', '/admin/organizations/%s/keys' % org['id'],
                       {'label': 'faults', 'kind': 'service', 'rate_limit_rpm': 1000000, 'rate_limit_tpm': 1000000000})
    api_key = key['key']
    time.sleep(3)   # the registry change reaches both processes

    log('S1 BASELINE')
    for f in FAKES:
        fake(f, 'POST', '/__mode', {'mode': 'ok'})
    t = time.time()
    warm = None
    for _ in range(20):   # the tenant's first request activates its budget epoch
        warm = chat(api_key, 'gpt-fault', 'warm')
        if warm['status'] == 200:
            break
        time.sleep(1)
    base = [chat(api_key, 'gpt-fault', 's1') for _ in range(10)]
    hits = {f: len(attempts(f, t)) for f in FAKES}
    primary = max(hits, key=hits.get); secondary = [f for f in FAKES if f != primary][0]
    results['scenarios']['s1'] = {'outcomes': base, 'hits': hits, 'primary': primary}
    check('s1_all_served', all(o['status'] == 200 for o in base), [o['status'] for o in base])
    check('s1_primary_identified', hits[primary] >= 8, hits)

    log('S2 429 WITH RETRY-AFTER on %s' % primary)
    fake(primary, 'POST', '/__mode', {'mode': '429', 'retry_after': 5})
    t = time.time(); outs = []
    while time.time() - t < 4.5:
        outs.append(chat(api_key, 'gpt-fault', 's2')); time.sleep(0.3)
    during = attempts(primary, t)
    fake(primary, 'POST', '/__mode', {'mode': 'ok'})
    time.sleep(max(0, t + 6 - time.time()))
    t2 = time.time(); after = [chat(api_key, 'gpt-fault', 's2-after') for _ in range(5)]
    back = attempts(primary, t2)
    results['scenarios']['s2'] = {'outcomes': outs, 'primary_attempts_during': len(during), 'after': after, 'primary_after': len(back)}
    check('s2_all_served', all(o['status'] == 200 for o in outs + after), sorted({o['status'] for o in outs + after}))
    check('s2_no_retry_storm', 1 <= len(during) <= 3, '%d primary attempts over %d requests while cooling down' % (len(during), len(outs)))
    check('s2_primary_serves_after_retry_after', len(back) >= 3, '%d of 5 on the primary once Retry-After passed (no breaker)' % len(back))

    log('S3 5xx on %s' % primary)
    fake(primary, 'POST', '/__mode', {'mode': '500'})
    t = time.time(); outs = [chat(api_key, 'gpt-fault', 's3') for _ in range(20)]
    during = attempts(primary, t)
    fake(primary, 'POST', '/__mode', {'mode': 'ok'})
    time.sleep(12)   # the breaker's open window (10 s) passes
    t2 = time.time(); after = [chat(api_key, 'gpt-fault', 's3-after') for _ in range(10)]
    back = attempts(primary, t2)
    results['scenarios']['s3'] = {'outcomes': outs, 'primary_attempts_during': len(during), 'after': after, 'primary_after': len(back)}
    check('s3_all_served', all(o['status'] == 200 for o in outs + after), sorted({o['status'] for o in outs + after}))
    check('s3_breaker_stops_attempts', len(during) <= 10, '%d primary attempts for 20 requests' % len(during))
    check('s3_primary_recovers', len(back) >= 5, '%d of 10 on the primary after the open window' % len(back))

    log('S4 BOTH DEPLOYMENTS 5xx')
    for f in FAKES:
        fake(f, 'POST', '/__mode', {'mode': '500'})
    t = time.time(); outs = [chat(api_key, 'gpt-fault', 's4') for _ in range(5)]
    tot = sum(len(attempts(f, t)) for f in FAKES)
    for f in FAKES:
        fake(f, 'POST', '/__mode', {'mode': 'ok'})
    rows = {o['cid']: ledger(o['cid']) for o in outs}
    results['scenarios']['s4'] = {'outcomes': outs, 'provider_attempts': tot, 'ledger': rows}
    check('s4_refused', all(o['status'] >= 500 for o in outs), [(o['status'], o['code']) for o in outs])
    check('s4_bounded_latency', max(o['latency_ms'] for o in outs) < 10000, [o['latency_ms'] for o in outs])
    check('s4_bounded_attempts', tot <= 5 * 5, '%d provider attempts for 5 requests (ladder max-attempts 5)' % tot)
    check('s4_no_charge', all(r and all(float(x.split('|')[3]) == 0 for x in r) for r in rows.values()), rows)
    time.sleep(12)   # breakers opened by S4 close before the next scenario

    log('S5 CONNECT TIMEOUT (unroutable deployment)')
    t = time.time(); outs = [chat(api_key, 'gpt-dead', 's5', timeout=60) for _ in range(4)]
    dead = psql("select count(*) from provider_dispatches d join usage_events u on u.request_id = d.request_id"
                " where d.provider = 'fake-dead' and u.client_request_id like '%s-s5-%%'" % RUN)
    results['scenarios']['s5'] = {'outcomes': outs, 'dispatches_to_dead': dead}
    check('s5_served', all(o['status'] == 200 for o in outs), [(o['status'], o['code']) for o in outs])
    check('s5_bounded_latency', max(o['latency_ms'] for o in outs) < 15000, [o['latency_ms'] for o in outs])

    log('S6 PARTIAL STREAM THEN DISCONNECT on %s' % primary)
    fake(primary, 'POST', '/__mode', {'mode': 'partial-close'})
    t = time.time(); outs = [stream(api_key, 'gpt-fault', 's6') for _ in range(3)]
    sec = [e for e in attempts(secondary, t) if e['stream']]
    time.sleep(3)
    rows = {o['cid']: ledger(o['cid']) for o in outs}
    results['scenarios']['s6'] = {'outcomes': outs, 'secondary_stream_attempts': len(sec), 'ledger': rows}
    check('s6_partial_delivered_then_ended', all(o['status'] == 200 and o['content_chunks'] >= 2 and not o['done']
                                                 and 'upstream_stream_truncated' in o['raw'] for o in outs),
          [(o['status'], o['content_chunks'], o['done'], o['error_event']) for o in outs])
    check('s6_no_replay_on_secondary', len(sec) == 0, '%d stream attempts reached the secondary' % len(sec))
    check('s6_one_ledger_row_each', all(len(r) == 1 for r in rows.values()), rows)
    check('s6_usage_not_claimed_observed', all(r and r[0].split('|')[2] != 'OBSERVED' for r in rows.values()), rows)
    fake(primary, 'POST', '/__mode', {'mode': 'garbage'})
    t = time.time(); g_outs = [stream(api_key, 'gpt-fault', 's6g') for _ in range(2)]
    results['scenarios']['s6_garbage'] = {'outcomes': g_outs, 'secondary_attempts': len(attempts(secondary, t)),
                                          'ledger': {o['cid']: ledger(o['cid']) for o in g_outs}}
    check('s6_garbage_bounded_and_answered', all(o['status'] is not None and o['latency_ms'] < 20000 for o in g_outs),
          [(o['status'], o['content_chunks'], o['done'], o['latency_ms']) for o in g_outs])
    fake(primary, 'POST', '/__mode', {'mode': 'ok'})

    log('S7 CLIENT ABORT WHILE UPSTREAM GENERATES on %s' % primary)
    fake(primary, 'POST', '/__mode', {'mode': 'slow'})
    time.sleep(1)
    t = time.time(); outs = [stream(api_key, 'gpt-fault', 's7', read_chunks=2) for _ in range(3)]
    time.sleep(8)
    ups = [e for e in attempts(primary, t) if e['stream']]
    rows = {o['cid']: ledger(o['cid']) for o in outs}
    prom = urllib.request.urlopen('http://127.0.0.1:8080/actuator/prometheus', timeout=10).read().decode()
    in_flight = [l for l in prom.splitlines() if l.startswith('gateway_intake_in_flight')]
    results['scenarios']['s7'] = {'outcomes': outs, 'upstream': ups, 'ledger': rows, 'in_flight': in_flight}
    fake(primary, 'POST', '/__mode', {'mode': 'ok'})
    check('s7_upstream_was_generating', len(ups) == 3 and all(o['content_chunks'] >= 2 for o in outs),
          '%d upstream streams; chunks read %s' % (len(ups), [o['content_chunks'] for o in outs]))
    check('s7_upstream_closed_after_abort', all(e['disconnected_at'] is not None and e['disconnected_at'] - e['at'] < 15 for e in ups),
          [(round(e['disconnected_at'] - e['at'], 1) if e['disconnected_at'] else None) for e in ups])
    check('s7_one_ledger_row_each', all(len(r) == 1 for r in rows.values()), rows)
    check('s7_in_flight_returns_to_zero', in_flight and all(l.split()[-1] in ('0.0', '0') for l in in_flight), in_flight)

    (EVIDENCE / 'provider-logs.json').write_text(json.dumps({f: fake(f, 'GET', '/__log') for f in FAKES}, indent=1))
    (EVIDENCE / 'ledger.txt').write_text(psql("select coalesce(client_request_id,'') || ',' || status || ',' || coalesce(error_type,'')"
                                              " || ',' || usage_provenance || ',' || cost_usd from usage_events order by created_at"))


if __name__ == '__main__':
    rc = 1
    try:
        main()
        rc = 0 if not results['problems'] else 1
    except Exception as exc:
        results['error'] = repr(exc)
        log('ERROR ' + repr(exc))
    finally:
        (EVIDENCE / 'results.json').write_text(json.dumps(results, indent=2, default=str))
        subprocess.run(['./stop-gateways.sh'], cwd=HERE, capture_output=True)
        for p in procs:
            p.terminate()
        down = compose('down', '--volumes', '--remove-orphans')
        (EVIDENCE / 'compose-down.log').write_text(down.stdout + down.stderr)
        log('TERMINAL %s rc=%d %s' % ('PASS' if rc == 0 else 'FAIL', rc, '; '.join(results['problems'][:6]) or results.get('error', '')))
    sys.exit(rc)
