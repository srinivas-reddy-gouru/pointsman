#!/usr/bin/env bash
# THE MIXED ENDURANCE SEQUENCE: a one-hour mixed validation, then the six-hour mixed soak, on ONE frozen candidate,
# detached and session-independent, each stage under the host lock and the repaired verdict gates.
#
# CONTRACT
#   $ROOT/sequence-status   progress lines; the last line is exactly one of
#                             SEQUENCE PASS <stamp>            every stage published TERMINAL PASS
#                             SEQUENCE FAIL <stage> <stamp>    a stage published a non-PASS verdict (the rest not run)
#                             SEQUENCE DEAD <stage> <stamp>    the stage's driver died or stalled without a verdict
#   $ROOT/<stage>/           each stage's own evidence directory (run-soak.sh's contract applies inside it)
#   $ROOT/watchdog.log       the watchdog's own observations, every WATCH_SECONDS
#
# THE WATCHDOG, running beside each stage: the stage's driver must be alive, its client-outcome log must grow between
# checks while the measured phase is scheduled, and it must publish a terminal line before its deadline. A driver that
# exits without a terminal line, or one that stops making progress, is declared DEAD, visibly, and the sequence stops.
# The stage runs in ITS OWN SESSION (setsid), so its process group is the driver's pid and can be signalled as one;
# the identity is verified after launch, never assumed (the first version signalled "-$pid" of a background job that
# had no group of its own, so a stall would have been announced and nothing stopped). A stop is bounded: TERM, a wait
# for the group to leave, KILL, a wait, then the group and the host lock are checked. A terminal line and the driver's
# exit code must agree: a PASS line beside a nonzero exit is not a pass.
# Nothing here injects faults; faults are qualified by run-fault.sh, separately.
#
# STAGE_CMD (self-test hook, gate-selftest.sh): a command run in place of run-soak.sh, with the same environment and
# evidence directory contract. Never set for a real run.
#
# Usage: ./run-endurance.sh <evidence root>   (knobs: MIX, RPS, VALIDATION_MIN (60), SOAK_MIN (360), WARMUP_MIN (5))
set -uo pipefail
cd "$(dirname "$0")"
ROOT="${1:?evidence root}"
MIX="${MIX:-sync=45,hit=15,sse=20,sse_slow=5,sse_cancel=5,sync_cancel=5,large=5}"
RPS="${RPS:-200}"; WARMUP_MIN="${WARMUP_MIN:-5}"; VALIDATION_MIN="${VALIDATION_MIN:-60}"; SOAK_MIN="${SOAK_MIN:-360}"
WATCH_SECONDS="${WATCH_SECONDS:-300}"; GRACE_MIN="${GRACE_MIN:-40}"; STOP_WAIT_S="${STOP_WAIT_S:-120}"; BETWEEN_S="${BETWEEN_S:-60}"
CURRENT_RUN_FILE="${CURRENT_RUN_FILE:-/srv/pointsman-testing/CURRENT_RUN}"
LOCK=/var/lock/pointsman-fault.lock
# Self-test only (review 46, R46-3): the stub-stage probes in gate-selftest.sh take an ISOLATED lock file, so they can
# run while the orchestrator that launched the self-test holds the real host lock. Honoured only together with the
# self-test STAGE_CMD (which launches no workload); a real run can never be pointed at another lock.
if [ -n "${ENDURANCE_TEST_LOCK:-}" ]; then
  [ -n "${STAGE_CMD:-}" ] || { echo "ENDURANCE_TEST_LOCK is honoured only with a self-test STAGE_CMD; refusing" >&2; exit 2; }
  LOCK="$ENDURANCE_TEST_LOCK"
fi
mkdir -p "$ROOT"; chmod 700 "$ROOT"
SEQ="$ROOT/sequence-status"; WATCH="$ROOT/watchdog.log"
stamp() { date -u +%FT%TZ; }
say() { echo "$(stamp) $*" >> "$SEQ"; }

# The frozen identity, recorded once for the sequence and checked by every stage's own PROFILE.txt.
{
  echo "candidate source $(cat ../source-commit.txt 2>/dev/null || echo unknown)"
  echo "harness manifest: $(sha256sum -c --quiet ../harness-*.sha256 > /dev/null 2>&1 && echo matches || echo MISMATCH)"
  echo "fixture soak-fixture.compose.yml sha256 $(sha256sum soak-fixture.compose.yml | cut -c1-64)"
  echo "mappings sha256 $(cat wiremock/mappings/*.json | sha256sum | cut -c1-64)"
  echo "mix $MIX at $RPS rps; warmup $WARMUP_MIN min; validation $VALIDATION_MIN min; soak $SOAK_MIN min"
} > "$ROOT/IDENTITY.txt"

group_alive() { pgrep -g "$1" > /dev/null 2>&1; }
# Bounded stop of the stage's whole session: TERM, wait, KILL, wait; then say what is left. Prints nothing when clean.
stop_group() {   # stop_group <pgid> <why>
  local pgid=$1 waited=0 left
  say "$2; stopping the driver's process group $pgid (TERM, up to ${STOP_WAIT_S}s, then KILL)"
  kill -TERM -- "-$pgid" 2>/dev/null
  while group_alive "$pgid" && [ "$waited" -lt "$STOP_WAIT_S" ]; do sleep 1; waited=$((waited + 1)); done
  if group_alive "$pgid"; then kill -KILL -- "-$pgid" 2>/dev/null; sleep 2; fi
  left="$(pgrep -g "$pgid" -a 2>/dev/null | head -5 | tr '\n' ';')"
  [ -z "$left" ] || say "  descendants STILL PRESENT after KILL: $left"
  flock -n "$LOCK" true && say "  host lock released" || say "  host lock STILL HELD"
}

stage() {   # stage <name> <measured minutes>
  local name=$1 minutes=$2 E="$ROOT/$1" pid pgid rc last_size size deadline stopped=""
  mkdir -p "$E"; echo "$E" > "$CURRENT_RUN_FILE"
  {
    echo "MIXED ENDURANCE STAGE $name: $minutes min measured at $RPS rps, mix $MIX, on the frozen candidate."
    cat "$ROOT/IDENTITY.txt"
    echo "Fixture version 2: provider receipts are NOT captured (declared limit); independent provider verification is a separate requirement."
    echo "Coverage limits: ~1,200-word prompts and the small SSE stub prove transport and body handling, not near-context-limit tokenization or sustained socket backpressure."
    echo "Accounting assumptions: expected call cost 0.000035 (25 in / 50 out at the registered prices); cache hits free; cancelled streams ESTIMATED; aborted sync calls OBSERVED once."
    echo "Gates: cohort coverage, non-cancel success, store agreement, load, drain, telemetry coverage, per-cohort p99, per-replica heap floor growth and headroom, per-replica restart/counter-reset/failure-counter stability; then capture COMPLETE and reconciliation RECONCILED."
  } > "$E/PROFILE.txt"
  say "$name START ($minutes min)"
  # Evidence capacity, checked before the load rather than discovered after it: the reconciler keeps every run row
  # (RECONCILE_MAX_ROWS, above the ~4.4 million a six-hour stage makes) and its heap is sized from the measured
  # two-hour footprint (RECONCILE_HEAP); disk for the captures is checked by the driver's own preflight below.
  # The driver runs in its own session: setsid makes the child a session and group leader, so pgid == pid.
  EVIDENCE="$E" RPS="$RPS" WARMUP_MIN="$WARMUP_MIN" SOAK_MIN="$minutes" PROJECT=soak SOAK_MIX="$MIX" \
    RECONCILE_MAX_ROWS="${RECONCILE_MAX_ROWS:-8000000}" RECONCILE_HEAP="${RECONCILE_HEAP:-12g}" \
    setsid flock -n "$LOCK" ${STAGE_CMD:-./run-soak.sh} > "$E/driver.log" 2>&1 &
  pid=$!
  sleep 1
  pgid="$(ps -o pgid= -p "$pid" 2>/dev/null | tr -d ' ')"
  if [ -z "$pgid" ] && ! grep -q '^TERMINAL' "$E/status" 2>/dev/null; then
    wait "$pid" 2>/dev/null; rc=$?
    say "$name END rc=$rc NO TERMINAL LINE - the driver left within a second of launch (exit $rc)"
    say "SEQUENCE DEAD $name"; return 2
  fi
  if [ -n "$pgid" ] && [ "$pgid" != "$pid" ]; then
    say "$name: the driver's process group ($pgid) is not its pid ($pid); refusing to run what cannot be stopped as one"
    stop_group "$pgid" "$name: group identity mismatch"; wait "$pid" 2>/dev/null
    say "SEQUENCE DEAD $name"; return 2
  fi
  say "$name: driver pid $pid, session/process group $pgid verified"
  deadline=$(( $(date +%s) + (WARMUP_MIN + minutes + GRACE_MIN) * 60 ))
  last_size=-1
  while kill -0 "$pid" 2>/dev/null; do
    sleep "$WATCH_SECONDS"
    size=$(stat -c %s "$E/client-outcomes.csv" 2>/dev/null || echo 0)
    echo "$(stamp) $name: driver $pid alive; status='$(tail -1 "$E/status" 2>/dev/null)'; outcomes ${size}B; load $(cut -d' ' -f1-3 /proc/loadavg)" >> "$WATCH"
    if grep -q '^SOAK ' "$E/status" 2>/dev/null && ! grep -q '^TERMINAL' "$E/status" 2>/dev/null; then
      if [ "$size" = "$last_size" ] && [ "$size" != 0 ] && ! grep -q 'SOAK RESULT' "$E/soak.log" 2>/dev/null; then
        stop_group "$pid" "$name STALLED: no client-outcome growth in $WATCH_SECONDS s"; stopped=stalled
        break
      fi
    fi
    last_size=$size
    if [ "$(date +%s)" -gt "$deadline" ]; then
      stop_group "$pid" "$name OVERRAN its deadline"; stopped=deadline
      break
    fi
  done
  wait "$pid" 2>/dev/null; rc=$?
  local terminal; terminal="$(grep -m1 '^TERMINAL' "$E/status" 2>/dev/null)"
  if [ -n "$stopped" ]; then
    say "$name END rc=$rc stopped by the watchdog ($stopped); terminal line: ${terminal:-none} (evidence kept in $E)"
    say "SEQUENCE DEAD $name"
    return 2
  fi
  if [ -z "$terminal" ]; then
    say "$name END rc=$rc NO TERMINAL LINE - the driver died or was stopped without a verdict"
    say "SEQUENCE DEAD $name"
    return 2
  fi
  say "$name END rc=$rc ${terminal:0:220}"
  case "$terminal" in
    "TERMINAL PASS"*)
      if [ "$rc" != 0 ]; then
        say "$name: the driver exited $rc beside a PASS line - the two disagree, and a disagreement is not a pass"
        say "SEQUENCE FAIL $name"; return 1
      fi
      return 0 ;;
    *) say "SEQUENCE FAIL $name"; return 1 ;;
  esac
}

flock -n "$LOCK" true || { say "SEQUENCE DEAD launch: the host lock is held"; exit 2; }
[ "$(docker ps -q | wc -l)" = 0 ] || { say "SEQUENCE DEAD launch: containers are running"; exit 2; }
# Preflight on evidence capacity for the whole sequence (about 4.4 million requests in the six-hour stage): the
# two-hour run retained 3.5 GB, most of it gateway logs, so 25 GB free is a wide margin; the reconciler heap must fit.
free_gb=$(df --output=avail -BG "$ROOT" | tail -1 | tr -dc 0-9)
mem_gb=$(free -g | awk '/^Mem:/ {print $7}')
say "preflight: ${free_gb} GB free on the evidence disk, ${mem_gb} GB memory available, reconciler heap ${RECONCILE_HEAP:-12g}, row cap ${RECONCILE_MAX_ROWS:-8000000}"
[ "$free_gb" -ge 25 ] || { say "SEQUENCE DEAD launch: less than 25 GB free for evidence"; exit 2; }
[ "$mem_gb" -ge 16 ] || { say "SEQUENCE DEAD launch: less than 16 GB memory available for the reconciler heap"; exit 2; }
stage validation-1h "$VALIDATION_MIN" || exit $?
sleep "$BETWEEN_S"
stage soak-6h "$SOAK_MIN" || exit $?
say "SEQUENCE PASS"
