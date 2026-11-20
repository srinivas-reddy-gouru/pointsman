#!/usr/bin/env python3
"""Measure L2 write availability over explicit UTC measurement boundaries.

Without --start and --end, report transitions only: their timestamps do not define
how long the run continued after the last transition. No network or traffic.
"""
import argparse
import datetime as dt
import json
import re

PATTERN = re.compile(r'^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d+).*L2 writes (OPEN|CLOSED)(?: \(([a-z_]+)\))?')


def instant(value):
    parsed = dt.datetime.fromisoformat(value.replace('Z', '+00:00'))
    return parsed.replace(tzinfo=dt.timezone.utc) if parsed.tzinfo is None else parsed.astimezone(dt.timezone.utc)


def read_events(path):
    events = []
    with open(path, errors='replace') as handle:
        for line in handle:
            match = PATTERN.match(line)
            if match:
                events.append((instant(match[1]), match[2], match[3]))
    if any(a[0] > b[0] for a, b in zip(events, events[1:])):
        raise ValueError('transition timestamps are out of order')
    return events


def measure(events, start, end):
    if end <= start:
        raise ValueError('end must follow start')
    prior = [event for event in events if event[0] <= start]
    if not prior:
        raise ValueError('state at measurement start is unknown; provide earlier log evidence')
    state = prior[-1][1]
    cursor = start
    closed = 0.0
    closures = 0
    for when, new, _ in events:
        if when <= start or when >= end:
            continue
        if state == 'CLOSED':
            closed += (when - cursor).total_seconds()
        if state != 'CLOSED' and new == 'CLOSED':
            closures += 1
        cursor, state = when, new
    if state == 'CLOSED':
        closed += (end - cursor).total_seconds()
    duration = (end - start).total_seconds()
    return {'start': start.isoformat(), 'end': end.isoformat(), 'duration_seconds': duration,
            'closed_seconds': closed, 'open_percent': 100 * (duration - closed) / duration,
            'closures_during_window': closures, 'end_state': state}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--start', type=instant)
    parser.add_argument('--end', type=instant)
    parser.add_argument('logs', nargs='+')
    args = parser.parse_args()
    if (args.start is None) != (args.end is None):
        parser.error('--start and --end must be supplied together')
    failed = False
    for path in args.logs:
        try:
            events = read_events(path)
            if args.start is None:
                print(json.dumps({'log': path, 'transitions': len(events),
                                  'closures': sum(kind == 'CLOSED' for _, kind, _ in events),
                                  'open_percent': None,
                                  'scope': 'transitions only; supply measurement boundaries for availability'}))
            else:
                print(json.dumps({'log': path, **measure(events, args.start, args.end)}))
        except (ValueError, OSError) as exc:
            print(json.dumps({'log': path, 'error': str(exc)}))
            failed = True
    return int(failed)


if __name__ == '__main__':
    raise SystemExit(main())
