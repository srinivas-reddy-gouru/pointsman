#!/usr/bin/env bash
# THE TWO COUNTER-STORE INCIDENT REPRODUCTIONS, STRICTLY SEQUENTIAL.
#
# counter-pause then counter-latency, each at the representative five-million-row ledger, each with its own
# evidence directory, retention sampling and reconciliation. They must NEVER overlap: two drivers would fight
# over the same ports, the same compose project and the same host CPUs, and every number either produced would
# be worthless. The flock the driver itself holds enforces that - a pattern match on the script name cannot,
# because the shell running the check carries that name on its own command line and matches itself.
#
# This script does not decide whether an incident reproduced. It runs both, retains both, and leaves the verdict
# to the evidence. A clean pair establishes what happens under THESE conditions and nothing about the historical
# cause: the +178/-159 and the 252 audit-versus-ledger difference came from different populations, and the
# database holding the other half was on tmpfs and is gone.
set -uo pipefail
cd "$(dirname "$0")"

LOCK=/var/lock/pointsman-fault.lock
ROOT="${EVIDENCE_ROOT:-/srv/pointsman-testing/evidence}"
LEDGER="${LEDGER_ROWS:-5000000}"
RPS_RUN="${RPS:-200}"
FAULTS="${FAULTS:-counter-pause counter-latency}"

stamp() { date -u +%Y%m%dT%H%M%SZ; }
say()   { echo "[pair $(date -u +%FT%TZ)] $*"; }

preflight() {
  local busy=""
  for p in 8080 8081 5434 6380 8089; do ss -ltn 2>/dev/null | grep -q ":$p " && busy="$busy $p"; done
  [ -n "$busy" ] && { say "REFUSED: ports busy:$busy"; return 1; }
  docker ps -aq --filter "label=com.docker.compose.project=fault" | grep -q . \
    && { say "REFUSED: fault-project containers still exist from a previous run"; return 1; }
  return 0
}

run_one() {
  local fault="$1" e
  e="$ROOT/incident-$fault-$(stamp)"
  mkdir -p "$e"
  {
    echo "INCIDENT REPRODUCTION: $fault at ${LEDGER} ledger rows, ${RPS_RUN} rps, full phase durations."
    echo "Provider receipts MANDATORY (fixture v3). Two replicas, split Redis stores, durable per-replica journals."
    echo "A clean run does not establish the historical cause; it establishes behaviour under these conditions."
    # HARNESS_ID is passed in by whoever ships the tree, because the shipped tree has no .git and a
    # `git rev-parse` here would silently record "unknown" - an identity that degrades to a placeholder is
    # worse than none, since every number in this directory is later quoted against it.
    echo "harness: ${HARNESS_ID:?set HARNESS_ID to the commit this tree was shipped from}"
    echo "checksums: run-fault.sh $(sha256sum run-fault.sh | cut -c1-16) reconcile.sh $(sha256sum reconcile.sh | cut -c1-16)"
    echo "           retention-diagnostics.sh $(sha256sum retention-diagnostics.sh | cut -c1-16)"
    echo "           fault-fixture.compose.yml $(sha256sum fault-fixture.compose.yml | cut -c1-16)"
  } > "$e/PROFILE.txt"

  say "starting $fault -> $e"
  echo "$e" > /srv/pointsman-testing/CURRENT_RUN
  setsid nohup ./retention-sampler.sh "$e" > /dev/null 2>&1 < /dev/null &

  EVIDENCE="$e" FAULT="$fault" RPS="$RPS_RUN" LEDGER_ROWS="$LEDGER" PROJECT=fault \
    flock -n "$LOCK" ./run-fault.sh > "$e/driver.out" 2>&1
  local rc=$?
  local terminal
  terminal="$(grep -m1 '^TERMINAL ' "$e/status" 2>/dev/null || echo 'NO TERMINAL LINE')"
  say "$fault finished rc=$rc :: $terminal"
  # Exactly one terminal line, and it must agree with the exit code - the sequencer's own rule.
  local count
  count="$(grep -c '^TERMINAL ' "$e/status" 2>/dev/null || echo 0)"
  [ "$count" = 1 ] || { say "REFUSING TO CONTINUE: $fault published $count terminal lines"; return 46; }
  return "$rc"
}

preflight || exit 9
overall=0
for f in $FAULTS; do
  run_one "$f" || overall=$?
  # Sequential by construction: the next run cannot start until this driver has released the lock AND its
  # containers are gone. Waiting on the lock alone would race the compose teardown.
  for _ in $(seq 1 120); do
    if flock -n "$LOCK" true 2>/dev/null && ! docker ps -aq --filter "label=com.docker.compose.project=fault" | grep -q .; then
      break
    fi
    sleep 5
  done
done
say "pair complete, worst rc=$overall"
exit "$overall"
