#!/usr/bin/env bash
# Two-replica soak driver: infra, two pinned gateway JVMs, the open-loop harness, evidence, cleanup - with ONE terminal
# status line and an exit code that is the verdict (review of the 15 September soak, whose driver wrote DONE after a
# failed harness and whose waiter could not see the status the run actually ended in).
#
# CONTRACT
#   $EVIDENCE/status  gets progress lines, then exactly one final line:  TERMINAL <PASS|FAIL|ERROR> rc=<n> <reason>
#   exit code         0 only for PASS. 1 = the harness failed a gate; 2 = the harness aborted; 3 = the harness hit its
#                     own deadline; 124 = this driver's timeout killed it; anything else = the driver failed.
#   A waiter polls:   until grep -q '^TERMINAL ' "$EVIDENCE/status"; do sleep 30; done
#   Evidence (logs, GC logs, journals, harness output) is collected on EVERY path, and nothing is left running.
#
# WHAT RUNS WHERE (record exactly this; do not describe a container generator): the harness is a host JVM run by Maven
# under taskset; gateways are host JVMs under taskset; PostgreSQL, Redis and WireMock are containers with cpusets.
# Pinning separates schedulers, not hardware: on a shared-vCPU cloud plan memory, storage, the kernel and the physical
# cores stay shared.
#
# KNOBS (env): RPS (200) WARMUP_MIN (5) SOAK_MIN (240) JOURNAL (on) OTEL_ENABLED (false) PROJECT (soak)
#              CPUS_HARNESS (0-3) CPUS_A (4-7) CPUS_B (8-11) CPUS_PG (12-13) CPUS_REDIS (14) CPUS_WIREMOCK (15)
#              EVIDENCE (required: an empty directory for this run)
set -uo pipefail

cd "$(dirname "$0")"
: "${EVIDENCE:?set EVIDENCE to the evidence directory for this run}"
RPS="${RPS:-200}"; WARMUP_MIN="${WARMUP_MIN:-5}"; SOAK_MIN="${SOAK_MIN:-240}"
JOURNAL="${JOURNAL:-on}"; OTEL_ENABLED="${OTEL_ENABLED:-false}"; PROJECT="${PROJECT:-soak}"
CPUS_HARNESS="${CPUS_HARNESS:-0-3}"; CPUS_A="${CPUS_A:-4-7}"; CPUS_B="${CPUS_B:-8-11}"
CPUS_PG="${CPUS_PG:-12-13}"; CPUS_REDIS="${CPUS_REDIS:-14}"; CPUS_WIREMOCK="${CPUS_WIREMOCK:-15}"
mkdir -p "$EVIDENCE"
STATUS="$EVIDENCE/status"
: > "$STATUS"

stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$STATUS"; }
terminal_written=0
terminal() {   # terminal <PASS|FAIL|ERROR> <rc> <reason>
  [ "$terminal_written" = 1 ] && return
  terminal_written=1
  echo "TERMINAL $1 rc=$2 $3 $(stamp)" | tee -a "$STATUS"
}

collect() {
  cp -a out "$EVIDENCE/out" 2>/dev/null || true
  docker stats --no-stream > "$EVIDENCE/docker-stats-end.txt" 2>&1 || true
  docker compose -p "$PROJECT" logs --no-color > "$EVIDENCE/infra.log" 2>&1 || true
}

cleanup() {
  ./stop-gateways.sh > /dev/null 2>&1 || true
  docker compose -p "$PROJECT" down > "$EVIDENCE/infra-down.log" 2>&1 || true
  local left
  left="$(pgrep -f 'gateway-.*\.jar|dev.pointsman.loadtest' | tr '\n' ' ')"
  echo "left running after cleanup: ${left:-nothing}" >> "$EVIDENCE/facts.txt"
}

on_exit() {
  local rc=$?
  if [ "$terminal_written" = 0 ]; then
    terminal ERROR "$rc" "driver stopped before a verdict (last step: $(tail -1 "$STATUS" | cut -d' ' -f1))"
  fi
  collect
  cleanup
}
trap on_exit EXIT
trap 'exit 130' INT TERM

{
  echo "started=$(stamp)"
  echo "source=$(cat ../source-commit.txt 2>/dev/null || git -C .. rev-parse --short HEAD 2>/dev/null || echo unknown)"
  lscpu 2>/dev/null | grep -E '^(Model name|CPU\(s\)|Thread|Hypervisor vendor|Virtualization type)'
  free -g 2>/dev/null | sed -n 2p
  java -version 2>&1 | head -1
  echo "arm: RPS=$RPS total alternating gateways, WARMUP_MIN=$WARMUP_MIN SOAK_MIN=$SOAK_MIN, journal=$JOURNAL (one directory per replica), otel=$OTEL_ENABLED"
  echo "placement: harness host JVM (Maven exec) taskset $CPUS_HARNESS; gateway :8080 host JVM taskset $CPUS_A; gateway :8081 host JVM taskset $CPUS_B; containers postgres $CPUS_PG, redis $CPUS_REDIS, wiremock $CPUS_WIREMOCK"
} > "$EVIDENCE/facts.txt"

step INFRA
docker compose -p "$PROJECT" up -d > "$EVIDENCE/infra-up.log" 2>&1 || { terminal ERROR 10 "infra did not start"; exit 10; }
for _ in $(seq 1 60); do
  docker exec "$PROJECT-postgres-1" pg_isready -U postgres > /dev/null 2>&1 \
    && docker exec "$PROJECT-redis-1" redis-cli ping 2>/dev/null | grep -q PONG && break
  sleep 1
done
docker update --cpuset-cpus "$CPUS_PG" "$PROJECT-postgres-1" > /dev/null \
  && docker update --cpuset-cpus "$CPUS_REDIS" "$PROJECT-redis-1" > /dev/null \
  && docker update --cpuset-cpus "$CPUS_WIREMOCK" "$PROJECT-wiremock-1" > /dev/null \
  || { terminal ERROR 11 "container pinning failed"; exit 11; }

step GATEWAYS
JOURNAL="$JOURNAL" OTEL_ENABLED="$OTEL_ENABLED" ./run-gateways.sh > "$EVIDENCE/run-gateways.log" 2>&1 \
  || { terminal ERROR 12 "gateways did not start"; exit 12; }
PA="$(sed -n 1p .gateway-pids)"; PB="$(sed -n 2p .gateway-pids)"
taskset -a -p -c "$CPUS_A" "$PA" > "$EVIDENCE/taskset-8080.txt" && taskset -a -p -c "$CPUS_B" "$PB" > "$EVIDENCE/taskset-8081.txt" \
  || { terminal ERROR 13 "gateway pinning failed"; exit 13; }
echo "gateway threads pinned: $(grep -c 'new affinity' "$EVIDENCE/taskset-8080.txt") / $(grep -c 'new affinity' "$EVIDENCE/taskset-8081.txt")" >> "$EVIDENCE/facts.txt"

step SOAK
# The driver's own ceiling sits past the harness's deadline, so the harness normally reports its own (exit 3).
DRIVER_LIMIT_MIN=$((WARMUP_MIN + SOAK_MIN + 40))
RPS="$RPS" WARMUP_MIN="$WARMUP_MIN" SOAK_MIN="$SOAK_MIN" REPEAT_PCT=0 \
  timeout --kill-after=60 "${DRIVER_LIMIT_MIN}m" taskset -c "$CPUS_HARNESS" \
  mvn --no-transfer-progress -q compile exec:java > "$EVIDENCE/soak.log" 2>&1
rc=$?
# The reason lines are read into plain variables first: command substitutions with quoted patterns inside case arms
# are where this script's first version failed to parse.
fail_reason="$(grep -m1 -E 'VERDICT: FAIL|<- ' "$EVIDENCE/soak.log" | sed -e 's/^.*[]] //')"
abort_reason="$(grep -m1 'SOAK ABORTED' "$EVIDENCE/soak.log" | sed -e 's/^.*[]] //')"
case "$rc" in
  0)   terminal PASS 0 "all gates passed" ;;
  1)   terminal FAIL 1 "$fail_reason" ;;
  2)   terminal FAIL 2 "harness aborted: $abort_reason" ;;
  3)   terminal FAIL 3 "harness deadline exceeded" ;;
  124) terminal FAIL 124 "driver timeout after ${DRIVER_LIMIT_MIN} min" ;;
  *)   terminal FAIL "$rc" "harness exited $rc" ;;
esac
exit "$rc"
