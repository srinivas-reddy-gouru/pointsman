#!/usr/bin/env python3
"""restore-diag.py EVIDENCE_DIR [ORG_TAG] - independent reconciliation of a backup/restore run's RESTORE_DIAG captures.

D-2 (7 October 2026): the restore drill saw organisation A's cost counter rise 139 micros after the backup while the
ledger and journal said 140. The harness kept counter values only at the backup snapshot and the failure point, so
neither the request nor the path could be named. This tool reads diag/<nn>-<label>/ (run-backup-restore.sh with
RESTORE_DIAG=true) and, for every cost counter of the organisation, reports - with exact decimals, never floats:

  * the counter-store value at each boundary and its delta between consecutive boundaries (which phase moved it);
  * per post-backup request: the HALF_UP micros of its ledger cost (the production rule, LimitRuleEngine.toMicros and
    SettlementReservation.micros), its usage_charges micros on that counter, and its counter_reservation rows
    (reserved, settled, state, apply_state) - so a request whose charge differs from its cost is named;
  * the sum of per-row rounded costs AND the rounded aggregate sum (the harness's oracle uses the latter);
  * reservations not yet SETTLED at the capture (outstanding work, a timing explanation).

It classifies, per counter, which equalities hold - counter delta = sum of charges (product/apply), sum of charges =
sum of rounded costs (settlement), sum of rounded costs = rounded sum (oracle rounding) - and never applies a tolerance.
Output: restore-diag.json beside the captures, and a table on stdout. Exit 0 when every equality holds, 1 otherwise,
2 when the captures needed are missing."""
import csv
import json
import pathlib
import re
import sys
from datetime import datetime
from decimal import ROUND_HALF_UP, Decimal

MICRO = Decimal('1000000')


def micros(cost):
    return int((Decimal(cost) * MICRO).quantize(Decimal(1), rounding=ROUND_HALF_UP))


def ts(text):
    t = text.strip().replace(' ', 'T')
    if t.endswith('+00'):
        t += ':00'
    m = re.fullmatch(r'(.*?T\d\d:\d\d:\d\d)(?:\.(\d+))?(.*)', t)
    if m:   # PostgreSQL drops trailing zeros of the fraction; older Pythons need exactly six digits
        t = m.group(1) + ('.' + (m.group(2) + '000000')[:6] if m.group(2) else '') + m.group(3)
    return datetime.fromisoformat(t).timestamp()


def boundaries(ev):
    out = []
    for d in sorted((ev / 'diag').glob('[0-9][0-9]-*')):
        meta = {}
        for line in (d / 'meta.tsv').read_text().splitlines():
            k, _, v = line.partition('\t')
            meta.setdefault(k, []).append(v)
        counters = {}
        if (d / 'counter-store.tsv').exists():
            for line in (d / 'counter-store.tsv').read_text().splitlines():
                parts = line.split('\t')
                if len(parts) == 4:
                    counters[parts[0]] = (parts[1], parts[3])
        db = {}
        if (d / 'db').is_dir():
            for f in (d / 'db').glob('*.csv'):
                with f.open(newline='') as fh:
                    db[f.stem] = list(csv.DictReader(fh))
        out.append({'name': d.name, 'started': float(meta['started'][0]), 'counters': counters, 'db': db})
    return out


def cost_counters(counters, tag):
    prefix = '{' + tag + '}:limitrule:'
    return {k: int(v) for k, (t, v) in counters.items()
            if t == 'string' and k.startswith(prefix) and ':applied:' not in k}


def main(argv):
    if len(argv) < 2:
        print(__doc__, file=sys.stderr)
        return 2
    ev = pathlib.Path(argv[1])
    bs = boundaries(ev)
    names = [b['name'] for b in bs]
    backup = next((b for b in bs if b['name'].endswith('backup-snapshot')), None)
    failure = next((b for b in bs if b['name'].endswith('failure-point')), None)
    source = next((b for b in bs if b['name'].endswith('failure-source-db')), None)
    if not (backup and failure and source and source['db'].get('usage_events') is not None):
        print('missing captures: need backup-snapshot, failure-point and failure-source-db with usage_events; have %s' % names,
              file=sys.stderr)
        return 2
    tag = argv[2] if len(argv) > 2 else None
    if tag is None:
        tags = {k[1:k.index('}')] for k in failure['counters'] if k.startswith('{')}
        moved = [t for t in tags if cost_counters(failure['counters'], t) != cost_counters(backup['counters'], t)]
        if len(moved) != 1:
            print('name the organisation tag; counters moved for %s' % sorted(moved), file=sys.stderr)
            return 2
        tag = moved[0]
    backup_at = backup['started']
    db = source['db']
    events = [e for e in db['usage_events'] if ts(e['created_at']) > backup_at]
    event_ids = {e['event_id'] for e in events}
    charges = [c for c in db.get('usage_charges', []) if c['event_id'] in event_ids]
    reservations = [r for r in db.get('counter_reservation', []) if r['request_id'] in event_ids]
    report = {'tag': tag, 'boundaries': names, 'backup_started': backup_at, 'post_backup_events': len(events), 'counters': {}}
    ok = True
    for key in sorted(cost_counters(failure['counters'], tag)):
        series = [(b['name'], cost_counters(b['counters'], tag).get(key)) for b in bs if b['counters']]
        deltas = [(series[i][0], series[i][1] - series[i - 1][1]) for i in range(1, len(series))
                  if series[i][1] is not None and series[i - 1][1] is not None]
        delta = cost_counters(failure['counters'], tag)[key] - cost_counters(backup['counters'], tag).get(key, 0)
        mine = [c for c in charges if c['counter_key'] == key]
        charged_ids = {c['event_id'] for c in mine}
        rows = [e for e in events if e['event_id'] in charged_ids]
        per_row = sum(micros(e['cost_usd']) for e in rows)
        rounded_sum = micros(sum((Decimal(e['cost_usd']) for e in rows), Decimal(0)))
        charge_sum = sum(int(c['micros']) for c in mine)
        res = [r for r in reservations if r['counter_key'] == key]
        outstanding = [r for r in res if r['state'] != 'SETTLED']
        per_request = []
        for e in rows:
            c = [x for x in mine if x['event_id'] == e['event_id']]
            r = [x for x in res if x['request_id'] == e['event_id']]
            per_request.append({'event_id': e['event_id'], 'cost_usd': e['cost_usd'], 'cost_micros': micros(e['cost_usd']),
                                'charges': [int(x['micros']) for x in c],
                                'reservations': [{k: x[k] for k in ('reserved_micros', 'settled_micros', 'state', 'apply_state',
                                                                    'apply_status')} for x in r]})
        mismatched = [p for p in per_request if p['charges'] != [p['cost_micros']]]
        checks = {'counter_delta_equals_charges': delta == charge_sum,
                  'charges_equal_rounded_costs': charge_sum == per_row,
                  'rounded_costs_equal_rounded_sum': per_row == rounded_sum,
                  'no_outstanding_reservations': not outstanding,
                  'every_request_charged_its_cost_once': not mismatched}
        ok = ok and all(checks.values())
        report['counters'][key] = {'series': series, 'deltas': deltas, 'counter_delta': delta, 'charges_sum': charge_sum,
                                   'rounded_costs_sum': per_row, 'rounded_aggregate': rounded_sum,
                                   'outstanding': outstanding, 'mismatched_requests': mismatched,
                                   'per_request': per_request, 'checks': checks}
        print('%s\n  delta %d  charges %d  rounded-costs %d  rounded-sum %d  outstanding %d  mismatched %d' % (
            key, delta, charge_sum, per_row, rounded_sum, len(outstanding), len(mismatched)))
        for n, dv in deltas:
            print('    -> %-28s %+d' % (n, dv))
        for name, v in checks.items():
            print('    %s %s' % ('PASS' if v else 'FAIL', name))
    (ev / 'restore-diag.json').write_text(json.dumps(report, indent=1, sort_keys=True, default=str))
    return 0 if ok else 1


if __name__ == '__main__':
    raise SystemExit(main(sys.argv))
