#!/usr/bin/env python3
"""restore-diag.py EVIDENCE_DIR - independent reconciliation of a backup/restore run's RESTORE_DIAG captures (D-2).

The 7 October restore drill saw organisation A's cost counters rise 139 micros after the backup while the ledger and
journal said 140. This tool explains such a result from FACTS, without deciding its cause.

Expected population (review 38): the drill's own known facts, written by run-backup-restore.sh into diag/scope.json -
the organisation tag, the active key, the acknowledged window requests, the held request and its journalled cost. It is
never inferred from the charges or counters found, so a missing charge or a missing counter cannot shrink what is checked.

Expected per counter of the organisation (from the backup capture):
  * the organisation cap ("{tag}:limitrule:<rule>:<bucket>", no credential) and the active key's cap
    ("...:credential=<active key>:...") rise by exactly sum(HALF_UP micros of each window request's cost_usd) + what the
    held request left on THAT counter per its journal record: its reservation when the adjustment was DEFERRED
    (transaction-first; the owed difference is reported as info), its actual cost otherwise (D-2, 8 Oct 2026);
  * every other cost counter of the organisation is unchanged.
Production rounding: LimitRuleEngine.toMicros / SettlementReservation.micros, HALF_UP to the micro, per request.

Mandatory evidence (absent or failed -> INCOMPLETE, exit 2): captures backup-snapshot, window-drained, held-journaled,
failure-point and failure-source-db; the counter store read successfully (exit 0) at the first four; PostgreSQL read
successfully at backup-snapshot, window-drained and failure-source-db with counter_reservation, usage_charges and
usage_events present and read with exit 0; the held request's record in the failure-point journal; both expected counters
present at backup and failure; every window request present in the source usage_events.

Reported, never labelled with a cause: each expected counter's value at every boundary, the observed and expected delta
per interval, per request its cost, its usage_charges per counter and its reservation rows, the held request's
reservation state in the source DB (its settlement is in the journal, not the table, at the failure point), and any
post-backup request outside the scope with what it charged. A counter that differs from its expectation is a MISMATCH
(exit 1) located to an interval; it may reflect an open capture window, an outstanding adjustment or a defect - this
tool says which numbers differ and where, not why. Output: restore-diag.json beside the captures."""
import csv
import json
import pathlib
import re
import sys
from datetime import datetime
from decimal import ROUND_HALF_UP, Decimal

MICRO = Decimal('1000000')
BOUNDARIES = ('backup-snapshot', 'window-drained', 'held-journaled', 'failure-point', 'failure-source-db')
COUNTER_AT = ('backup-snapshot', 'window-drained', 'held-journaled', 'failure-point')
DB_AT = ('backup-snapshot', 'window-drained', 'failure-source-db')
TABLES = ('counter_reservation', 'usage_charges', 'usage_events')


def micros(cost):
    return int((Decimal(str(cost)) * MICRO).quantize(Decimal(1), rounding=ROUND_HALF_UP))


def ts(text):
    t = text.strip().replace(' ', 'T')
    if t.endswith('+00'):
        t += ':00'
    m = re.fullmatch(r'(.*?T\d\d:\d\d:\d\d)(?:\.(\d+))?(.*)', t)
    if m:   # PostgreSQL drops trailing zeros of the fraction; older Pythons need exactly six digits
        t = m.group(1) + ('.' + (m.group(2) + '000000')[:6] if m.group(2) else '') + m.group(3)
    return datetime.fromisoformat(t).timestamp()


def read_boundary(d):
    meta = {'tables': {}}
    for line in (d / 'meta.tsv').read_text().splitlines():
        parts = line.split('\t')
        if parts[0] == 'counter_store':
            meta['counter_store'] = (parts[1], parts[3] if len(parts) > 3 else None)
        elif parts[0] == 'postgres':
            meta['postgres'] = parts[1]
        elif parts[0] == 'journal':
            meta['journal'] = parts[1]
        elif parts[0] == 'table':
            meta['tables'][parts[1]] = parts[2]
    counters = {}
    if (d / 'counter-store.tsv').exists():
        for line in (d / 'counter-store.tsv').read_text().splitlines():
            p = line.split('\t')
            if len(p) == 4:
                counters[p[0]] = (p[1], p[3])
    db = {}
    for t in TABLES:
        f = d / 'db' / ('%s.csv' % t)
        if f.exists() and meta['tables'].get(t) == '0':
            with f.open(newline='') as fh:
                db[t] = list(csv.DictReader(fh))
    return {'dir': d, 'meta': meta, 'counters': counters, 'db': db}


def cost_counters(counters, tag):
    prefix = '{' + tag + '}:limitrule:'
    return {k: int(v) for k, (t, v) in counters.items()
            if t == 'string' and k.startswith(prefix) and ':applied:' not in k}


def analyse(ev):
    diag = ev / 'diag'
    missing = []
    try:
        scope = json.loads((diag / 'scope.json').read_text())
        tag, key = scope['org_tag'], scope['active_key_id']
        window, held, held_cost = list(scope['window_event_ids']), scope['held_event_id'], int(scope['held_cost_micros'])
    except (OSError, ValueError, KeyError, TypeError) as e:
        return {'status': 'INCOMPLETE', 'missing': ['diag/scope.json unreadable: %s' % e]}
    found = {}
    for d in sorted(diag.glob('[0-9][0-9]-*')):
        label = d.name[3:]
        if label in BOUNDARIES and (d / 'meta.tsv').exists():
            found[label] = read_boundary(d)
    for label in BOUNDARIES:
        if label not in found:
            missing.append('capture %s absent' % label)
    for label in COUNTER_AT:
        b = found.get(label)
        if b and b['meta'].get('counter_store') != ('captured', '0'):
            missing.append('%s: counter store not read successfully (%s)' % (label, b['meta'].get('counter_store')))
    for label in DB_AT:
        b = found.get(label)
        if b is None:
            continue
        if b['meta'].get('postgres') != 'captured':
            missing.append('%s: PostgreSQL not captured' % label)
        for t in TABLES:
            if t not in b['db']:
                missing.append('%s: table %s %s' % (label, t, b['meta']['tables'].get(t, 'not read')))
    held_record = None
    fp = found.get('failure-point')
    if fp:
        hits = list((fp['dir'] / 'journal').rglob('%s.json' % held)) if (fp['dir'] / 'journal').is_dir() else []
        if len(hits) != 1:
            missing.append('held record %s.json: %d copies in the failure-point journal' % (held, len(hits)))
        else:
            held_record = json.loads(hits[0].read_text())
            if micros(held_record.get('costUsd')) != held_cost:
                missing.append('held record cost %s differs from scope %s' % (held_record.get('costUsd'), held_cost))
    expected_keys = {}
    if found.get('backup-snapshot') and found.get('failure-point'):
        at_backup = cost_counters(found['backup-snapshot']['counters'], tag)
        at_failure = cost_counters(found['failure-point']['counters'], tag)
        org = [k for k in at_backup if ':credential=' not in k]
        cred = [k for k in at_backup if ':credential=%s:' % key in k]
        if len(org) != 1 or len(cred) != 1:
            missing.append('expected one organisation cap and one active-key cap at backup; found %d and %d' % (len(org), len(cred)))
        for k in set(at_backup) | set(at_failure):
            if k not in at_backup or k not in at_failure:
                missing.append('cost counter %s not captured at both backup and failure' % k)
        expected_keys = {k: ('scoped' if k in org + cred else 'unchanged') for k in at_backup}
    src = found.get('failure-source-db', {}).get('db', {})
    events = {e['event_id']: e for e in src.get('usage_events', [])}
    for w in window:
        if w not in events:
            missing.append('window request %s absent from the source usage_events' % w)
    if missing:
        return {'status': 'INCOMPLETE', 'missing': missing, 'scope': scope}

    charges = src['usage_charges']
    reservations = src['counter_reservation']
    window_cost = sum(micros(events[w]['cost_usd']) for w in window)
    requests = []
    for rid in window + [held]:
        e = events.get(rid)
        requests.append({
            'request_id': rid, 'kind': 'held' if rid == held else 'window',
            'cost_micros': held_cost if rid == held else micros(e['cost_usd']),
            'cost_usd': held_record.get('costUsd') if rid == held else e['cost_usd'],
            'in_source_usage_events': e is not None,
            'charges': {c['counter_key']: int(c['micros']) for c in charges if c['event_id'] == rid},
            'reservations': [{k: r.get(k) for k in ('counter_key', 'reserved_micros', 'settled_micros', 'state',
                                                     'apply_state', 'apply_status')}
                             for r in reservations if r.get('request_id') == rid]})
    backup_epoch = float(scope['backup_epoch'])
    outside = []
    for rid, e in events.items():
        if rid in window or rid == held or ts(e['created_at']) <= backup_epoch:
            continue
        outside.append({'request_id': rid, 'cost_usd': e['cost_usd'], 'api_key_id': e.get('api_key_id'),
                        'charges_on_organisation_counters': {c['counter_key']: int(c['micros']) for c in charges
                                                             if c['event_id'] == rid and c['counter_key'] in expected_keys}})
    phases = [p for p in COUNTER_AT]
    # D-2 (diagnosed 8 Oct 2026; review 42): what the held request left ON EACH COUNTER, by ONE state policy shared with
    # run-backup-restore.sh's held_counter_micros. DEFERRED (transaction-first): the reservation - accepted only when the
    # source counter_reservation row (same id, key and amount, still ADMITTED, unsettled) and the counter store's
    # reservation marker agree. APPLIED: the actual cost. Any other state (UNKNOWN, FENCED, NOT_APPLIED, NONE, absent)
    # does not establish what the counter holds. Missing evidence is INCOMPLETE; contradictory evidence is a MISMATCH.
    held_counters = ((held_record or {}).get('settlement') or {}).get('counters') or []
    src_rows = {r.get('counter_reservation_id'): r for r in src.get('counter_reservation', [])}
    marker = {}
    raw = (fp['counters'].get('{%s}:rsv:%s' % (tag, held)) or (None, None))[1] if fp else None
    if raw:
        parts = raw.rstrip('|').split('|')
        fields = dict(zip(parts[0::2], parts[1::2]))
        for i in range(1, 1 + int(fields.get('n', '0') or 0)):
            marker[fields.get('k%d' % i)] = fields.get('a%d' % i)
    counters, facts, info, missing = {}, [], [], []
    held_on = {}
    for k, role in sorted(expected_keys.items()):
        if role != 'scoped':
            continue
        entries = [cnt for cnt in held_counters if cnt.get('counterKey') == k]
        if len(entries) != 1:
            missing.append('held record has %d settlement entries for scoped counter %s' % (len(entries), k))
            continue
        e = entries[0]
        state = e.get('legacyAdjustment')
        if state == 'DEFERRED':
            reserved = int(e.get('reservedMicros'))
            row = src_rows.get(e.get('counterReservationId'))
            if row is None:
                missing.append('%s: no source counter_reservation row %s for the deferred held settlement'
                               % (k, e.get('counterReservationId')))
                continue
            contradictions = []
            if row.get('request_id') != held or row.get('counter_key') != k:
                contradictions.append('source reservation %s names request %s / counter %s'
                                      % (row.get('counter_reservation_id'), row.get('request_id'), row.get('counter_key')))
            if str(row.get('reserved_micros')) != str(reserved):
                contradictions.append('journal reserved %s but the source reservation says %s' % (reserved, row.get('reserved_micros')))
            if row.get('state') != 'ADMITTED' or (row.get('settled_micros') or '') != '':
                contradictions.append('the source reservation is %s (settled %r), not an unsettled ADMITTED one'
                                      % (row.get('state'), row.get('settled_micros')))
            if k in marker and str(marker[k]) != str(reserved):
                contradictions.append('the counter store reservation marker holds %s, the journal %s' % (marker[k], reserved))
            for c_ in contradictions:
                facts.append('%s: held settlement evidence contradicts itself: %s' % (k, c_))
            held_on[k] = (reserved, state)
            if reserved != held_cost:
                info.append('%s: held request left %d (DEFERRED, source reservation unsettled); its owed adjustment of '
                            '%+d micros is preserved in the journal record, NOT applied' % (k, reserved, held_cost - reserved))
        elif state == 'APPLIED':
            held_on[k] = (held_cost, state)
        else:
            missing.append('%s: held adjustment state %r does not establish what the counter holds' % (k, state))
    if missing:
        return {'status': 'INCOMPLETE', 'missing': missing, 'scope': scope}
    for k, role in sorted(expected_keys.items()):
        held_here = held_on[k][0] if role == 'scoped' else 0
        expected_phase = {'window-drained': window_cost, 'held-journaled': held_here, 'failure-point': 0}
        series = {p: cost_counters(found[p]['counters'], tag).get(k) for p in phases}
        observed = series['failure-point'] - series['backup-snapshot']
        expected = window_cost + held_here if role == 'scoped' else 0
        steps = []
        for i in range(1, len(phases)):
            a, b = series[phases[i - 1]], series[phases[i]]
            exp = expected_phase[phases[i]] if role == 'scoped' else 0
            obs = None if a is None or b is None else b - a
            steps.append({'interval': '%s -> %s' % (phases[i - 1], phases[i]), 'observed': obs, 'expected': exp})
            if obs != exp:
                facts.append('%s: %s moved %s, expected %s' % (k, steps[-1]['interval'], obs, exp))
        counters[k] = {'role': role, 'series': series, 'observed_delta': observed, 'expected_delta': expected,
                       'intervals': steps, 'held_adjustment': held_on.get(k, (None, None))[1],
                       # review 42: kept apart - a counter that matches its expectation is not recovered spend
                       'accounting': None if role != 'scoped' else {
                           'post_backup_acknowledged_usage': window_cost, 'held_reservation_on_counter': held_here,
                           'held_actual_usage': held_cost, 'observed_counter_increase': observed,
                           'post_backup_actual_usage': window_cost + held_cost,
                           'deferred_adjustment_not_applied': held_cost - held_here}}
        if observed != expected:
            facts.append('%s: backup -> failure moved %d, expected %d (difference %+d)' % (k, observed, expected,
                                                                                         observed - expected))
        if role == 'scoped':
            for r in requests:
                if r['kind'] == 'window' and r['charges'].get(k) != r['cost_micros']:
                    facts.append('%s: window request %s charged %s on it, cost %d micros' % (
                        k, r['request_id'], r['charges'].get(k), r['cost_micros']))
    for o in outside:
        if o['charges_on_organisation_counters']:
            facts.append('request %s outside the drill scope charged %s' % (o['request_id'],
                                                                           o['charges_on_organisation_counters']))
    return {'status': 'MISMATCH' if facts else 'MATCH', 'facts': facts, 'info': info, 'scope': scope,
            'window_cost_micros': window_cost,
            'held_cost_micros': held_cost, 'counters': counters, 'requests': requests, 'outside_scope': outside,
            'note': 'captures are sequential, one store after another; each boundary records its own capture times'}


def main(argv):
    if len(argv) != 2:
        print(__doc__, file=sys.stderr)
        return 2
    ev = pathlib.Path(argv[1])
    report = analyse(ev)
    (ev / 'restore-diag.json').write_text(json.dumps(report, indent=1, sort_keys=True, default=str))
    print(report['status'])
    for line in report.get('missing', []) + report.get('facts', []) + ['INFO ' + x for x in report.get('info', [])]:
        print('  ' + line)
    return {'MATCH': 0, 'MISMATCH': 1}.get(report['status'], 2)


if __name__ == '__main__':
    raise SystemExit(main(sys.argv))
