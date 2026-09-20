#!/usr/bin/env python3
"""Judge retained ingress traffic before accounting can qualify the run. No network access."""
import argparse
import csv
import json
import math
from collections import Counter
from pathlib import Path


def percentile(values, fraction):
    values = sorted(values)
    return values[min(len(values) - 1, int(len(values) * fraction))] if values else None


def judge(root):
    root = Path(root)
    failures = []
    try:
        summary = json.loads((root / 'ingress-summary.json').read_text())
        profile = json.loads((root / 'ingress-profile.json').read_text())
        with (root / 'client-outcomes.csv').open() as f:
            outcomes = list(csv.DictReader(f))
        with (root / 'ingress-phases.csv').open() as f:
            phases = list(csv.DictReader(f))
        offered = summary['offered_by_phase']
        if not outcomes or not phases:
            failures.append('empty client population')
        ids = [r['client_request_id'] for r in outcomes]
        phase_ids = [r['client_request_id'] for r in phases]
        if len(set(ids)) != len(ids) or len(set(phase_ids)) != len(phase_ids):
            failures.append('duplicate client identity')
        if set(ids) != set(phase_ids):
            failures.append('client and phase populations differ')
        actual = Counter(r['phase'] for r in phases)
        if dict(actual) != offered:
            failures.append('offered/completed phase populations differ')
        planned = {name for name, _, seconds in profile['plan'] if seconds > 0}
        for name, rate, seconds in profile['plan']:
            if seconds > 0 and offered.get(name, 0) < max(1, math.floor(rate * seconds * .99)):
                failures.append(name + ': offered load below 99 percent of declared target')
        if set(offered) != planned or any(n <= 0 for n in offered.values()):
            failures.append('planned phases missing or empty')
        if not {'measured', 'recovery'} <= planned:
            failures.append('qualification requires measured and recovery phases')
        if summary['generator_errors'] or summary['generator_saturation']:
            failures.append('generator errors or saturation')
        classes = Counter(r['outcome_class'] for r in phases)
        if dict(classes) != summary['outcome_classes']:
            failures.append('summary and retained outcome classes differ')
        if classes.get('network', 0) or classes.get('saturated', 0):
            failures.append('network failure or generator saturation')
        phase_by_id = {r['client_request_id']: r for r in phases}
        for row in outcomes:
            peer = phase_by_id.get(row['client_request_id'])
            if peer is None:
                continue
            for key in ('cohort', 'replica', 'started_at_ms', 'latency_ms', 'http_status', 'error_code'):
                if row[key] != peer[key]:
                    failures.append('client/phase payload mismatch: ' + key)
            expected_phase = 'MEASURED' if peer['phase'] == 'measured' else 'WARMUP'
            if row['phase'] != expected_phase:
                failures.append('reconciler phase mismatch')
            status = int(row['http_status'])
            cohort = row['cohort']
            if cohort not in profile['shares'] or profile['shares'][cohort] <= 0:
                failures.append('unexpected cohort')
            cancelled = row['cancelled'] == 'yes'
            allowed_refusal = (peer['phase'] in ('warmup', 'overload') and status in (429, 503)
                               and row['error_code'] not in ('', '(none)'))
            if allowed_refusal:
                continue
            if cohort == 'syc':
                if not cancelled or row['error_code'] != 'client_abort':
                    failures.append('sync cancellation not exercised')
                continue
            if status != 200 or row['id_echoed'] != 'yes':
                failures.append('unexpected status or missing echoed identity')
            if peer['phase'] in ('measured', 'recovery'):
                if cohort == 'hit' and row['cache_header'] not in ('HIT-L1', 'HIT-L2'):
                    failures.append('cache-hit cohort did not hit the cache')
                if cohort in ('syn', 'big') and row['cache_header'] != 'MISS':
                    failures.append('cache-miss cohort did not exercise the miss path')
            if row['error_code'] != '(none)':
                failures.append('response contains an error')
            if cohort == 'ssc':
                if not cancelled or int(row['stream_chunks']) < 1:
                    failures.append('stream cancellation not exercised')
            elif cohort in ('sse', 'ssl'):
                if row['stream_done'] != 'yes' or int(row['stream_chunks']) < 1:
                    failures.append('incomplete stream')
            elif cancelled:
                failures.append('unexpected cancellation')
        for phase in planned:
            sample = [r for r in phases if r['phase'] == phase]
            lag = percentile([int(r['lag_ms']) for r in sample], .99)
            if lag is None or lag > profile['max_lag_p99_ms']:
                failures.append(phase + ': scheduler lag exceeds bound')
        for phase in ('measured', 'recovery'):
            sample = [r for r in phases if r['phase'] == phase]
            for cohort, share in profile['shares'].items():
                if share <= 0:
                    continue
                rows = [r for r in sample if r['cohort'] == cohort]
                if not rows:
                    failures.append(phase + ': missing cohort ' + cohort)
                    continue
                bound = profile['slow_p99_ms'] if cohort == 'ssl' else profile['p99_ms']
                if percentile([int(r['latency_ms']) for r in rows], .99) > bound:
                    failures.append(phase + ': latency exceeds bound for ' + cohort)
    except (OSError, ValueError, KeyError, TypeError) as exc:
        failures.append('incomplete or invalid evidence: ' + str(exc))
    return {'verdict': 'FAIL' if failures else 'PASS', 'failures': sorted(set(failures))}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('evidence')
    args = p.parse_args()
    result = judge(args.evidence)
    Path(args.evidence, 'ingress-verdict.json').write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps(result, indent=2))
    return 0 if result['verdict'] == 'PASS' else 1


if __name__ == '__main__':
    raise SystemExit(main())
