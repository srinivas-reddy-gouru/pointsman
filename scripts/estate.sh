#!/usr/bin/env bash
# The ONE way to run a full estate, and it GATES.
#
# On 2026-09-02 a commit went in ahead of a green estate: the chain that ran the estate read
# the verdict into a log, printed it, and went on to commit with a `;` between the two. Three
# failures went by. They were timing flakes under a host load average above seven - which is
# exactly the condition that makes a red estate most likely and least noticed. A chain that reads
# a verdict and proceeds is worse than one that never checked: it produces the appearance of a
# gate. So the verdict is this script's EXIT STATUS, and whatever follows is chained with `&&`:
#
#     scripts/estate.sh && git commit ...
#
# Never `;`. And NEVER PIPE THIS SCRIPT (`scripts/estate.sh | tee ...`): a pipeline's exit status
# is the last command's, and the first attempt to use this gate did exactly that, tested
# `${PIPESTATUS[0]}` under zsh - where it is empty, and `test "" -eq 0` is TRUE - and committed on
# a red estate through the gate built to stop it. The script writes its own transcript to the log
# it names; there is nothing to tee.
#
# On red it does one more thing and refuses to do a second. It reruns the failed classes in
# isolation and reports whether they pass - the load-flake signature this program keeps meeting.
# It does NOT turn that into a pass. A class that fails in the estate and passes alone is either
# a load flake or an order dependence, and this script cannot tell which; both are a human's
# call, made by rerunning the estate on a quiet host. A rule that decides a failure is
# unimportant is the thing this script exists to not be.
#
# Environment: the estate-gate.md section 9 exports, defaulted here and overridable.
# Usage: scripts/estate.sh [expected-total]   (default: ESTATE_EXPECTED_TESTS from the baseline)
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
# shellcheck disable=SC1091
source "$ROOT/scripts/estate-baseline.env"
EXPECTED="${1:-$ESTATE_EXPECTED_TESTS}"

export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21}"
export DOCKER_HOST="${DOCKER_HOST:-unix://$HOME/.colima/default/docker.sock}"
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE="${TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE:-/var/run/docker.sock}"

STAMP="$(date +%Y%m%d-%H%M%S)"
LOGDIR="${ESTATE_LOG_DIR:-${TMPDIR:-/tmp}}"
LOG="$LOGDIR/pointsman-estate-$STAMP.log"
ISO="$LOGDIR/pointsman-estate-$STAMP.isolation.log"
# The surefire fork's GC log, beside the estate log and named for the same run (slice B).
# Why it exists: two clean-host estates in a row spent nearly all their wall time inside ONE
# context boot - 8845 s, then 10184 s, always the 134th boot of the single reused fork, on an
# idle host with nothing waiting on a container. That is the heap-edge signature the 2026-09-03
# blindness audit saw at boot 135, and nothing could prove it because the fork ran without a GC
# log. -Xlog:gc is the summary line per collection, not the per-region detail: kilobytes over a
# full estate, no measurable slowdown, and enough to say whether the fork was collecting. (The
# output-option field is deliberately absent: surefire mis-parses a fourth field, and the default
# 20 MB rotation is far above what a summary log reaches.)
GCLOG="$LOGDIR/pointsman-estate-$STAMP.gc.log"

load() {
  if [ -r /proc/loadavg ]; then
    awk '{print $1}' /proc/loadavg
  else
    sysctl -n vm.loadavg 2>/dev/null | awk '{gsub(/[{}]/, ""); print $1} END {if (NR == 0) print "unavailable"}'
  fi
}
say() { echo "$@"; echo "$@" >> "$LOG"; }

cd "$ROOT/gateway" || { echo "ESTATE: cannot cd to $ROOT/gateway"; exit 2; }
if docker ps --format '{{.Names}}' 2>/dev/null | grep -q '^pointsman-gateway-1$'; then
  echo "ESTATE: the live stack is running on this host. Stop it first (docker-compose --profile demo stop);" >&2
  echo "        an estate beside the stack is the load condition that produced the 2026-09-02 flakes." >&2
  exit 2
fi

LOAD_BEFORE="$(load)"
say "ESTATE: expected $EXPECTED, load $LOAD_BEFORE, log $LOG"
say "ESTATE: fork gc log $GCLOG"
# THE HEAP. With no flag the fork takes 25 percent of the host, which is 2 GB on an 8 GB machine,
# and the GC log this gate added proved what that costs: the 2026-09-06 estate spent 11,014 of its
# 12,000 seconds in stop-the-world collection, 3,359 Full GCs, each one moving 2,046 MB to 2,045 MB
# of a 2,048 MB heap for two and a half hours. The suite holds up to 32 cached Spring contexts in
# one reused fork; 25 percent was never sized for that. A PERCENTAGE, not a fixed -Xmx, so a CI
# runner with more memory gets more and this does not become a number that is wrong everywhere but
# here. Override with ESTATE_MAX_RAM_PERCENT on a host where half is too much.
MAX_RAM_PERCENT="${ESTATE_MAX_RAM_PERCENT:-50}"
say "ESTATE: fork heap MaxRAMPercentage=$MAX_RAM_PERCENT"
./mvnw clean test -Destate.expected-tests="$EXPECTED" \
  -Dsurefire.extraJvmArgs="-XX:MaxRAMPercentage=$MAX_RAM_PERCENT -Dspring.test.context.cache.maxSize=10 -Xlog:gc:file=$GCLOG:time,uptime" > "$LOG" 2>&1
RC=$?
# Preserve the PRIMARY XML before isolation can overwrite target/surefire-reports.
# Keep the original exit separate: an isolation pass can never qualify the estate.
PRIMARY_REPORTS="$LOGDIR/pointsman-estate-$STAMP.primary-surefire"
if ! mkdir "$PRIMARY_REPORTS"; then
  say "ESTATE RED: cannot create fresh primary-report snapshot: $PRIMARY_REPORTS"
  exit 1
fi
if [ ! -d target/surefire-reports ] || ! cp -a target/surefire-reports/. "$PRIMARY_REPORTS/"; then
  say "ESTATE RED: cannot preserve primary reports; isolation will NOT run"
  exit 1
fi
say "ESTATE primary reports: $PRIMARY_REPORTS (Maven exit $RC)"
LOAD_AFTER="$(load)"
SUMMARY="$(grep -E 'Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+$' "$LOG" | tail -1 | sed 's/^\[[A-Z]*\] //')"

# The fork's collection record, in one line the transcript can act on: a slow estate whose fork
# spent its time collecting reads differently from one that spent it waiting.
if [ -s "$GCLOG" ]; then
  GCLINES="$(wc -l < "$GCLOG" | tr -d ' ')"
  GCPAUSE="$(awk -F'[ m]' '/Pause/ {for (i=NF; i>0; i--) if ($i ~ /^[0-9.]+$/) {t+=$i; break}} END {printf "%.1f", t/1000}' "$GCLOG")"
  say "ESTATE GC: $GCLINES collections, ${GCPAUSE}s total pause, $GCLOG"
fi

if [ "$RC" -eq 0 ]; then
  say "ESTATE GREEN: $SUMMARY (load $LOAD_BEFORE -> $LOAD_AFTER)"
  exit 0
fi

# Red. Name the classes, then ask the one question that is cheap to ask.
FAILED="$(grep -lE 'failures="[1-9]|errors="[1-9]' target/surefire-reports/TEST-*.xml 2>/dev/null \
          | sed -E 's|.*/TEST-(.*)\.xml|\1|' | sort -u)"
if [ -z "$FAILED" ]; then
  say "ESTATE RED: no test class failed, so a guard refused the build (count, skips, or the build"
  say "            itself). Read the log: $LOG"
  say "            ${SUMMARY:-no surefire summary line}"
  exit 1
fi
CLASSES="$(echo "$FAILED" | sed -E 's/.*\.//' | paste -sd, -)"
COUNT="$(echo "$FAILED" | wc -l | tr -d ' ')"
say "ESTATE RED: $SUMMARY (load $LOAD_BEFORE -> $LOAD_AFTER)"
say "            $COUNT failing class(es): $CLASSES"
say "            rerunning them in isolation (this is evidence, not a verdict)..."
./mvnw -q -o test -Dtest="$CLASSES" -DfailIfNoTests=false > "$ISO" 2>&1
if [ $? -eq 0 ]; then
  say "ESTATE RED, ISOLATION GREEN: every failing class passes alone."
  say "            That is the load-flake OR order-dependence signature, and this script cannot tell"
  say "            them apart. NEITHER IS A PASS. Rerun the estate on a quiet host (stack stopped,"
  say "            nothing building, load under ~3). If it fails the same way twice, it is a defect"
  say "            in the estate, not in the host. Logs: $LOG and $ISO"
else
  say "ESTATE RED, ISOLATION RED: at least one failing class fails alone too. That is a defect."
  say "            Logs: $LOG and $ISO"
fi
exit 1
