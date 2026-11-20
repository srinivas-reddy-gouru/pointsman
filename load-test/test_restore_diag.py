"""restore-diag.py (D-2, review 38): the expected population comes from the drill's scope, every mandatory capture and
read is required, and differences are located to an interval without a causal label. Synthetic captures in the
harness's diag/ layout; no containers."""
import contextlib
import importlib.util
import io
import json
import pathlib
import tempfile
import unittest

spec = importlib.util.spec_from_file_location('restore_diag', pathlib.Path(__file__).with_name('restore-diag.py'))
rd = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rd)

TAG = 'e4232ad0-7508-dc6b-72ab-a92e2b074233'
KEY = 'd50db702-2b20-4208-ae40-b68d26173b63'
ORG = '{%s}:limitrule:62708cc3:m24321' % TAG
CRED = '{%s}:limitrule:ec333b0e:credential=%s:m24321' % (TAG, KEY)
OTHER = '{%s}:limitrule:b31425b2:credential=06417b1f:m24321' % TAG
HELD = 'held-0001'
LABELS = ('backup-snapshot', 'window-drained', 'held-journaled', 'failure-point', 'failure-source-db')
COLS = {'usage_events': ['event_id', 'cost_usd', 'created_at', 'api_key_id'],
        'usage_charges': ['event_id', 'counter_reservation_id', 'counter_key', 'micros'],
        'counter_reservation': ['counter_reservation_id', 'request_id', 'counter_key', 'reserved_micros',
                                'settled_micros', 'state', 'apply_state', 'apply_status']}


class Run:
    """A consistent drill: 3 window requests of 35 micros on the active key, then a held request of 35."""

    def __init__(self, window=3, cost='0.000035', held_cost=35, held_left=None, adjustment='APPLIED'):
        self.window = ['w%d' % i for i in range(window)]
        self.cost = cost
        self.held_cost = held_cost
        w = sum(rd.micros(cost) for _ in self.window)
        self.adjustment = adjustment
        self.held_reserved = held_left if held_left is not None else held_cost
        on_counter = self.held_reserved if adjustment == 'DEFERRED' else held_cost
        self.counters = {
            'backup-snapshot': {ORG: 245, CRED: 175, OTHER: 70},
            'window-drained': {ORG: 245 + w, CRED: 175 + w, OTHER: 70},
            'held-journaled': {ORG: 245 + w + on_counter, CRED: 175 + w + on_counter, OTHER: 70},
            'failure-point': {ORG: 245 + w + on_counter, CRED: 175 + w + on_counter, OTHER: 70}}
        self.events = [{'event_id': e, 'cost_usd': cost, 'created_at': '2026-10-07 07:44:0%d.25+00' % i, 'api_key_id': KEY}
                       for i, e in enumerate(self.window)]
        self.events.append({'event_id': 'old', 'cost_usd': '0.000035', 'created_at': '2026-10-07 07:40:00+00',
                            'api_key_id': KEY})
        self.charges = [{'event_id': e, 'counter_reservation_id': '%s-%d' % (e, j), 'counter_key': k,
                         'micros': rd.micros(cost)} for e in self.window for j, k in enumerate((ORG, CRED))]
        self.reservations = [{'counter_reservation_id': '%s-%d' % (e, j), 'request_id': e, 'counter_key': k,
                              'reserved_micros': 36, 'settled_micros': rd.micros(cost), 'state': 'SETTLED',
                              'apply_state': 'APPLIED', 'apply_status': ''} for e in self.window for j, k in enumerate((ORG, CRED))]
        self.reservations += [{'counter_reservation_id': 'h-%d' % j, 'request_id': HELD, 'counter_key': k,
                               'reserved_micros': self.held_reserved, 'settled_micros': '', 'state': 'ADMITTED',
                               'apply_state': '', 'apply_status': ''} for j, k in enumerate((ORG, CRED))]
        self.held_entries = None          # override the held record's settlement counters
        self.marker = None                # optional counter-store reservation marker (amount per counter)
        self.table_rc = {}
        self.counter_rc = {}
        self.held_record = True
        self.skip = set()

    def write(self, ev):
        diag = ev / 'diag'
        diag.mkdir(parents=True)
        (diag / 'scope.json').write_text(json.dumps({
            'org_tag': TAG, 'active_key_id': KEY, 'held_event_id': HELD, 'held_cost_micros': self.held_cost,
            'backup_epoch': 1791358980.0, 'window_event_ids': self.window}))   # 07:43:00Z: after 'old', before the window
        for n, label in enumerate(LABELS, 1):
            if label in self.skip:
                continue
            d = diag / ('%02d-%s' % (n, label))
            d.mkdir()
            meta = ['label\t%s' % label, 'started\t1']
            if label in self.counters:
                rc = self.counter_rc.get(label, '0')
                meta.append('counter_store\tcaptured\t2\t%s' % rc if rc != 'down' else 'counter_store\tdown\t2')
                if rc != 'down':
                    extra = ''
                    if self.marker is not None and label in ('held-journaled', 'failure-point'):
                        extra = '{%s}:rsv:%s\thash\t-1\tk1|%s|a1|%s|k2|%s|a2|%s|n|2|state|held|\n' % (
                            TAG, HELD, ORG, self.marker[0], CRED, self.marker[1])
                    (d / 'counter-store.tsv').write_text(''.join('%s\tstring\t-1\t%d\n' % kv for kv in self.counters[label].items())
                                                         + extra)
            if label in ('backup-snapshot', 'window-drained', 'failure-source-db'):
                meta.append('postgres\tcaptured\t3')
                (d / 'db').mkdir()
                for t, rows in (('usage_events', self.events), ('usage_charges', self.charges),
                                ('counter_reservation', self.reservations)):
                    rc = self.table_rc.get((label, t), '0')
                    meta.append('table\t%s\t%s' % (t, rc))
                    (d / 'db' / ('%s.csv' % t)).write_text(','.join(COLS[t]) + '\n' + ''.join(
                        ','.join(str(r[c]) for c in COLS[t]) + '\n' for r in rows))
            else:
                meta.append('postgres\tdown\t3')
            if label in ('held-journaled', 'failure-point') and self.held_record:
                (d / 'journal' / 's01').mkdir(parents=True)
                (d / 'journal' / 's01' / ('%s.json' % HELD)).write_text(json.dumps({'eventId': HELD, 'costUsd': 0.000035,
                    'settlement': {'counters': self.held_entries if self.held_entries is not None else [
                        {'counterReservationId': 'h-%d' % j, 'counterKey': k, 'reservedMicros': self.held_reserved,
                         'legacyAdjustment': self.adjustment} for j, k in enumerate((ORG, CRED))]}}))
            (d / 'meta.tsv').write_text('\n'.join(meta) + '\n')


def run(r):
    with tempfile.TemporaryDirectory() as td:
        ev = pathlib.Path(td)
        r.write(ev)
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            rc = rd.main(['restore-diag.py', str(ev)])
        return rc, json.loads((ev / 'restore-diag.json').read_text())


class RestoreDiagTest(unittest.TestCase):
    def test_a_consistent_run_matches(self):
        rc, r = run(Run())
        self.assertEqual((rc, r['status']), (0, 'MATCH'), r)
        self.assertEqual(r['counters'][ORG]['observed_delta'], 140)
        self.assertEqual(r['counters'][OTHER]['expected_delta'], 0)

    def test_review38_an_uncharged_window_request_is_not_silently_dropped(self):
        x = Run(window=4)
        x.charges = [c for c in x.charges if c['event_id'] != 'w3']
        for k in (ORG, CRED):                                  # the counter moved only for the three charged requests
            for label in ('window-drained', 'held-journaled', 'failure-point'):
                x.counters[label][k] -= 35
        rc, r = run(x)
        self.assertEqual((rc, r['status']), (1, 'MISMATCH'))
        self.assertTrue(any('w3 charged None' in f for f in r['facts']), r['facts'])
        self.assertTrue(any('difference -35' in f for f in r['facts']), r['facts'])

    def test_review38_no_cost_counters_captured_is_incomplete(self):
        x = Run()
        for label in x.counters:
            x.counters[label] = {}
        rc, r = run(x)
        self.assertEqual((rc, r['status']), (2, 'INCOMPLETE'))

    def test_a_missing_expected_counter_is_incomplete(self):
        x = Run()
        del x.counters['failure-point'][CRED]
        rc, r = run(x)
        self.assertEqual(r['status'], 'INCOMPLETE')
        self.assertTrue(any(CRED in m for m in r['missing']))

    def test_a_failed_or_absent_table_read_is_incomplete(self):
        for rc_value in ('1', 'absent', 'read_failed'):
            x = Run()
            x.table_rc[('failure-source-db', 'usage_charges')] = rc_value
            self.assertEqual(run(x)[1]['status'], 'INCOMPLETE', rc_value)

    def test_a_down_or_failed_counter_store_is_incomplete(self):
        for rc_value in ('down', '1'):
            x = Run()
            x.counter_rc['window-drained'] = rc_value
            self.assertEqual(run(x)[1]['status'], 'INCOMPLETE', rc_value)

    def test_a_missing_capture_or_scope_is_incomplete(self):
        x = Run()
        x.skip = {'held-journaled'}
        self.assertEqual(run(x)[1]['status'], 'INCOMPLETE')
        with tempfile.TemporaryDirectory() as td:
            (pathlib.Path(td) / 'diag').mkdir()
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(rd.main(['x', td]), 2)

    def test_the_held_request_is_accounted_from_the_journal(self):
        rc, r = run(Run())
        held = next(q for q in r['requests'] if q['kind'] == 'held')
        self.assertFalse(held['in_source_usage_events'])
        self.assertEqual([x['state'] for x in held['reservations']], ['ADMITTED', 'ADMITTED'])
        x = Run()
        x.held_record = False
        self.assertEqual(run(x)[1]['status'], 'INCOMPLETE')

    def test_a_one_micro_deficit_is_located_to_its_interval_without_a_cause(self):
        x = Run()
        for k in (ORG, CRED):
            for label in ('window-drained', 'held-journaled', 'failure-point'):
                x.counters[label][k] -= 1
        rc, r = run(x)
        self.assertEqual((rc, r['status']), (1, 'MISMATCH'))
        self.assertTrue(any('backup-snapshot -> window-drained moved 104, expected 105' in f for f in r['facts']), r['facts'])
        self.assertFalse(any('idempoten' in f or 'duplicate' in f for f in r['facts']))

    def test_out_of_scope_requests_are_listed_and_named_only_when_they_charge_the_organisation(self):
        x = Run()
        x.events.append({'event_id': 'stranger', 'cost_usd': '0.000035', 'created_at': '2026-10-07 07:46:00+00',
                         'api_key_id': 'other-key'})
        rc, r = run(x)
        self.assertEqual(r['status'], 'MATCH')
        self.assertEqual([o['request_id'] for o in r['outside_scope']], ['stranger'])
        x.charges.append({'event_id': 'stranger', 'counter_reservation_id': 's', 'counter_key': ORG, 'micros': 35})
        rc, r = run(x)
        self.assertEqual(r['status'], 'MISMATCH')
        self.assertTrue(any('stranger' in f for f in r['facts']))


    def test_d2_a_deferred_held_settlement_leaves_its_reservation_and_reports_the_owed_difference(self):
        rc, r = run(Run(held_left=34, adjustment='DEFERRED'))
        self.assertEqual((rc, r['status']), (0, 'MATCH'), r.get('facts'))
        self.assertEqual(r['counters'][ORG]['observed_delta'], 139)
        self.assertTrue(any('+1 micros is preserved in the journal record, NOT applied' in x for x in r['info']), r['info'])

    def test_d2_a_deferred_counter_that_moved_by_the_actual_cost_is_a_mismatch(self):
        x = Run(held_left=34, adjustment='DEFERRED')
        for k in (ORG, CRED):
            for label in ('held-journaled', 'failure-point'):
                x.counters[label][k] += 1           # the counter shows 35 though the adjustment was never applied
        rc, r = run(x)
        self.assertEqual(r['status'], 'MISMATCH')

    def test_d2_an_inline_adjustment_expects_the_actual_cost(self):
        rc, r = run(Run(held_left=36, adjustment='APPLIED'))
        self.assertEqual((rc, r['status']), (0, 'MATCH'))
        self.assertEqual(r['counters'][ORG]['observed_delta'], 140)

    def test_a_held_record_without_a_settlement_for_a_scoped_counter_is_incomplete(self):
        x = Run()
        x.adjustment = 'DEFERRED'
        rc, r = run(x)
        self.assertEqual(r['status'], 'MATCH')     # control: a complete record
        with tempfile.TemporaryDirectory() as td:
            ev = pathlib.Path(td)
            x.write(ev)
            for f in ev.rglob('%s.json' % HELD):
                f.write_text(json.dumps({'eventId': HELD, 'costUsd': 0.000035, 'settlement': {'counters': []}}))
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(rd.main(['x', str(ev)]), 2)


    # ── review 42: one state policy; journal, database and counter-store evidence must agree ─────────────

    def _held(self, **kw):
        x = Run(held_left=34, adjustment='DEFERRED')
        for k_, v in kw.items():
            setattr(x, k_, v)
        return x

    def test_a_deferred_match_needs_agreeing_source_reservation_and_marker(self):
        x = self._held(marker=(34, 34))
        rc, r = run(x)
        self.assertEqual((rc, r['status']), (0, 'MATCH'), r.get('facts') or r.get('missing'))
        acc = r['counters'][ORG]['accounting']
        self.assertEqual((acc['post_backup_acknowledged_usage'], acc['held_reservation_on_counter'], acc['held_actual_usage'],
                          acc['observed_counter_increase'], acc['deferred_adjustment_not_applied']), (105, 34, 35, 139, 1))

    def test_contradicting_source_reservation_amount_is_a_mismatch(self):
        x = self._held()
        for row in x.reservations:
            if row['request_id'] == HELD:
                row['reserved_micros'] = 36
        rc, r = run(x)
        self.assertEqual(r['status'], 'MISMATCH')
        self.assertTrue(any('source reservation says 36' in f for f in r['facts']), r['facts'])

    def test_a_settled_source_reservation_contradicts_a_deferred_interval(self):
        x = self._held()
        for row in x.reservations:
            if row['request_id'] == HELD:
                row.update(state='SETTLED', settled_micros=35, apply_state='APPLIED')
        self.assertEqual(run(x)[1]['status'], 'MISMATCH')

    def test_a_contradicting_counter_store_marker_is_a_mismatch(self):
        self.assertEqual(run(self._held(marker=(35, 34)))[1]['status'], 'MISMATCH')

    def test_a_wrong_reservation_id_is_incomplete(self):
        x = self._held()
        x.held_entries = [{'counterReservationId': 'nope-%d' % j, 'counterKey': k, 'reservedMicros': 34,
                           'legacyAdjustment': 'DEFERRED'} for j, k in enumerate((ORG, CRED))]
        self.assertEqual(run(x)[1]['status'], 'INCOMPLETE')

    def test_unproven_adjustment_states_never_match(self):
        for state in ('UNKNOWN', 'FENCED', 'NOT_APPLIED', 'NONE', None):
            x = Run(held_left=34, adjustment=state)       # the counter shows the actual cost (35): still not a MATCH
            self.assertEqual(run(x)[1]['status'], 'INCOMPLETE', state)

    def test_duplicate_held_entries_are_incomplete(self):
        x = self._held()
        x.held_entries = [{'counterReservationId': 'h-0', 'counterKey': ORG, 'reservedMicros': 34, 'legacyAdjustment': 'DEFERRED'},
                          {'counterReservationId': 'h-0', 'counterKey': ORG, 'reservedMicros': 34, 'legacyAdjustment': 'DEFERRED'},
                          {'counterReservationId': 'h-1', 'counterKey': CRED, 'reservedMicros': 34, 'legacyAdjustment': 'DEFERRED'}]
        self.assertEqual(run(x)[1]['status'], 'INCOMPLETE')


if __name__ == '__main__':
    unittest.main()
