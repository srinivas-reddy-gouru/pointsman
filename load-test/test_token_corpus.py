"""Pure tests of token-corpus.py: corpus determinism and frozen expectation, the boundary arithmetic, and the judge on
synthetic evidence with a faked WireMock journal (no network, no stack). Run: python3 -m unittest load-test/test_token_corpus.py"""
import base64, importlib.util, json, os, re, tempfile, unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location('tc', Path(__file__).with_name('token-corpus.py'))
tc = importlib.util.module_from_spec(spec); spec.loader.exec_module(tc)
FROZEN = tc._json(tc.FROZEN)


class CorpusTest(unittest.TestCase):
    def test_corpus_matches_frozen_expectation(self):
        self.assertEqual([], tc.verify_frozen())

    def test_corpus_is_deterministic(self):
        self.assertEqual([tc.canonical(c) for c in tc.corpus()], [tc.canonical(c) for c in tc.corpus()])

    def test_categories_present(self):
        ids = {c['id'] for c in tc.corpus()}
        for prefix in ('code-', 'json-', 'nonlatin-', 'history-60-turns', 'tool-call-history', 'near-window',
                       'history-over-window'):
            self.assertTrue(any(i.startswith(prefix) for i in ids), prefix)

    def test_history_has_sixty_turns_and_stays_under_the_message_guardrail(self):
        for c in tc.corpus():
            self.assertLessEqual(len(c['messages']) + 20, 200, c['id'])   # max-messages 200, boundary adds <= 20
        h = next(c for c in tc.corpus() if c['id'] == 'history-60-turns')
        self.assertEqual(60, sum(m['role'] == 'assistant' for m in h['messages']))

    def test_no_secret_shaped_text_reaches_the_secrets_guardrail(self):
        blob = b''.join(tc.canonical(c) for c in tc.corpus()).decode()
        # the secrets guardrail's detectors (guardrail/detect/SecretPatterns.java), enforce mode in the v1 profile
        for pattern in (r'\bsk-ant-[A-Za-z0-9_-]{20,}\b', r'\bsk-(proj-)?[A-Za-z0-9_-]{20,}\b', r'\b(AKIA|ASIA)[0-9A-Z]{16}\b',
                        r'\bAIza[0-9A-Za-z_-]{35}\b', r'\bgh[pousr]_[A-Za-z0-9]{36,}\b', r'\bxox[baprs]-[A-Za-z0-9-]{10,}\b',
                        r'\beyJ[A-Za-z0-9_-]{10,}\.eyJ', r'-----BEGIN (?:RSA |EC |OPENSSH |DSA |PGP )?PRIVATE KEY-----'):
            self.assertIsNone(re.search(pattern, blob), pattern)

    def test_each_case_is_measurable_or_declared_over(self):
        for cid, f in FROZEN['cases'].items():
            n = f['admission_tokens']
            if cid in tc.OVER:
                self.assertGreater(n, tc.LARGE_W + 100, cid)
                continue
            model, window = tc.measure_model(n)
            self.assertTrue(0 < window - n < tc.ASSUMED_OUTPUT, cid)   # the outbound cap is a measurement
            self.assertFalse(tc.SMALL_W - 64 <= n < tc.SMALL_W, cid)   # never ambiguous at the small window

    def test_units_are_five_and_six_tokens(self):
        self.assertEqual({'u5': 5, 'u6': 6}, FROZEN['units'])

    def test_formula_counts_framing_and_every_counted_field(self):
        case = {'messages': [{'role': 'user', 'content': 'x'},
                             {'role': 'assistant', 'content': None, 'tool_calls': [
                                 {'function': {'name': 'f', 'arguments': '{}'}}]},
                             {'role': 'tool', 'tool_call_id': 'c1', 'content': 'y'}]}
        strings = tc.counted_strings(case)
        counts = {i: 1 for i, s in enumerate(strings) if s is not None}
        self.assertEqual(3 + 3 * 3 + len(counts), tc.formula(case, counts))


class BoundaryTest(unittest.TestCase):
    def test_split_units_covers_every_gap_from_twenty(self):
        for d in range(20, 400):
            a, b = tc.split_units(d)
            self.assertEqual(d, 5 * a + 6 * b)

    def test_plan_from_the_frozen_base(self):
        c = FROZEN['cases'][tc.BASE]['admission_tokens']
        plan, split = tc.boundary_plan(c)
        by = {n: (p, e) for n, p, e in plan}
        self.assertEqual((tc.LARGE_W - c, 200), (by['b-at-window'][0]['max_tokens'], by['b-at-window'][1]))
        self.assertEqual(422, by['b-over-by-one'][1])
        self.assertEqual(tc.LARGE_W - c + 1, by['b-over-by-one'][0]['max_tokens'])
        units = FROZEN['units']
        x = c + sum(units['u5'] if m['content'] == 'a' else units['u6'] for m in by['x-capless-w-minus-1'][0]['extra'])
        self.assertEqual(tc.LARGE_W - 1, x)
        y = c + sum(units['u5'] if m['content'] == 'a' else units['u6'] for m in by['y-input-over-window'][0]['extra'])
        self.assertGreater(y, tc.LARGE_W)
        self.assertEqual((1, 200), (by['x-max1-fills-window'][0]['max_tokens'], by['x-max1-fills-window'][1]))
        self.assertEqual((2, 422), (by['x-max2-over-by-one'][0]['max_tokens'], by['x-max2-over-by-one'][1]))

    def test_no_x_family_without_room(self):
        plan, split = tc.boundary_plan(tc.LARGE_W - 5)
        self.assertIsNone(split)
        self.assertEqual(3, len(plan))


class JudgeTest(unittest.TestCase):
    """The judge on a synthetic, all-correct run, then with one defect at a time: each must FAIL its own check."""

    def build(self, mutate=None):
        ev = tempfile.mkdtemp()
        clients, usage, disp, journal = [], [], [], []
        frozen = FROZEN['cases']

        def served(phase, cid, case, model, messages, max_tokens=None, sent_cap=None, tools=None):
            gid = 'g-' + cid; did = 'd-' + cid
            clients.append([phase, cid, model, 1, 2, 200, 'none', gid, 'none', case,
                            'none' if max_tokens is None else max_tokens])
            usage.append({'client_request_id': cid, 'request_id': gid, 'status': '200', 'cost_usd': '0.000035',
                          'prompt_tokens': '25', 'completion_tokens': '50'})
            disp.append({'dispatch_id': did, 'request_id': gid, 'outcome': 'OBSERVED'})
            body = {'model': model, 'messages': messages, 'max_tokens': max_tokens if max_tokens else sent_cap}
            if tools:
                body['tools'] = tools
            journal.append({'request': {'headers': {'X-Pointsman-Dispatch-Id': did}, 'loggedDate': 1,
                                        'bodyAsBase64': base64.b64encode(json.dumps(body).encode()).decode()}})

        def refused(phase, cid, case, status, code, missing='none', max_tokens=None):
            clients.append([phase, cid, 'gpt-load', 1, 2, status, code, 'g-' + cid, missing, case,
                            'none' if max_tokens is None else max_tokens])
            usage.append({'client_request_id': cid, 'request_id': 'g-' + cid, 'status': str(status),
                          'cost_usd': '0', 'prompt_tokens': '0', 'completion_tokens': '0'})

        served('warm', 'tc-warm-1', 'warm', tc.SMALL_MODEL, [{'role': 'user', 'content': 'warm 1'}], 16)
        for case in tc.corpus():
            cid = case['id']
            if cid in tc.OVER:
                refused('over', 'tc-' + cid, cid, 400, 'no_capable_model_allowed', 'context_window')
                continue
            model, window = tc.measure_model(frozen[cid]['admission_tokens'])
            n = frozen[cid]['admission_tokens'] + (40 if case.get('tools') else 0)
            msgs = [dict(m, content='' if m.get('content') is None else m['content']) for m in case['messages']]
            served('measure', 'tc-' + cid, cid, model, msgs, sent_cap=window - n, tools=case.get('tools'))
        c = frozen[tc.BASE]['admission_tokens']
        plan, split = tc.boundary_plan(c)
        for name, p, e in plan:
            if e == 200:
                cap = p.get('max_tokens') or (tc.LARGE_W - (c + 5 * split[0] + 6 * split[1]))
                served('boundary', 'tc-' + name, name, tc.LARGE_MODEL, [], p.get('max_tokens'), sent_cap=cap)
            else:
                refused('boundary', 'tc-' + name, name, e,
                        'no_capable_model_allowed' if e == 400 else 'context_length_exceeded',
                        'context_window' if e == 400 else 'none', p.get('max_tokens'))
        with open(os.path.join(ev, 'boundary-plan.json'), 'w') as f:
            json.dump({'c_base': c, 'split': split, 'plan': [[n, {k: v for k, v in p.items() if k != 'extra'}, e]
                                                             for n, p, e in plan]}, f)
        state = {'clients': clients, 'usage': usage, 'disp': disp, 'journal': journal}
        if mutate:
            mutate(state)
        with open(os.path.join(ev, 'clients.csv'), 'w') as f:
            for r in state['clients']:
                f.write(','.join(str(x) for x in r) + '\n')
        for name, rows, cols in (('usage-events.csv', state['usage'], ['client_request_id', 'request_id', 'status', 'cost_usd',
                                                                       'prompt_tokens', 'completion_tokens']),
                                 ('provider-dispatches.csv', state['disp'], ['dispatch_id', 'request_id', 'outcome'])):
            with open(os.path.join(ev, name), 'w') as f:
                f.write(','.join(cols) + '\n')
                for r in rows:
                    f.write(','.join(r[c] for c in cols) + '\n')
        payload = json.dumps({'requests': state['journal']}).encode()
        tc.http = lambda method, url, body=None, headers=None, timeout=60: (200, payload, {})
        return tc.judge('http://wiremock', ev)

    @staticmethod
    def kinds(lines):
        return {l.split('\t')[1]: l.split('\t')[0] for l in lines}

    def test_all_correct_run_passes(self):
        lines = self.build()
        fails = [l for l in lines if l.startswith('FAIL') or l.startswith('NOT_RUN')]
        self.assertEqual([], fails)
        self.assertGreater(sum(l.startswith('PASS') for l in lines), 100)

    def test_a_count_off_by_one_fails(self):
        def m(s):
            body = json.loads(base64.b64decode(s['journal'][2]['request']['bodyAsBase64']))
            body['max_tokens'] -= 1
            s['journal'][2]['request']['bodyAsBase64'] = base64.b64encode(json.dumps(body).encode()).decode()
        k = self.kinds(self.build(m))
        self.assertEqual('FAIL', k['case.%s.admission_count_equals_jtokkit_formula' % tc.corpus()[1]['id']])

    def test_mangled_unicode_fails(self):
        def m(s):
            for j in s['journal']:
                body = json.loads(base64.b64decode(j['request']['bodyAsBase64']))
                for msg in body['messages']:
                    if isinstance(msg.get('content'), str) and '́' in msg['content']:
                        msg['content'] = msg['content'].replace('é', 'é')   # NFC-normalised on the way
                j['request']['bodyAsBase64'] = base64.b64encode(json.dumps(body).encode()).decode()
        k = self.kinds(self.build(m))
        self.assertEqual('FAIL', k['case.nonlatin-combining.text_reached_provider_byte_identical'])

    def test_a_refused_request_that_reached_the_provider_fails(self):
        def m(s):
            s['disp'].append({'dispatch_id': 'd-leak', 'request_id': 'g-tc-b-over-by-one', 'outcome': 'ERROR_RESPONSE'})
            s['journal'].append({'request': {'headers': {'X-Pointsman-Dispatch-Id': 'd-leak'},
                                             'bodyAsBase64': base64.b64encode(b'{}').decode()}})
        k = self.kinds(self.build(m))
        self.assertEqual('FAIL', k['boundary.b-over-by-one.reached_no_provider'])
        self.assertEqual('FAIL', k['accounting.provider_requests_equal_200s'])

    def test_a_500_instead_of_the_documented_422_fails(self):
        def m(s):
            for r in s['clients']:
                if r[1] == 'tc-b-over-by-one':
                    r[5], r[6] = 500, 'internal_error'
        k = self.kinds(self.build(m))
        self.assertEqual('FAIL', k['boundary.b-over-by-one.status'])
        self.assertEqual('FAIL', k['traffic.no_5xx_or_transport_failure'])

    def test_a_charge_for_a_refusal_fails(self):
        def m(s):
            for u in s['usage']:
                if u['client_request_id'] == 'tc-y-input-over-window':
                    u['cost_usd'] = '0.000005'
        k = self.kinds(self.build(m))
        self.assertEqual('FAIL', k['boundary.y-input-over-window.no_charge'])


if __name__ == '__main__':
    unittest.main()
