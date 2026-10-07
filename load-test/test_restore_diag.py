"""restore-diag.py: the D-2 reconciliation names the phase, the request and the broken equality - and passes a consistent
run. Synthetic captures in the harness's diag/ layout; no containers."""
import importlib.util
import io
import contextlib
import json
import pathlib
import tempfile
import unittest

spec = importlib.util.spec_from_file_location('restore_diag', pathlib.Path(__file__).with_name('restore-diag.py'))
rd = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rd)

TAG = 'e4232ad0-7508-dc6b-72ab-a92e2b074233'
ORG = '{%s}:limitrule:62708cc3:m24321' % TAG
KEY = '{%s}:limitrule:ec333b0e:credential=d50db702:m24321' % TAG


def write(ev, n, label, started, counters=None, db=None):
    d = ev / 'diag' / ('%02d-%s' % (n, label))
    d.mkdir(parents=True)
    (d / 'meta.tsv').write_text('label\t%s\nstarted\t%s\n' % (label, started))
    if counters is not None:
        (d / 'counter-store.tsv').write_text(''.join('%s\tstring\t-1\t%d\n' % kv for kv in counters.items())
                                             + '{%s}:rsv:x\thash\t-1\tstate|SETTLED|\n' % TAG)
    if db is not None:
        (d / 'db').mkdir()
        for table, rows in db.items():
            cols = list(rows[0]) if rows else ['event_id']
            (d / 'db' / ('%s.csv' % table)).write_text(','.join(cols) + '\n' + ''.join(','.join(str(r[c]) for c in cols) + '\n' for r in rows))


def run(costs, charges, org_after, reservations_state='SETTLED'):
    """costs: post-backup cost_usd strings; charges: their charge micros on both counters; org_after: counter at failure."""
    td = tempfile.TemporaryDirectory()
    ev = pathlib.Path(td.name)
    before = {ORG: 245, KEY: 175}
    write(ev, 1, 'backup-snapshot', 1000.0, before)
    write(ev, 2, 'window-drained', 1100.0, {ORG: 245 + sum(charges[:-1]), KEY: 175 + sum(charges[:-1])})
    write(ev, 3, 'failure-point', 1200.0, {ORG: org_after, KEY: 175 + (org_after - 245)})
    events = [{'event_id': 'e%d' % i, 'cost_usd': c, 'created_at': '1970-01-01 00:18:%02d.5+00' % (30 + i)} for i, c in enumerate(costs)]
    events.append({'event_id': 'old', 'cost_usd': '0.000035', 'created_at': '1970-01-01 00:10:00+00'})
    uc = [{'event_id': 'e%d' % i, 'counter_reservation_id': 'r%d%s' % (i, k[-6:]), 'counter_key': k, 'micros': m}
          for i, m in enumerate(charges) for k in (ORG, KEY)]
    cr = [{'counter_reservation_id': 'r%d%s' % (i, k[-6:]), 'request_id': 'e%d' % i, 'counter_key': k, 'reserved_micros': 36,
           'settled_micros': m, 'state': reservations_state if i == 0 else 'SETTLED', 'apply_state': 'APPLIED', 'apply_status': ''}
          for i, m in enumerate(charges) for k in (ORG, KEY)]
    write(ev, 4, 'failure-source-db', 1210.0, None, {'usage_events': events, 'usage_charges': uc, 'counter_reservation': cr})
    out = io.StringIO()
    with contextlib.redirect_stdout(out):
        rc = rd.main(['restore-diag.py', str(ev), TAG])
    report = json.loads((ev / 'restore-diag.json').read_text())
    td.cleanup()
    return rc, report


class RestoreDiagTest(unittest.TestCase):
    def test_a_consistent_run_passes(self):
        rc, r = run(['0.000035'] * 4, [35] * 4, 245 + 140)
        self.assertEqual(rc, 0)
        self.assertTrue(all(all(c['checks'].values()) for c in r['counters'].values()))

    def test_a_request_charged_below_its_cost_is_named(self):
        rc, r = run(['0.000035'] * 4, [35, 34, 35, 35], 245 + 139)
        c = r['counters'][ORG]
        self.assertEqual(rc, 1)
        self.assertTrue(c['checks']['counter_delta_equals_charges'])
        self.assertFalse(c['checks']['charges_equal_rounded_costs'])
        self.assertEqual([m['event_id'] for m in c['mismatched_requests']], ['e1'])

    def test_a_counter_that_lost_a_micro_its_charges_record_is_an_apply_failure(self):
        rc, r = run(['0.000035'] * 4, [35] * 4, 245 + 139)
        c = r['counters'][ORG]
        self.assertEqual(rc, 1)
        self.assertFalse(c['checks']['counter_delta_equals_charges'])
        self.assertTrue(c['checks']['charges_equal_rounded_costs'])
        self.assertEqual(c['mismatched_requests'], [])
        self.assertIn(('02-window-drained', 105), [tuple(d) for d in c['deltas']])

    def test_sum_of_rounded_costs_differs_from_rounded_sum(self):
        rc, r = run(['0.0000345', '0.0000345'], [35, 35], 245 + 70)
        c = r['counters'][ORG]
        self.assertEqual((c['rounded_costs_sum'], c['rounded_aggregate']), (70, 69))
        self.assertFalse(c['checks']['rounded_costs_equal_rounded_sum'])

    def test_outstanding_reservation_is_reported(self):
        rc, r = run(['0.000035'] * 2, [35, 35], 245 + 70, reservations_state='ADMITTED')
        self.assertFalse(r['counters'][ORG]['checks']['no_outstanding_reservations'])

    def test_missing_captures_refuse(self):
        with tempfile.TemporaryDirectory() as td:
            ev = pathlib.Path(td)
            write(ev, 1, 'backup-snapshot', 1.0, {ORG: 1})
            with contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(rd.main(['x', str(ev), TAG]), 2)


if __name__ == '__main__':
    unittest.main()
