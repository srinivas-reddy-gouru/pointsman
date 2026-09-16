#!/usr/bin/env bash
# Two-replica soak driver: infra, two pinned gateway JVMs, the open-loop harness, evidence, verified cleanup - and ONE
# terminal status line, published LAST.
#
# CONTRACT
#   $EVIDENCE/status  gets progress lines, then exactly one final line:  TERMINAL <PASS|FAIL|ERROR> rc=<n> <reason>
#                     It is written only AFTER evidence is collected and cleanup is verified (review of 08a20a75: a
#                     waiter must never see PASS while cleanup is unfinished or failing).
#   exit code         0 only for PASS. 1 = the harness failed a gate; 2 = the harness aborted; 3 = the harness hit its
#                     deadline; 124 = this driver's timeout; 10-14 = the driver could not set up; 15 = cleanup failed
#                     (this overrides any run verdict, which the reason still reports); 16 = the store checks never
#                     passed, so no load was sent.
#   A waiter polls:   until grep -q '^TERMINAL ' "$EVIDENCE/status"; do sleep 30; done
#   This run's processes are identified by what it recorded - the harness process group and the gateway PIDs - never by
#   a machine-wide name match.
#
# WHAT RUNS WHERE (record exactly this): the harness is a host JVM run by Maven under taskset in its own process group;
# gateways are host JVMs under taskset; PostgreSQL, Redis and the provider fixture are containers with cpusets. Pinning
# separates schedulers, not hardware: on a shared-vCPU plan memory, storage, the kernel and the physical cores are shared.
#
# FIXTURE: docker-compose.yml plus $FIXTURE_OVERRIDE (default soak-fixture.compose.yml, fixture version 2). Prove the
# fixture with run-fixture-capacity.sh before relying on a gateway run.
#
# KNOBS (env): RPS (200) WARMUP_MIN (5) SOAK_MIN (240) JOURNAL (on) OTEL_ENABLED (false) PROJECT (soak)
#              CPUS_HARNESS (0-2) CPUS_COUNTER_REDIS (3) CPUS_A (4-7) CPUS_B (8-11) CPUS_PG (12-13) CPUS_REDIS (14)
#              CPUS_WIREMOCK (15) FIXTURE_OVERRIDE (soak-fixture.compose.yml) SAMPLE_SECONDS (5)
#              STORES_OVERRIDE (soak-stores.compose.yml; "none" = the single shared Redis of every run before 15 September)
#              CACHE_MAX_DOCUMENTS (200000) CACHE_REDIS_MAXMEMORY (2gb)
#
# STORES (15 September four-hour soak: the semantic cache and the budget counters shared one Redis, the cache index grew
# to 2.3 million documents, that Redis ran out of CPU and both gateways stalled): by default the counters run on a
# dedicated Redis (noeviction, AOF, fence ACL) and the cache on its own memory-bounded one. Both store checks are
# enforced, and no load is sent until both gateways report them passing (exit 16 otherwise).
#              EVIDENCE (required: an empty directory for this run)
#              DRILL_SKIP_GATEWAY_STOP (drill only: 1 leaves the gateways running so cleanup verification must fail)
set -uo pipefail

cd "$(dirname "$0")"
: "${EVIDENCE:?set EVIDENCE to the evidence directory for this run}"
RPS="${RPS:-200}"; WARMUP_MIN="${WARMUP_MIN:-5}"; SOAK_MIN="${SOAK_MIN:-240}"
JOURNAL="${JOURNAL:-on}"; OTEL_ENABLED="${OTEL_ENABLED:-false}"; PROJECT="${PROJECT:-soak}"
CPUS_HARNESS="${CPUS_HARNESS:-0-2}"; CPUS_COUNTER_REDIS="${CPUS_COUNTER_REDIS:-3}"; CPUS_A="${CPUS_A:-4-7}"; CPUS_B="${CPUS_B:-8-11}"
STORES_OVERRIDE="${STORES_OVERRIDE:-soak-stores.compose.yml}"; CACHE_MAX_DOCUMENTS="${CACHE_MAX_DOCUMENTS:-200000}"
CACHE_REDIS_MAXMEMORY="${CACHE_REDIS_MAXMEMORY:-2gb}"
if [ "$STORES_OVERRIDE" != none ]; then
  STORE_ENV=(COUNTER_REDIS_PORT=6381 BUDGET_STORE_CHECKS=enforce CACHE_STORE_CHECKS=enforce CACHE_MAX_DOCUMENTS="$CACHE_MAX_DOCUMENTS")
  HARNESS_REDIS_URI="redis://localhost:6381"
else
  STORE_ENV=()
  HARNESS_REDIS_URI="redis://localhost:6380"
fi
CPUS_PG="${CPUS_PG:-12-13}"; CPUS_REDIS="${CPUS_REDIS:-14}"; CPUS_WIREMOCK="${CPUS_WIREMOCK:-15}"
FIXTURE_OVERRIDE="${FIXTURE_OVERRIDE:-soak-fixture.compose.yml}"; SAMPLE_SECONDS="${SAMPLE_SECONDS:-5}"
mkdir -p "$EVIDENCE"
STATUS="$EVIDENCE/status"
: > "$STATUS"
rm -f .gateway-pids

stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$STATUS"; }
compose_files=(-f docker-compose.yml -f "$FIXTURE_OVERRIDE")
if [ "$STORES_OVERRIDE" != none ]; then compose_files+=(-f "$STORES_OVERRIDE"); fi
compose() { CACHE_REDIS_MAXMEMORY="$CACHE_REDIS_MAXMEMORY" docker compose -p "$PROJECT" "${compose_files[@]}" "$@"; }

verdict_word=""; verdict_rc=""; verdict_reason=""
set_verdict() {   # the first verdict stands; cleanup may later override it with ERROR 15
  if [ -z "$verdict_word" ]; then verdict_word="$1"; verdict_rc="$2"; verdict_reason="$3"; fi
}
HARNESS_PGID=""; SAMPLER_PID=""; finished=0; reconcile_problem=""; retention_problem=""

alive() { [ -n "$1" ] && [ -d "/proc/$1" ]; }
group_alive() { [ -n "$1" ] && pgrep -g "$1" > /dev/null 2>&1; }

# Stop exactly this run's processes and print whatever is still alive afterwards (empty = clean).
stop_run() {
  local gateways="" p left=""
  if [ -f .gateway-pids ]; then gateways="$(tr '\n' ' ' < .gateway-pids)"; fi
  if alive "$SAMPLER_PID"; then kill "$SAMPLER_PID" 2>/dev/null; fi
  if group_alive "$HARNESS_PGID"; then kill -TERM -- "-$HARNESS_PGID" 2>/dev/null; fi
  if [ "${DRILL_SKIP_GATEWAY_STOP:-0}" != 1 ]; then
    for p in $gateways; do alive "$p" && kill "$p" 2>/dev/null; done
  fi
  for _ in $(seq 1 30); do
    left=""
    group_alive "$HARNESS_PGID" && left="$left harness-group:$HARNESS_PGID"
    if [ "${DRILL_SKIP_GATEWAY_STOP:-0}" != 1 ]; then
      for p in $gateways; do alive "$p" && left="$left gateway:$p"; done
    fi
    [ -z "$left" ] && break
    sleep 1
  done
  if [ -n "$left" ]; then   # past the grace period: force, then look again
    group_alive "$HARNESS_PGID" && kill -KILL -- "-$HARNESS_PGID" 2>/dev/null
    if [ "${DRILL_SKIP_GATEWAY_STOP:-0}" != 1 ]; then
      for p in $gateways; do alive "$p" && kill -KILL "$p" 2>/dev/null; done
    fi
    sleep 2
  fi
  left=""
  group_alive "$HARNESS_PGID" && left="$left harness-group:$HARNESS_PGID"
  for p in $gateways; do alive "$p" && left="$left gateway:$p"; done
  echo "$left"
}

summarize_latency() {   # the gateway's own audit latency_ms per replica, as logged
  local f
  for f in "$EVIDENCE"/out/gateway-808*.log; do
    [ -f "$f" ] || continue
    grep -o 'event=llm_response .*latency_ms=[0-9]*' "$f" | grep -o '[0-9]*$' | sort -n | awk -v name="$(basename "$f")" \
      '{a[NR]=$1} END { if (NR) printf "%s n=%d p50=%d p90=%d p99=%d max=%d ms\n", name, NR, a[int(NR*0.5)+1], a[int(NR*0.9)+1], a[int(NR*0.99)+1], a[NR]; else printf "%s n=0\n", name }'
  done > "$EVIDENCE/gateway-latency.txt"
}

# THE DATABASE MUST BE RETAINED BEFORE IT IS DESTROYED.
#
# The soak wrote its client side (SoakScenario.OutcomeLog) and then tore the stores down, so the other half of
# every join went with the tmpfs container - which is exactly why the 16 September +178 and the 252-row
# difference could never be resolved. Retaining one side of a join is not retaining evidence.
#
# This profile keeps NO provider receipts: the soak runs fixture version 2 with --no-request-journal, because
# journalling millions of requests would become its own memory soak. That is a DECLARED limit, stated here and
# in facts.txt before the run rather than discovered afterwards, and the reconciliation runs with receipts not
# required so it reports the category as uncaptured instead of failing the run for it. What that costs: this
# profile cannot answer "which physical attempts did the provider actually receive" - only the fault profile can.
capture_evidence() {
  local d="$EVIDENCE/capture" failed=""
  mkdir -p "$d"
  compose exec -T postgres pg_dump -U postgres -d pointsman -Fc > "$d/pointsman.dump" 2>"$d/pg_dump.err" \
    || failed="$failed pg_dump;"
  [ -s "$d/pointsman.dump" ] && (cd "$d" && sha256sum pointsman.dump > pointsman.dump.sha256)
  for t in usage_events provider_dispatches budget_trust budget_counter_init; do
    compose exec -T postgres psql -U postgres -d pointsman -At -F',' \
      -c "copy (select * from $t) to stdout with (format csv, header true)" > "$d/$t.csv" 2>>"$d/psql.err" \
      || failed="$failed $t;"
    echo "  $t: $(( $(wc -l < "$d/$t.csv" 2>/dev/null || echo 1) - 1 )) rows" >> "$d/manifest.txt"
  done
  # Per-replica journal contents AND manifests. finish() copies out/ wholesale, but that happens after this and
  # names nothing: the reconciler needs the records under a known path to parse their contents.
  for port in 8080 8081; do
    local jd="out/journal-$port"
    { echo "journal-$port: $( [ -d "$jd" ] && ls -A "$jd" | wc -l || echo "ABSENT") entries"
      [ -d "$jd" ] && ls -la "$jd"; } > "$d/journal-$port.manifest" 2>&1 || failed="$failed journal-$port;"
    [ -d "$jd" ] && cp -a "$jd" "$d/journal-$port" 2>/dev/null
  done
  # STORES_OVERRIDE=none is the pre-15-September shape: one shared Redis, no counter container at all. Without
  # this guard every such run would record a retention failure for a container that was never meant to exist -
  # a phantom failure is as corrosive as a missed one, because it teaches the reader to ignore the line.
  if [ "$STORES_OVERRIDE" != none ]; then
    docker exec "$PROJECT-redis-counter-1" redis-cli --scan --pattern 'pointsman*' > "$d/counter-keys.txt" 2>&1 \
      || failed="$failed counter-keys;"
  else
    echo "counter keys: NOT CAPTURED (STORES_OVERRIDE=none, there is no separate counter Redis)" >> "$d/manifest.txt"
  fi
  echo "provider receipts: NOT CAPTURED BY THIS PROFILE (fixture v2 runs --no-request-journal) - a declared limit, not a count of zero" \
    >> "$d/manifest.txt"
  chmod -R go-rwx "$d" 2>/dev/null
  if [ -n "$failed" ]; then
    echo "EVIDENCE RETENTION INCOMPLETE:$failed" >> "$EVIDENCE/facts.txt"
    echo "evidence retention incomplete:$failed" | tee -a "$STATUS"
    retention_problem="evidence retention incomplete:$failed"
  else
    echo "evidence captured before teardown: $(du -sh "$d" 2>/dev/null | cut -f1)" >> "$EVIDENCE/facts.txt"
  fi
}

# Reconciliation, scoped to this run. Receipts are NOT required for this profile (see capture_evidence), so a
# missing receipt file is reported as an uncaptured category rather than failing the run - but a rule violation
# or an incomplete input still fails it, because a soak whose accounting cannot be reconciled has not qualified
# however clean its traffic looked.
reconcile_evidence() {
  local rc=0 since=""
  since="$(sed -n 's/^started=\(.*\)Z$/\1/p' "$EVIDENCE/facts.txt" 2>/dev/null | head -1 | tr 'T' ' ')"
  RECONCILE_REQUIRE_RECEIPTS=0 RECONCILE_SINCE="$since" \
    ./reconcile.sh "$EVIDENCE" > "$EVIDENCE/reconcile.log" 2>&1 || rc=$?
  echo "reconciliation scope: ${since:-UNSCOPED (no started= line found)}" >> "$EVIDENCE/facts.txt"
  echo "reconciliation rc=$rc" >> "$EVIDENCE/facts.txt"
  case "$rc" in
    0)  ;;
    30) reconcile_problem="reconciliation found rule violations (see reconciliation.txt);" ;;
    31) reconcile_problem="reconciliation ran on incomplete inputs (see reconciliation.txt);" ;;
    *)  reconcile_problem="the reconciler did not reach a verdict, rc=$rc (see reconcile.log);" ;;
  esac
}

# Evidence, verified cleanup, then the one terminal line. Runs once, on every path.
finish() {
  [ "$finished" = 1 ] && return
  finished=1
  local problem="" left remaining
  left="$(stop_run)"
  [ -n "$left" ] && problem="$problem processes still running:$left;"
  capture_evidence
  reconcile_evidence
  compose logs --no-color > "$EVIDENCE/infra.log" 2>&1 || true
  docker stats --no-stream > "$EVIDENCE/docker-stats-end.txt" 2>&1 || true
  cp -a out "$EVIDENCE/out" 2>/dev/null || true
  if ! compose down > "$EVIDENCE/infra-down.log" 2>&1; then problem="$problem compose down failed;"; fi
  remaining="$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT" | tr '\n' ' ')"
  [ -n "${remaining// /}" ] && problem="$problem containers remain: $remaining;"
  summarize_latency
  echo "cleanup verified: ${problem:-yes}" >> "$EVIDENCE/facts.txt"
  # Accounting and retention first: a PASS on traffic whose evidence was lost, or whose accounting cannot be
  # reconciled, is the claim this retention work exists to refuse.
  if [ -n "${retention_problem:-}" ] || [ -n "${reconcile_problem:-}" ]; then
    local was_r="$verdict_word rc=$verdict_rc $verdict_reason"
    verdict_word=FAIL; verdict_rc=21
    verdict_reason="${retention_problem:-}${reconcile_problem:-} (traffic verdict was: $was_r)"
  fi
  if [ -n "$problem" ]; then
    local was="$verdict_word rc=$verdict_rc $verdict_reason"
    verdict_word=ERROR; verdict_rc=15; verdict_reason="cleanup failed:$problem (run verdict was: $was)"
  fi
  echo "TERMINAL $verdict_word rc=$verdict_rc $verdict_reason $(stamp)" | tee -a "$STATUS"
}

on_exit() {
  local rc=$?
  if [ "$finished" = 0 ]; then
    set_verdict ERROR "$rc" "driver stopped before a verdict (last step: $(tail -1 "$STATUS" | cut -d' ' -f1))"
    finish
    exit "$verdict_rc"
  fi
}
trap on_exit EXIT
trap 'exit 130' INT TERM

fail_setup() { set_verdict ERROR "$1" "$2"; finish; exit "$verdict_rc"; }

{
  echo "started=$(stamp)"
  echo "source=$(cat ../source-commit.txt 2>/dev/null || git -C .. rev-parse --short HEAD 2>/dev/null || echo unknown)"
  lscpu 2>/dev/null | grep -E '^(Model name|CPU\(s\)|Thread|Hypervisor vendor|Virtualization type)'
  free -g 2>/dev/null | sed -n 2p
  java -version 2>&1 | head -1
  echo "arm: RPS=$RPS total alternating gateways, WARMUP_MIN=$WARMUP_MIN SOAK_MIN=$SOAK_MIN, journal=$JOURNAL (one directory per replica), otel=$OTEL_ENABLED"
  echo "fixture: docker-compose.yml + $FIXTURE_OVERRIDE ($(grep -m1 -o 'VERSION [0-9]*' "$FIXTURE_OVERRIDE" 2>/dev/null || echo 'no version line'))"
  echo "placement: harness host JVM (Maven exec, own process group) taskset $CPUS_HARNESS; gateway :8080 host JVM taskset $CPUS_A; gateway :8081 host JVM taskset $CPUS_B; containers postgres $CPUS_PG, redis $CPUS_REDIS, wiremock $CPUS_WIREMOCK"
  if [ "$STORES_OVERRIDE" != none ]; then
    echo "stores: $STORES_OVERRIDE ($(grep -m1 -o 'VERSION [0-9]*' "$STORES_OVERRIDE" 2>/dev/null || echo 'no version line')); counter Redis :6381 taskset $CPUS_COUNTER_REDIS (noeviction, AOF, fence ACL); cache Redis :6380 maxmemory $CACHE_REDIS_MAXMEMORY allkeys-lru; budget store checks enforce; cache L2 store checks enforce, max-documents $CACHE_MAX_DOCUMENTS"
  else
    echo "stores: one shared Redis :6380 for cache and counters (STORES_OVERRIDE=none)"
  fi
} > "$EVIDENCE/facts.txt"

step INFRA
compose up -d > "$EVIDENCE/infra-up.log" 2>&1 || fail_setup 10 "infra did not start"
for _ in $(seq 1 60); do
  docker exec "$PROJECT-postgres-1" pg_isready -U postgres > /dev/null 2>&1 \
    && docker exec "$PROJECT-redis-1" redis-cli ping 2>/dev/null | grep -q PONG \
    && { [ "$STORES_OVERRIDE" = none ] || docker exec "$PROJECT-redis-counter-1" redis-cli ping 2>/dev/null | grep -q PONG; } \
    && break
  sleep 1
done
docker update --cpuset-cpus "$CPUS_PG" "$PROJECT-postgres-1" > /dev/null \
  && docker update --cpuset-cpus "$CPUS_REDIS" "$PROJECT-redis-1" > /dev/null \
  && docker update --cpuset-cpus "$CPUS_WIREMOCK" "$PROJECT-wiremock-1" > /dev/null \
  && { [ "$STORES_OVERRIDE" = none ] || docker update --cpuset-cpus "$CPUS_COUNTER_REDIS" "$PROJECT-redis-counter-1" > /dev/null; } \
  || fail_setup 11 "container pinning failed"

step GATEWAYS
# A journal left by an earlier run belongs to that run's database: replayed into this run's fresh one it would add rows
# nobody sent (15 September replay-capacity arms). Keep it as evidence of the earlier run, never as input to this one.
for stale in out/journal-*; do
  [ -d "$stale" ] || continue
  echo "stale journal moved aside: $stale ($(find "$stale" -type f \( -name '*.json' -o -name '*.intent' \) | wc -l) records)" >> "$EVIDENCE/facts.txt"
  mv "$stale" "$EVIDENCE/stale-$(basename "$stale")" || fail_setup 12 "could not move the stale journal $stale aside"
done
env "${STORE_ENV[@]}" JOURNAL="$JOURNAL" OTEL_ENABLED="$OTEL_ENABLED" ./run-gateways.sh > "$EVIDENCE/run-gateways.log" 2>&1 \
  || fail_setup 12 "gateways did not start"
PA="$(sed -n 1p .gateway-pids)"; PB="$(sed -n 2p .gateway-pids)"
taskset -a -p -c "$CPUS_A" "$PA" > "$EVIDENCE/taskset-8080.txt" && taskset -a -p -c "$CPUS_B" "$PB" > "$EVIDENCE/taskset-8081.txt" \
  || fail_setup 13 "gateway pinning failed"
echo "gateway pids: $PA $PB; threads pinned: $(grep -c 'new affinity' "$EVIDENCE/taskset-8080.txt") / $(grep -c 'new affinity' "$EVIDENCE/taskset-8081.txt")" >> "$EVIDENCE/facts.txt"

if [ "$STORES_OVERRIDE" != none ]; then
  step STORES
  # Enforced store checks never stop a gateway from booting: a failing counter Redis refuses every budgeted request and
  # a failing cache Redis stops L2 writes, both silently from a load test's point of view. So no load until both gateways
  # say, in their own health, that both checks pass and cache writes are admitted.
  stores_ok=0
  for _ in $(seq 1 90); do
    all=1
    for port in 8080 8081; do
      curl -s -m 5 "http://localhost:$port/actuator/health" > "$EVIDENCE/health-stores-$port.json" 2>/dev/null || all=0
      jq -e '.components.budgetStoreChecks.details.passing == true
             and .components.l2WriteAdmission.details.storeChecksPassing == true
             and .components.l2WriteAdmission.details.writesAdmitted == true' \
        "$EVIDENCE/health-stores-$port.json" > /dev/null 2>&1 || all=0
    done
    if [ "$all" = 1 ]; then stores_ok=1; break; fi
    sleep 2
  done
  stores_detail="$(jq -c '[.components.budgetStoreChecks.details, .components.l2WriteAdmission.details]' "$EVIDENCE/health-stores-8080.json" 2>/dev/null | cut -c1-400)"
  [ "$stores_ok" = 1 ] || fail_setup 16 "store checks not passing after 180 s: $stores_detail"
  echo "store checks passing on both gateways: $stores_detail" >> "$EVIDENCE/facts.txt"
fi

step COMPILE
# The harness compiles as its own step: a compile failure is a driver ERROR before any load.
mvn --no-transfer-progress -q compile > "$EVIDENCE/harness-compile.log" 2>&1 \
  || fail_setup 14 "harness did not compile: $(grep -m1 -E 'ERROR.*\.java' "$EVIDENCE/harness-compile.log" | sed -e 's/^.*src/src/')"

step SOAK
# Resource samples while load runs: per-process CPU from /proc (instantaneous, not lifetime averages) and container CPU.
TICKS="$(getconf CLK_TCK)"
(
  echo "time,process,cpu_percent,rss_kb" > "$EVIDENCE/resources.csv"
  declare -A last
  while true; do
    now="$(date -u +%T)"
    for p in "$PA" "$PB"; do
      if [ -r "/proc/$p/stat" ]; then
        t="$(awk '{print $14+$15}' "/proc/$p/stat")"; rss="$(awk '/VmRSS/ {print $2}' "/proc/$p/status")"
        if [ -n "${last[$p]:-}" ]; then
          echo "$now,gateway:$p,$(( (t - last[$p]) * 100 / (TICKS * SAMPLE_SECONDS) )),$rss" >> "$EVIDENCE/resources.csv"
        fi
        last[$p]="$t"
      fi
    done
    docker stats --no-stream --format "$now,{{.Name}},{{.CPUPerc}},{{.MemUsage}}" 2>/dev/null >> "$EVIDENCE/resources.csv"
    sleep "$SAMPLE_SECONDS"
  done
) &
SAMPLER_PID=$!

# The driver's own ceiling sits past the harness's deadline, so the harness normally reports its own (exit 3).
DRIVER_LIMIT_MIN=$((WARMUP_MIN + SOAK_MIN + 40))
RPS="$RPS" WARMUP_MIN="$WARMUP_MIN" SOAK_MIN="$SOAK_MIN" REPEAT_PCT=0 REDIS_URI="$HARNESS_REDIS_URI" \
  setsid timeout --kill-after=60 "${DRIVER_LIMIT_MIN}m" taskset -c "$CPUS_HARNESS" \
  mvn --no-transfer-progress -q exec:java > "$EVIDENCE/soak.log" 2>&1 &
HARNESS_PGID=$!
echo "harness process group: $HARNESS_PGID" >> "$EVIDENCE/facts.txt"
wait "$HARNESS_PGID"
rc=$?
# The reason lines are read into plain variables first: command substitutions with quoted patterns inside case arms
# are where this script's first version failed to parse.
fail_reason="$(grep -m1 -E 'VERDICT: FAIL|<- ' "$EVIDENCE/soak.log" | sed -e 's/^.*[]] //')"
abort_reason="$(grep -m1 'SOAK ABORTED' "$EVIDENCE/soak.log" | sed -e 's/^.*[]] //')"
case "$rc" in
  0)   set_verdict PASS 0 "all gates passed" ;;
  1)   set_verdict FAIL 1 "$fail_reason" ;;
  2)   set_verdict FAIL 2 "harness aborted: $abort_reason" ;;
  3)   set_verdict FAIL 3 "harness deadline exceeded" ;;
  124) set_verdict FAIL 124 "driver timeout after ${DRIVER_LIMIT_MIN} min" ;;
  *)   set_verdict FAIL "$rc" "harness exited $rc" ;;
esac
finish
exit "$verdict_rc"
