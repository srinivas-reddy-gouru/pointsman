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
# Nothing here injects faults; faults are qualified by run-fault.sh, separately.
#
# Usage: ./run-endurance.sh <evidence root>   (knobs: MIX, RPS, VALIDATION_MIN (60), SOAK_MIN (360), WARMUP_MIN (5))
set -uo pipefail
cd "$(dirname "$0")"
ROOT="${1:?evidence root}"
MIX="${MIX:-sync=45,hit=15,sse=20,sse_slow=5,sse_cancel=5,sync_cancel=5,large=5}"
RPS="${RPS:-200}"; WARMUP_MIN="${WARMUP_MIN:-5}"; VALIDATION_MIN="${VALIDATION_MIN:-60}"; SOAK_MIN="${SOAK_MIN:-360}"
WATCH_SECONDS="${WATCH_SECONDS:-300}"
LOCK=/var/lock/pointsman-fault.lock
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

stage() {   # stage <name> <measured minutes>
  local name=$1 minutes=$2 E="$ROOT/$1" pid rc last_size size deadline
  mkdir -p "$E"; echo "$E" > /srv/pointsman-testing/CURRENT_RUN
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
  EVIDENCE="$E" RPS="$RPS" WARMUP_MIN="$WARMUP_MIN" SOAK_MIN="$minutes" PROJECT=soak SOAK_MIX="$MIX" \
    RECONCILE_MAX_ROWS="${RECONCILE_MAX_ROWS:-8000000}" RECONCILE_HEAP="${RECONCILE_HEAP:-12g}" \
    flock -n "$LOCK" ./run-soak.sh > "$E/driver.log" 2>&1 &
  pid=$!
  deadline=$(( $(date +%s) + (WARMUP_MIN + minutes + 40) * 60 ))
  last_size=-1
  while kill -0 "$pid" 2>/dev/null; do
    sleep "$WATCH_SECONDS"
    size=$(stat -c %s "$E/client-outcomes.csv" 2>/dev/null || echo 0)
    echo "$(stamp) $name: driver $pid alive; status='$(tail -1 "$E/status" 2>/dev/null)'; outcomes ${size}B; load $(cut -d' ' -f1-3 /proc/loadavg)" >> "$WATCH"
    if grep -q '^SOAK ' "$E/status" 2>/dev/null && ! grep -q '^TERMINAL' "$E/status" 2>/dev/null; then
      if [ "$size" = "$last_size" ] && [ "$size" != 0 ] && ! grep -q 'SOAK RESULT' "$E/soak.log" 2>/dev/null; then
        say "$name STALLED: no client-outcome growth in $WATCH_SECONDS s; stopping the driver's process group"
        kill -TERM -- "-$pid" 2>/dev/null; sleep 30; kill -KILL -- "-$pid" 2>/dev/null
        break
      fi
    fi
    last_size=$size
    if [ "$(date +%s)" -gt "$deadline" ]; then
      say "$name OVERRAN its deadline; stopping the driver's process group"
      kill -TERM -- "-$pid" 2>/dev/null; sleep 30; kill -KILL -- "-$pid" 2>/dev/null
      break
    fi
  done
  wait "$pid" 2>/dev/null; rc=$?
  local terminal; terminal="$(grep -m1 '^TERMINAL' "$E/status" 2>/dev/null)"
  if [ -z "$terminal" ]; then
    say "$name END rc=$rc NO TERMINAL LINE - the driver died or was stopped without a verdict"
    say "SEQUENCE DEAD $name"
    return 2
  fi
  say "$name END rc=$rc ${terminal:0:220}"
  case "$terminal" in "TERMINAL PASS"*) return 0 ;; *) say "SEQUENCE FAIL $name"; return 1 ;; esac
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
sleep 60
stage soak-6h "$SOAK_MIN" || exit $?
say "SEQUENCE PASS"
