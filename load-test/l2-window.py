#!/usr/bin/env python3
"""HOW LONG WERE SEMANTIC CACHE L2 WRITES ACTUALLY OPEN?

Integrates the CLOSED intervals between the admission gate's own transition lines, per gateway log.

This exists because the question was once answered by MODELLING instead of measuring, and the
published figure was wrong by an order of magnitude. That parser matched only the CLOSED lines -
they are WARN, the reopenings are INFO - so every closure looked permanent and a run that was
open about half the time was reported as open 6.4 percent of it. Matching both transitions and
summing the intervals between them is the whole fix, and it is why this is a script in the repo
rather than a command someone retypes.

  python3 l2-window.py out/gateway-8080.log out/gateway-8081.log
"""
import datetime
import re
import sys

PATTERN = re.compile(r"^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d+).*L2 writes (OPEN|CLOSED)(?: \(([a-z_]+)\))?")


def window(path):
    events = []
    with open(path, errors="replace") as handle:
        for line in handle:
            m = PATTERN.match(line)
            if m:
                events.append((datetime.datetime.strptime(m.group(1), "%Y-%m-%d %H:%M:%S.%f"),
                               m.group(2), m.group(3)))
    if not events:
        print("%s: no admission transitions - the gate never changed state, or the log does not "
              "carry them" % path)
        return
    start, end = events[0][0], events[-1][0]
    # THE ALL-OPEN CASE, which this script reported as its exact opposite. A gate that opens once at
    # boot and never closes again produces a single transition: first and last are the same instant,
    # the span is zero, and "open percentage" was computed as 0 of 0 and printed as 0.0 percent - the
    # best possible result rendered as the worst. It showed up the first time the fix worked.
    closures = sum(1 for _, kind, _ in events if kind == "CLOSED")
    if closures == 0:
        print("%s" % path)
        print("  %d transition(s), NO CLOSURES: writes were open for the whole run" % len(events))
        print("  WRITES OPEN 100%% (the gate opened at %s and never closed)"
              % start.strftime("%H:%M:%S"))
        return
    closed, opened_at, reasons, episodes = datetime.timedelta(), None, {}, 0
    for when, kind, reason in events:
        if kind == "CLOSED":
            reasons[reason] = reasons.get(reason, 0) + 1
            episodes += 1
            if opened_at is None:
                opened_at = when
        elif opened_at is not None:
            closed += when - opened_at
            opened_at = None
    tail = ""
    if opened_at is not None:
        closed += end - opened_at
        tail = "; the log ends CLOSED, so this counts the closure only up to the last line"
    span = (end - start).total_seconds()
    shut = closed.total_seconds()
    print("%s" % path)
    print("  %.0f s between the first and last transition, %d closure episodes, %.0f s closed"
          % (span, episodes, shut))
    print("  WRITES OPEN %.1f%% of that window%s" % (100.0 * (span - shut) / span if span else 0, tail))
    if episodes:
        print("  mean closure %.1f s; by reason: %s"
              % (shut / episodes, ", ".join("%s %d" % (r, n) for r, n in sorted(reasons.items()))))


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print(__doc__)
        raise SystemExit(2)
    for arg in sys.argv[1:]:
        window(arg)
