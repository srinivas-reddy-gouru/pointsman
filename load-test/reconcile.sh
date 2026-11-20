#!/usr/bin/env bash
# Runs the reconciliation over a retained evidence directory and returns a REAL exit code.
#
# Why java directly rather than `mvn exec:java`: exec:java runs the main class inside Maven's own JVM, where
# System.exit is intercepted or (on Java 21, with the security manager gone) takes the whole build down with it.
# Either way the reconciler's exit code stops being trustworthy, and a gate built on an untrustworthy code is the
# same defect as the sequencer that accepted any child exiting 0. The classpath is built once and cached.
#
# Exit codes:  0 reconciled: no rule violations and no unexplained gaps
#             30 not qualified: documented lifecycle or charging rules broken, or gaps no documented rule explains
#             31 required inputs missing or malformed (the categories are not exhaustive)
#             40 the reconciler could not be built or run at all
set -uo pipefail
cd "$(dirname "$0")"

EVID="${1:-${EVIDENCE:-out}}"
CP_FILE=target/reconciler-classpath.txt

if [ ! -s "$CP_FILE" ] || [ ! -d target/classes ]; then
  mvn -o -q -B compile dependency:build-classpath -Dmdep.outputFile="$CP_FILE" >/dev/null 2>&1 \
    || { echo "reconcile: could not build the reconciler (offline maven or a compile error)"; exit 40; }
fi
[ -s "$CP_FILE" ] || { echo "reconcile: classpath file is empty"; exit 40; }

# A deliberate heap ceiling. The reader streams, keeps only the run's own rows, and keeps only the columns its checks
# read, so this is headroom rather than a fix for the 1.1 GB usage_events.csv that once exhausted the default heap -
# and if it is ever hit, it fails loudly here instead of somewhere subtler. RECONCILE_HEAP sizes it for long runs.
# A report already in the directory is evidence of an earlier verdict, possibly a failed one: move it aside under
# its own modification time instead of letting this run overwrite it.
if [ -f "$EVID/reconciliation.txt" ]; then
  mv "$EVID/reconciliation.txt" "$EVID/reconciliation-$(date -u -r "$EVID/reconciliation.txt" +%Y%m%dT%H%M%SZ).txt" \
    || { echo "reconcile: could not preserve the previous reconciliation.txt"; exit 40; }
fi
# RECONCILE_MODE=bounded (2 October 2026) selects the partitioned engine: the same rules over hash buckets on disk
# (RECONCILE_WORK, default the JVM's tmpdir), so the heap no longer grows with the run, and every violation and
# unexplained key lands in reconciliation-keys/. The 24-hour run's 8.65 M reservations exhausted the in-memory
# engine at 10 GB; the default stays the in-memory engine so frozen behaviour changes only when selected.
if [ "${RECONCILE_MODE:-memory}" = bounded ] && [ -d "$EVID/reconciliation-keys" ]; then
  mv "$EVID/reconciliation-keys" "$EVID/reconciliation-keys-$(date -u -r "$EVID/reconciliation-keys" +%Y%m%dT%H%M%SZ)" \
    || { echo "reconcile: could not preserve the previous reconciliation-keys"; exit 40; }
fi
java -Xmx"${RECONCILE_HEAP:-2g}" -cp "target/classes:$(cat "$CP_FILE")" dev.pointsman.loadtest.Reconciler "$EVID"
rc=$?
# 0/30/31 are the reconciler's own verdicts; anything else means it did not run to a verdict.
case "$rc" in 0|30|31) exit "$rc" ;; *) echo "reconcile: the reconciler exited $rc without a verdict"; exit 40 ;; esac
