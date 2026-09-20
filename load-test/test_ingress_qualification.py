"""Offline fault fixtures; these tests never start a gateway or generate network traffic."""
import asyncio
import csv
import importlib.util
import json
import ssl
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch


def module(name):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(name + '.py'))
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


generator = module('ingress-generator')
verdict = module('ingress-verdict')


class TrafficVerdictTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.profile = dict(plan=[['warmup', 1, 1], ['measured', 1, 1], ['overload', 1, 1], ['recovery', 1, 1]],
                            shares={'syn': 100}, p99_ms=5000, slow_p99_ms=10000, max_lag_p99_ms=250)
        self.summary = dict(offered_by_phase={p: 1 for p, _, _ in self.profile['plan']},
                            generator_errors={}, generator_saturation=0, outcome_classes={'gateway': 4})
        self.rows, self.phases = [], []
        for phase, _, _ in self.profile['plan']:
            row = dict(client_request_id=phase, cohort='syn',
                       phase='MEASURED' if phase == 'measured' else 'WARMUP',
                       replica='A', started_at_ms='1', latency_ms='10', http_status='200',
                       error_code='(none)', id_echoed='yes', cache_header='MISS', stream_chunks='0',
                       stream_done='no', cancelled='no', prompt_chars='10')
            self.rows.append(row)
            self.phases.append({**{k: row[k] for k in ('client_request_id', 'cohort', 'replica', 'started_at_ms',
                                                     'latency_ms', 'http_status', 'error_code')},
                                'phase': phase, 'outcome_class': 'gateway', 'lag_ms': '0'})

    def judge(self):
        for name, obj in [('ingress-profile.json', self.profile), ('ingress-summary.json', self.summary)]:
            (self.root / name).write_text(json.dumps(obj))
        for name, rows in [('client-outcomes.csv', self.rows), ('ingress-phases.csv', self.phases)]:
            with (self.root / name).open('w') as f:
                writer = csv.DictWriter(f, fieldnames=rows[0].keys())
                writer.writeheader(); writer.writerows(rows)
        return verdict.judge(self.root)['verdict']

    def test_complete_population_passes(self):
        self.assertEqual('PASS', self.judge())

    def test_missing_overload_and_recovery_cannot_reconcile_as_a_pass(self):
        self.rows = self.rows[:2]
        self.assertEqual('FAIL', self.judge())

    def test_all_refusals_fail_even_with_complete_accounting(self):
        for a, b in zip(self.rows, self.phases):
            a['http_status'] = b['http_status'] = '503'
            a['error_code'] = b['error_code'] = 'overloaded'
            b['outcome_class'] = 'refused'
        self.summary['outcome_classes'] = {'refused': 4}
        self.assertEqual('FAIL', self.judge())

    def test_network_failure_is_not_a_successful_qualification(self):
        self.phases[1]['outcome_class'] = 'network'
        self.summary['outcome_classes'] = {'gateway': 3, 'network': 1}
        self.assertEqual('FAIL', self.judge())

    def test_unfinished_scheduled_request_fails(self):
        self.summary['offered_by_phase']['measured'] += 1
        self.assertEqual('FAIL', self.judge())

    def test_under_offered_profile_fails_despite_complete_accounting(self):
        self.profile['plan'][1][1] = 200
        self.assertEqual('FAIL', self.judge())

    def test_a_nominal_hit_cohort_must_really_hit(self):
        self.profile['shares'] = {'hit': 100}
        for a, b in zip(self.rows, self.phases):
            a['cohort'] = b['cohort'] = 'hit'
        self.assertEqual('FAIL', self.judge())

    def test_real_cache_hit_header_values_pass(self):
        self.profile['shares'] = {'hit': 100}
        for a, b in zip(self.rows, self.phases):
            a['cohort'] = b['cohort'] = 'hit'
            a['cache_header'] = 'HIT-L1'
        self.assertEqual('PASS', self.judge())
        for row in self.rows:
            row['cache_header'] = 'HIT-L2'
        self.assertEqual('PASS', self.judge())

    def test_missing_identity_echo_fails(self):
        self.rows[1]['id_echoed'] = 'no'
        self.assertEqual('FAIL', self.judge())

    def test_incomplete_stream_fails(self):
        self.profile['shares'] = {'sse': 100}
        for a, b in zip(self.rows, self.phases):
            a['cohort'] = b['cohort'] = 'sse'
            a['stream_chunks'] = '1'
        self.assertEqual('FAIL', self.judge())

    def test_missing_cohort_fails(self):
        self.profile['shares'] = {'syn': 50, 'sse': 50}
        self.assertEqual('FAIL', self.judge())

    def test_slow_recovery_fails(self):
        self.rows[-1]['latency_ms'] = self.phases[-1]['latency_ms'] = '6000'
        self.assertEqual('FAIL', self.judge())

    def test_scheduler_lag_fails(self):
        self.phases[1]['lag_ms'] = '300'
        self.assertEqual('FAIL', self.judge())

    def test_missing_files_fail(self):
        self.assertEqual('FAIL', verdict.judge(self.root)['verdict'])


class RequestBoundaryTest(unittest.IsolatedAsyncioTestCase):
    async def test_connection_failure_retains_exception_before_any_request(self):
        ep = SimpleNamespace(letter='A', acquire=AsyncMock(side_effect=ConnectionRefusedError(61, 'refused')))
        cfg = SimpleNamespace(timeout=1, large_words=1, run_id='test')
        row, kind = await generator.one_request(ep, 'syn', 1, 'measured', 'id', 'key', 'model', cfg, 0)
        self.assertEqual('network', kind)
        self.assertEqual('connect_failed', row.error)
        self.assertEqual('connect', row.diagnostic['stage'])
        self.assertEqual('ConnectionRefusedError', row.diagnostic['exception_type'])
        self.assertEqual(61, row.diagnostic['errno'])

    async def test_sse_refusal_code_is_preserved(self):
        body = b'event: error\ndata: {"error":{"code":"budget_recovering"}}\n\ndata: [DONE]\n\n'
        self.assertEqual('budget_recovering', generator._error_code(body, 'text/event-stream;charset=UTF-8'))
        self.assertEqual('(none)', generator._error_code(b'', 'text/event-stream'))
        self.assertEqual('(none)', generator._error_code(b'data: not-json\n\n', 'text/event-stream'))
        self.assertEqual('budget_recovering', generator._error_code(b'{"error":{"code":"budget_recovering"}}'))

    async def test_chunked_json_without_newline_is_retained(self):
        reader = asyncio.StreamReader()
        reader.feed_data(b'2\r\n{}\r\n0\r\nX-Trailer: yes\r\n\r\n')
        reader.feed_eof()
        self.assertEqual(b'{}', await generator._drain_chunked(reader))
        self.assertEqual(b'', await reader.read())

    async def test_truncated_fixed_body_is_not_a_completed_stream(self):
        reader = asyncio.StreamReader()
        reader.feed_data(b'abc'); reader.feed_eof()
        with self.assertRaises(asyncio.IncompleteReadError):
            _ = [line async for line in generator.stream_lines(reader, False, 10)]

    async def test_stalled_request_has_an_outcome_and_deadline(self):
        cfg = SimpleNamespace(timeout=.01, large_words=1, run_id='test')
        async def stalled(*args):
            await asyncio.Event().wait()
        with patch.object(generator, '_one_request', stalled):
            row, kind = await generator.one_request(SimpleNamespace(letter='A'), 'sse', 1,
                                                      'measured', 'id', 'key', 'model', cfg, 0)
        self.assertEqual('network', kind)
        self.assertEqual('request_timeout', row.error)
        self.assertEqual('id', row.cid)

    async def test_timed_out_connect_returns_pool_capacity(self):
        ep = generator.Endpoint('https://example.invalid:8443', 'A', 1)
        async def stalled(*args, **kwargs):
            await asyncio.Event().wait()
        with patch.object(asyncio, 'open_connection', stalled):
            with self.assertRaises(asyncio.TimeoutError):
                await asyncio.wait_for(ep.acquire(), .01)
        self.assertEqual(0, ep.open_count)

    async def test_saturation_keeps_the_offered_identity(self):
        ep = SimpleNamespace(letter='A', acquire=AsyncMock(return_value=None))
        cfg = SimpleNamespace(timeout=1, large_words=1, run_id='test')
        row, kind = await generator.one_request(ep, 'syn', 1, 'measured', 'id', 'key', 'model', cfg, 0)
        self.assertEqual('saturated', kind)
        self.assertEqual('id', row.cid)


class ConnectionStageTest(unittest.IsolatedAsyncioTestCase):
    def writer(self, **kwargs):
        return SimpleNamespace(start_tls=AsyncMock(**kwargs), close=Mock(), is_closing=lambda: False,
                               get_extra_info=lambda k: ('127.0.0.1', 12345) if k == 'sockname'
                               else ('192.0.2.1', 8443))

    async def test_tcp_failure_is_attributed_without_losing_pool_capacity(self):
        ep = generator.Endpoint('https://example.invalid:8443', 'A', 1)
        with patch.object(asyncio, 'open_connection', AsyncMock(side_effect=ConnectionRefusedError(111, 'refused'))):
            with self.assertRaises(Exception) as ctx:
                await ep.acquire()
        self.assertEqual('tcp', getattr(ctx.exception, 'phase', None))
        self.assertEqual(0, ep.open_count)

    async def test_tls_failure_retains_socket_endpoint_and_closes_partial_connection(self):
        ep = generator.Endpoint('https://example.invalid:8443', 'A', 1)
        writer = self.writer(side_effect=ssl.SSLError('handshake failed'))
        with patch.object(asyncio, 'open_connection', AsyncMock(return_value=(object(), writer))):
            with self.assertRaises(Exception) as ctx:
                await ep.acquire()
        self.assertEqual('tls', getattr(ctx.exception, 'phase', None))
        self.assertEqual(('127.0.0.1', 12345), ctx.exception.local_address)
        writer.close.assert_called_once()
        self.assertEqual(0, ep.open_count)

    async def test_successful_tls_connection_is_reused_without_another_handshake(self):
        ep = generator.Endpoint('https://example.invalid:8443', 'A', 1)
        reader, writer = object(), self.writer()
        opened = AsyncMock(return_value=(reader, writer))
        with patch.object(asyncio, 'open_connection', opened):
            self.assertEqual((reader, writer), await ep.acquire())
            ep.release(reader, writer, True)
            self.assertEqual((reader, writer), await ep.acquire())
        writer.start_tls.assert_awaited_once_with(ep.ctx, server_hostname=ep.host)
        opened.assert_awaited_once_with(ep.host, ep.port)
        self.assertEqual(1, ep.handshakes)
        self.assertEqual(1, ep.open_count)

    async def test_missing_tls_transport_cannot_be_returned_as_a_connection(self):
        ep = generator.Endpoint('https://example.invalid:8443', 'A', 1)
        writer = self.writer()
        writer.get_extra_info = lambda k: None if k == 'ssl_object' else ('127.0.0.1', 12345)
        with patch.object(asyncio, 'open_connection', AsyncMock(return_value=(object(), writer))):
            with self.assertRaises(Exception) as ctx:
                await ep.acquire()
        self.assertEqual('tls', getattr(ctx.exception, 'phase', None))
        writer.close.assert_called_once()
        self.assertEqual(0, ep.open_count)

    async def test_connection_deadline_also_bounds_tls(self):
        ep = generator.Endpoint('https://example.invalid:8443', 'A', 1)
        ep.connect_timeout = .01
        async def stalled(*args, **kwargs):
            await asyncio.Event().wait()
        writer = self.writer(side_effect=stalled)
        with patch.object(asyncio, 'open_connection', AsyncMock(return_value=(object(), writer))):
            with self.assertRaises(Exception) as ctx:
                await ep.acquire()
        self.assertEqual('tls', getattr(ctx.exception, 'phase', None))
        self.assertIsInstance(ctx.exception.original, TimeoutError)
        writer.close.assert_called_once()
        self.assertEqual(0, ep.open_count)

    async def test_cancellation_during_tls_closes_the_partial_connection(self):
        ep = generator.Endpoint('https://example.invalid:8443', 'A', 1)
        entered = asyncio.Event()
        async def stalled(*args, **kwargs):
            entered.set()
            await asyncio.Event().wait()
        writer = self.writer(side_effect=stalled)
        with patch.object(asyncio, 'open_connection', AsyncMock(return_value=(object(), writer))):
            task = asyncio.create_task(ep.acquire())
            try:
                await asyncio.wait_for(entered.wait(), .5)
                task.cancel()
                with self.assertRaises(asyncio.CancelledError):
                    await task
            finally:
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)
        writer.close.assert_called_once()
        self.assertEqual(0, ep.open_count)


if __name__ == '__main__':
    unittest.main()
