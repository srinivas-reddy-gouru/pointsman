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

load() { sysctl -n vm.loadavg 2>/dev/null | tr -d '{}' | awk '{print $1}'; }
say() { echo "$@"; echo "$@" >> "$LOG"; }

cd "$ROOT/gateway" || { echo "ESTATE: cannot cd to $ROOT/gateway"; exit 2; }
if docker ps --format '{{.Names}}' 2>/dev/null | grep -q '^pointsman-gateway-1$'; then
  echo "ESTATE: the live stack is running on this host. Stop it first (docker-compose --profile demo stop);" >&2
  echo "        an estate beside the stack is the load condition that produced the 2026-09-02 flakes." >&2
  exit 2
fi

LOAD_BEFORE="$(load)"
say "ESTATE: expected $EXPECTED, load $LOAD_BEFORE, log $LOG"
./mvnw clean test -Destate.expected-tests="$EXPECTED" > "$LOG" 2>&1
RC=$?
LOAD_AFTER="$(load)"
SUMMARY="$(grep -E 'Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+$' "$LOG" | tail -1 | sed 's/^\[[A-Z]*\] //')"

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
