#!/usr/bin/env python3
"""TWO GATEWAY PROCESSES RACE FOR THE LAST BUDGET ON ONE COUNTER STORE (v1 qualification Q02.15, 25 September 2026).

The v1 profile runs one replica, but the owner kept shared-counter race correctness: two gateway PROCESSES on one counter
store, in a fixture. This drives exactly that, with the v1 accounting flags (manifest, applier, transaction-first, deny,
enforce, journal per replica, tokenizer), and judges it from outside the gateway:

  1 STORES   the load-test stores (PostgreSQL on tmpfs, cache Redis, a dedicated counter Redis with the counter ACL,
             WireMock) as a disposable compose project; two host JVMs from run-gateways.sh on :8080 and :8081.
  2 WARM     a tenant with an organisation cap is activated by one served request; its estimate E and the counter
             after it settles (C0) are read from the manifest row and the counter store.
  3 RACE     the cap is sized so exactly K more estimates fit: N identical requests (no-store, a slow provider so every
             hold is outstanding at once) are fired from N threads, split evenly across the two processes. Admitted must
             be exactly K = floor((cap - C0) / E), and a sampler reading the counter throughout must never see it above
             the cap.
  4 DRAIN    both processes' appliers run on the same manifest; every owed adjustment must be applied exactly once:
             after the drain each cost counter equals C0 plus the admitted requests' ledger cost, nothing is OWED,
             APPLYING or PRESERVED, and no charge exists twice.

Exit 0 only when every check held. Evidence goes to $EVIDENCE (results.json, the manifest and ledger rows of the tenant,
counter samples). The stores are torn down at the end; nothing outside the project is touched.
"""
import base64, concurrent.futures, json, os, pathlib, subprocess, sys, threading, time, urllib.error, urllib.request, uuid

HERE = pathlib.Path(__file__).resolve().parent
EVIDENCE = pathlib.Path(os.environ['EVIDENCE']); EVIDENCE.mkdir(parents=True, exist_ok=True)
PROJECT = os.environ.get('RACE_PROJECT', 'pointsman-budget-race')
N = int(os.environ.get('RACE_REQUESTS', '40'))
K = int(os.environ.get('RACE_FITS', '9'))
DELAY_MS = int(os.environ.get('RACE_PROVIDER_DELAY_MS', '8000'))
# Arrivals spread over a jitter window after the barrier (run 2 of 25 Sep: fired at one instant, the faster process's
# reserves all landed first - :8081 raced, 20 REFUSED reserve rows, but admitted none - so the admissions were ordered by
# latency, not interleaved). Every hold still outstanding: the jitter is far below the provider delay.
JITTER_MS = int(os.environ.get('RACE_JITTER_MS', '150'))
PORTS = (8080, 8081)
AUTH = 'Basic ' + base64.b64encode(b'loadadmin:loadpass123').decode()
MARKER = 'budget-race-' + uuid.uuid4().hex[:12]
V1_ENV = ('POINTSMAN_BUDGET_MANIFEST_ENABLED=true POINTSMAN_BUDGET_RECONCILE_APPLY_ENABLED=true '
          'POINTSMAN_BUDGET_RECONCILE_TRANSACTION_FIRST=true POINTSMAN_BUDGET_FAILURE_MODE=deny POINTSMAN_TOKENS_MODE=tokenizer')
results = {'project': PROJECT, 'requests': N, 'expected_fits': K, 'provider_delay_ms': DELAY_MS, 'checks': {}, 'problems': []}


def log(message):
    line = time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()) + ' ' + message
    print(line, flush=True)
    with open(EVIDENCE / 'status', 'a') as f:
        f.write(line + '\n')


def run(args, **kw):
    return subprocess.run(args, cwd=HERE, text=True, capture_output=True, **kw)



def subnet_overlay():
    """RACE_SUBNET (7 Oct 2026, as run-dependency-outage.sh's OUTAGE_SUBNET): an explicit subnet for the project network on a
    host whose predefined Docker address pools are exhausted by retained projects. Unset = the original behaviour."""
    subnet = os.environ.get('RACE_SUBNET')
    if not subnet:
        return []
    path = EVIDENCE / 'subnet.compose.yml'
    path.write_text('networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' % subnet)
    return ['-f', str(path)]

def compose(*args):
    return run(['docker', 'compose', '-p', PROJECT, '-f', 'docker-compose.yml', '-f', 'soak-stores.compose.yml', *subnet_overlay(), *args])


def psql(sql):
    r = compose('exec', '-T', 'postgres', 'psql', '-U', 'postgres', '-d', 'pointsman', '-Atc', sql)
    if r.returncode:
        raise RuntimeError('psql failed: ' + r.stderr[-500:])
    return r.stdout.strip()


def counter_get(key):
    r = compose('exec', '-T', 'redis-counter', 'redis-cli', 'GET', key)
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


def chat(port, key, client_id):
    # max_tokens above the provider's 50 completion tokens: every admitted request's estimate exceeds its actual, so every
    # settlement owes a (negative) adjustment and both processes' appliers have work to split
    body = {'model': 'gpt-load', 'max_tokens': 200, 'temperature': 0,
            'messages': [{'role': 'user', 'content': 'Race probe %s: one short sentence about the sea.' % MARKER}]}
    started = time.time()
    status, payload, headers = http('POST', 'http://127.0.0.1:%d/v1/chat/completions' % port, body,
                                    {'Authorization': 'Bearer ' + key, 'X-Cache-Control': 'no-store', 'X-Request-ID': client_id},
                                    timeout=DELAY_MS / 1000 + 60)
    code = payload.get('error', {}).get('code') if isinstance(payload, dict) and 'error' in payload else None
    return {'port': port, 'client_request_id': client_id, 'status': status, 'error_code': code,
            'started': started, 'finished': time.time()}


def check(name, ok, detail):
    results['checks'][name] = {'pass': bool(ok), 'detail': detail}
    if not ok:
        results['problems'].append('%s: %s' % (name, detail))
    log(('PASS ' if ok else 'FAIL ') + name + ': ' + str(detail))


def main():
    log('STORES')
    compose('down', '--volumes', '--remove-orphans')
    up = compose('up', '-d', 'postgres', 'redis', 'redis-counter', 'wiremock')
    (EVIDENCE / 'compose-up.log').write_text(up.stdout + up.stderr)
    if up.returncode:
        raise RuntimeError('stores did not start')
    time.sleep(8)
    env = dict(os.environ, COUNTER_REDIS_PORT='6381', BUDGET_STORE_CHECKS='enforce', CACHE_STORE_CHECKS='enforce',
               JOURNAL='on', GATEWAY_EXTRA_ENV=V1_ENV, OTEL_ENABLED='false')
    g = subprocess.run(['./run-gateways.sh'], cwd=HERE, env=env, text=True, capture_output=True, timeout=900)
    (EVIDENCE / 'run-gateways.log').write_text(g.stdout + g.stderr)
    if g.returncode:
        raise RuntimeError('gateways did not start: ' + g.stdout[-800:] + g.stderr[-800:])
    results['gateway_build'] = [l for l in g.stdout.splitlines() if l.startswith('-- jar')]

    log('SETUP')
    s, _, _ = admin('POST', '/admin/registry/models', {
        'provider_name': 'openai', 'model_id': 'gpt-load', 'input_per1k': 0.0002, 'output_per1k': 0.0006,
        'context_window': 128000, 'capabilities': {'token_encoding': 'cl100k_base'}, 'enabled': True})
    if s not in (200, 201, 409):
        raise RuntimeError('model registration %s' % s)
    mapping = {'priority': 1, 'request': {'method': 'POST', 'urlPath': '/v1/chat/completions',
                                          'bodyPatterns': [{'contains': MARKER}]},
               'response': {'status': 200, 'headers': {'Content-Type': 'application/json'}, 'fixedDelayMilliseconds': DELAY_MS,
                            'jsonBody': {'id': 'chatcmpl-race', 'object': 'chat.completion', 'created': 1700000000,
                                         'model': 'gpt-load', 'choices': [{'index': 0, 'message': {'role': 'assistant',
                                         'content': 'The sea is wide.'}, 'finish_reason': 'stop'}],
                                         'usage': {'prompt_tokens': 25, 'completion_tokens': 50, 'total_tokens': 75}}}}
    s, _, _ = http('POST', 'http://127.0.0.1:8089/__admin/mappings', mapping)
    if s not in (200, 201):
        raise RuntimeError('wiremock mapping %s' % s)
    # a generous cap first: the warm request activates the tenant and tells us its estimate
    s, org, _ = admin('POST', '/admin/organizations', {'name': 'race-' + MARKER, 'max_budget': 1000})
    s2, key, _ = admin('POST', '/admin/organizations/%s/keys' % org['id'],
                       {'label': 'race', 'kind': 'service', 'rate_limit_rpm': 1000000, 'rate_limit_tpm': 1000000000})
    api_key, key_id = key['key'], key['id']
    results['org'], results['key_id'] = org['id'], key_id
    time.sleep(2)

    log('WARM')
    warm = None
    for n in range(20):
        warm = chat(8080, api_key, 'race-warm-%d-%s' % (n, MARKER))
        if warm['status'] == 200:
            break
        time.sleep(1)
    results['warm'] = warm
    if not warm or warm['status'] != 200:
        raise RuntimeError('the tenant never activated: %s' % warm)
    # Warm the OTHER process too (run 1 of 25 Sep: only :8080 had served, the cold :8081 lost every race by latency,
    # so nothing contested the budget across processes): each process serves a few requests before the race.
    results['warm_each'] = [chat(p, api_key, 'race-warm-%d-%d-%s' % (p, n, MARKER))['status'] for p in PORTS for n in range(3)]
    if any(st != 200 for st in results['warm_each']):
        raise RuntimeError('a process did not serve its warm requests: %s' % results['warm_each'])
    # the warm settlement's owed adjustment is applied after its transaction: wait until nothing is owed or held
    for _ in range(60):
        if psql("select count(*) from counter_reservation where apply_state in ('OWED','APPLYING')"
                " or state in ('PREPARED','UNKNOWN','ADMITTED')") == '0':
            break
        time.sleep(1)
    rows = psql("select r.counter_key || '|' || r.reserved_micros || '|' || r.rule_id from counter_reservation r join usage_events u"
                " on u.request_id = r.request_id where u.api_key_id = '%s' and r.state = 'SETTLED'" % key_id).splitlines()
    if not rows:
        raise RuntimeError('no manifest rows for the warm request')
    estimate = max(int(r.split('|')[1]) for r in rows)
    keys = sorted({r.split('|')[0] for r in rows})
    org_key = [k for k in keys if ':credential=' not in k]
    if len(org_key) != 1:
        raise RuntimeError('expected one organisation cost counter, got %s' % keys)
    org_key = org_key[0]
    c0 = int(counter_get(org_key))
    # Size the cap so exactly K more estimates fit: C0 + K*E + E/2 (never an exact multiple, so no boundary tie).
    cap_micros = c0 + K * estimate + estimate // 2
    results.update(estimate_micros=estimate, counter_after_warm=c0, cap_micros=cap_micros, cost_counters=keys)
    s, body, _ = admin('PUT', '/admin/organizations/%s/limits' % org['id'],
                       {'max_budget': '%d.%06d' % divmod(cap_micros, 1_000_000)})
    if s not in (200, 204):
        raise RuntimeError('cap update %s %s' % (s, body))
    time.sleep(3)   # the control-change reload reaches both processes

    log('RACE')
    samples, stop = [], threading.Event()

    def sampler():
        while not stop.is_set():
            v = counter_get(org_key)
            if v.lstrip('-').isdigit():
                samples.append((time.time(), int(v)))
            time.sleep(0.05)

    t = threading.Thread(target=sampler, daemon=True)
    t.start()
    barrier = threading.Barrier(N)

    import random
    jitter = random.Random(MARKER)
    delays = [jitter.uniform(0, JITTER_MS / 1000) for _ in range(N)]
    results['jitter_ms'] = JITTER_MS

    def fire(i):
        barrier.wait()
        time.sleep(delays[i])
        return chat(PORTS[i % 2], api_key, 'race-%d-%s' % (i, MARKER))

    with concurrent.futures.ThreadPoolExecutor(max_workers=N) as pool:
        outcomes = list(pool.map(fire, range(N)))
    stop.set()
    t.join(timeout=5)
    results['outcomes'] = outcomes
    admitted = [o for o in outcomes if o['status'] == 200]
    refused = [o for o in outcomes if o['status'] != 200]
    by_port = {p: sum(1 for o in admitted if o['port'] == p) for p in PORTS}
    results['admitted_by_port'] = by_port
    results['refusal_codes'] = sorted({'%s %s' % (o['status'], o['error_code']) for o in refused})
    peak = max((v for _, v in samples), default=None)
    results['counter_samples'] = len(samples)
    results['counter_peak'] = peak
    check('exactly_the_fitting_number_admitted', len(admitted) == K, '%d admitted, %d refused, expected %d; by port %s; refusals %s'
          % (len(admitted), len(refused), K, by_port, results['refusal_codes']))
    check('both_processes_admitted', all(by_port[p] > 0 for p in PORTS), by_port)
    check('counter_never_above_cap', peak is not None and peak <= cap_micros and len(samples) > 20,
          'peak %s <= cap %d over %d samples' % (peak, cap_micros, len(samples)))

    log('DRAIN')
    deadline = time.time() + 120
    while time.time() < deadline:
        pending = int(psql("select count(*) from counter_reservation where apply_state in ('OWED','APPLYING')"
                           " or state in ('PREPARED','UNKNOWN','ADMITTED')"))
        if pending == 0:
            break
        time.sleep(2)
    ledger = int(psql("select coalesce(sum(round(cost_usd * 1000000)), 0)::bigint from usage_events where api_key_id = '%s'" % key_id))
    admitted_cost = int(psql("select coalesce(sum(round(cost_usd * 1000000)), 0)::bigint from usage_events where api_key_id = '%s'"
                             " and client_request_id like 'race-%%' and client_request_id not like 'race-warm-%%'" % key_id))
    unfinished = psql("select state || '/' || coalesce(apply_state, '') || ' ' || count(*) from counter_reservation"
                      " where apply_state in ('OWED','APPLYING','PRESERVED') or state in ('PREPARED','UNKNOWN','ADMITTED')"
                      " group by state, apply_state")
    dup = int(psql("select count(*) from (select counter_reservation_id from usage_charges group by 1 having count(*) > 1) d"))
    applied_by = psql("select coalesce(r.apply_status, '-') || ' ' || count(*) from counter_reservation r join usage_events u"
                      " on u.request_id = r.request_id where u.api_key_id = '%s' and r.state = 'SETTLED' group by r.apply_status" % key_id)
    owed_applied = int(psql("select count(*) from counter_reservation r join usage_events u on u.request_id = r.request_id"
                            " where u.api_key_id = '%s' and r.state = 'SETTLED' and r.apply_state = 'APPLIED'"
                            " and r.apply_status in ('applied', 'duplicate')" % key_id))
    appliers = psql("select distinct split_part(coalesce(apply_owner, '-'), ':', 1) || ':' || split_part(coalesce(apply_owner, '-'), ':', 2)"
                    " from counter_reservation r join usage_events u on u.request_id = r.request_id where u.api_key_id = '%s'"
                    " and r.apply_owner is not null" % key_id).splitlines()
    results.update(owed_operations_applied=owed_applied, applier_owners=appliers)
    counters_after = {k: counter_get(k) for k in keys}
    results.update(ledger_micros=ledger, admitted_cost_micros=admitted_cost, unfinished=unfinished, duplicate_charges=dup,
                   apply_statuses=applied_by, counters_after=counters_after)
    check('admitted_cost_is_exact', admitted_cost == K * 35, '%d micros for %d admitted at 35 each' % (admitted_cost, K))
    check('owed_adjustments_applied', owed_applied >= len(keys) * K, '%d owed operations applied (at least %d caps x %d admitted);'
          ' owners %s' % (owed_applied, len(keys), K, appliers))
    check('nothing_unfinished', unfinished == '', unfinished or 'none')
    check('no_duplicate_charge', dup == 0, dup)
    for k, v in counters_after.items():
        check('counter_equals_ledger ' + k[-40:], v == str(ledger), '%s == ledger %d' % (v, ledger))
    (EVIDENCE / 'manifest-rows.txt').write_text(psql(
        "select r.counter_reservation_id || ',' || r.request_id || ',' || r.counter_key || ',' || r.state || ',' ||"
        " coalesce(r.apply_state,'') || ',' || coalesce(r.apply_status,'') || ',' || r.reserved_micros || ',' || r.instance_id"
        " from counter_reservation r join usage_events u on u.request_id = r.request_id where u.api_key_id = '%s'" % key_id))
    (EVIDENCE / 'ledger-rows.txt').write_text(psql(
        "select coalesce(client_request_id,'') || ',' || status || ',' || coalesce(error_type,'') || ',' || cost_usd"
        " from usage_events where api_key_id = '%s' order by created_at" % key_id))
    (EVIDENCE / 'counter-samples.json').write_text(json.dumps(samples))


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
        down = compose('down', '--volumes', '--remove-orphans')
        (EVIDENCE / 'compose-down.log').write_text(down.stdout + down.stderr)
        log('TERMINAL %s rc=%d %s' % ('PASS' if rc == 0 else 'FAIL', rc, '; '.join(results['problems'][:5]) or results.get('error', '')))
    sys.exit(rc)
