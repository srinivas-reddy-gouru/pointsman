#!/usr/bin/env bash
# FAULT QUALIFICATION DRIVER: the soak's stack, one injected dependency fault, expected outcomes of its own.
#
# The soak driver fails on any refusal; a fault run requires refusals of a stated shape while the fault is active, and
# requires them to stop when it is removed. This driver owns the schedule and the fault, and writes what it has done into
# a marker file that FaultScenario reads to label every request - one clock, not two.
#
# CONTRACT (same shape as run-soak.sh)
#   $EVIDENCE/status  progress lines, then exactly one final line, published LAST (after cleanup is verified):
#                     TERMINAL <PASS|FAIL|ERROR> rc=<n> <reason>
#   exit code         0 only for PASS. 1 = a gate failed; 2 = the scenario aborted; 10-14 = setup; 15 = cleanup failed;
#                     16 = the store checks never passed; 17 = the fault could not be injected OR its removal could not
#                     be VERIFIED; 18 = the client gates passed but samples.csv did not (spend sums executed, pool
#                     waiters, or pool state left unobserved through the fault); 19 = the spend-sum detector could not
#                     see a deliberately executed spend query, so its zeros would prove nothing; 20 = the harness
#                     gates failed their own self-test (gate-selftest.sh), so no verdict from them would mean
#                     anything.
#
# FAULTS (env FAULT)
#   counter-pause     docker pause on the counter Redis: budgeted requests must refuse 503 budget_unverifiable, bounded,
#                     while uncapped traffic is served; recovery on unpause without restarting a gateway. The ledger is
#                     seeded first (LEDGER_ROWS) so that ANY historical spend sum still reaching the admission path is
#                     expensive enough to show. Sizing it at 50,000 rows is what let the first rehearsal pass while two
#                     such paths were open: the FENCED one (the store answered, and answered that its balance cannot be
#                     believed) and the supposedly healthy one during warmup. At 5,000,000 rows both exhausted the
#                     connection pool, and a gateway with no pooled connection cannot resolve an identity - so BOTH
#                     classes were refused 503 at the auth filter, not just the budgeted one.
#   counter-latency   netem delay above the counter store's 250 ms command timeout, same expectations.
#   cache-latency     netem delay above the L2 cache's 50 ms budget: the cache must step aside (requests SERVED), so the
#                     capped class stays 2xx (CAPPED_UNDER_FAULT=served).
#   cache-threshold   no injected fault: a small document cap, then maxmemory lowered mid-run so eviction reopens it.
#
# KNOBS (env): FAULT (counter-pause) RPS (200) FAULT_WARMUP_SECONDS (120) FAULT_STEADY_SECONDS (60) FAULT_SECONDS (120)
#              FAULT_RECOVERY_SECONDS (180) LEDGER_ROWS (5000000) JOURNAL (on) PROJECT (fault) EVIDENCE (required)
#              CPUS_* as run-soak.sh; STORES_OVERRIDE (soak-stores.compose.yml) NETEM_DELAY_MS (400) CACHE_DELAY_MS (100)
set -uo pipefail

cd "$(dirname "$0")"
: "${EVIDENCE:?set EVIDENCE to the evidence directory for this run}"
FAULT="${FAULT:-counter-pause}"
RPS="${RPS:-200}"; JOURNAL="${JOURNAL:-on}"; OTEL_ENABLED="${OTEL_ENABLED:-false}"; PROJECT="${PROJECT:-fault}"
WARMUP_S="${FAULT_WARMUP_SECONDS:-120}"; STEADY_S="${FAULT_STEADY_SECONDS:-60}"
FAULT_S="${FAULT_SECONDS:-120}"; RECOVERY_S="${FAULT_RECOVERY_SECONDS:-180}"
LEDGER_ROWS="${LEDGER_ROWS:-5000000}"
CPUS_HARNESS="${CPUS_HARNESS:-0-2}"; CPUS_COUNTER_REDIS="${CPUS_COUNTER_REDIS:-3}"; CPUS_A="${CPUS_A:-4-7}"
CPUS_B="${CPUS_B:-8-11}"; CPUS_PG="${CPUS_PG:-12-13}"; CPUS_REDIS="${CPUS_REDIS:-14}"; CPUS_WIREMOCK="${CPUS_WIREMOCK:-15}"
# FIXTURE VERSION 3 for fault runs: identical to version 2 except that it keeps a BOUNDED provider request
# journal, so the reconciliation can answer "which physical attempts did the provider actually receive?" from the
# provider's own side. A fault run is about eight minutes and ~90,000 requests, well inside the bound; the
# four-hour soak keeps version 2 with no journal, and its results stay comparable with every earlier soak.
FIXTURE_OVERRIDE="${FIXTURE_OVERRIDE:-fault-fixture.compose.yml}"
STORES_OVERRIDE="${STORES_OVERRIDE:-soak-stores.compose.yml}"
CACHE_MAX_DOCUMENTS="${CACHE_MAX_DOCUMENTS:-200000}"; CACHE_REDIS_MAXMEMORY="${CACHE_REDIS_MAXMEMORY:-2gb}"
NETEM_DELAY_MS="${NETEM_DELAY_MS:-400}"; CACHE_DELAY_MS="${CACHE_DELAY_MS:-100}"
SAMPLE_SECONDS="${SAMPLE_SECONDS:-5}"
mkdir -p "$EVIDENCE" out
STATUS="$EVIDENCE/status"
MARKER="$(pwd)/out/fault-marker"
: > "$STATUS"
echo none > "$MARKER"
rm -f .gateway-pids

stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$STATUS"; }
compose_files=(-f docker-compose.yml -f "$FIXTURE_OVERRIDE")
if [ "$STORES_OVERRIDE" != none ]; then compose_files+=(-f "$STORES_OVERRIDE"); fi
compose() { CACHE_REDIS_MAXMEMORY="$CACHE_REDIS_MAXMEMORY" docker compose -p "$PROJECT" "${compose_files[@]}" "$@"; }

verdict_word=""; verdict_rc=""; verdict_reason=""; reconcile_problem=""
set_verdict() { if [ -z "$verdict_word" ]; then verdict_word="$1"; verdict_rc="$2"; verdict_reason="$3"; fi; }
HARNESS_PGID=""; SAMPLER_PID=""; SCHEDULE_PID=""; finished=0; NETEM_PID=""
group_alive() { [ -n "$1" ] && pgrep -g "$1" > /dev/null 2>&1; }

container_pid() { docker inspect -f '{{.State.Pid}}' "$1" 2>/dev/null; }

# Always safe to call, and it must work from the DRIVER even though the schedule subshell injected the fault: the
# netem target's pid is recorded in a file rather than a variable the parent never sees.
remove_fault() {
  case "$FAULT" in
    counter-pause)  docker unpause "$PROJECT-redis-counter-1" > /dev/null 2>&1 ;;
    counter-latency|cache-latency)
      if [ -s out/fault-netem-pid ]; then
        nsenter -t "$(cat out/fault-netem-pid)" -n tc qdisc del dev eth0 root > /dev/null 2>&1
        rm -f out/fault-netem-pid
      fi ;;
    cache-threshold)
      docker exec "$PROJECT-redis-1" redis-cli config set maxmemory "$CACHE_REDIS_MAXMEMORY" > /dev/null 2>&1 ;;
  esac
}

stop_run() {
  if [ -n "$SCHEDULE_PID" ] && [ -d "/proc/$SCHEDULE_PID" ]; then kill "$SCHEDULE_PID" 2>/dev/null; fi
  if [ -n "$SAMPLER_PID" ] && [ -d "/proc/$SAMPLER_PID" ]; then kill "$SAMPLER_PID" 2>/dev/null; fi
  remove_fault
  local left=""
  if group_alive "$HARNESS_PGID"; then
    kill -TERM -- "-$HARNESS_PGID" 2>/dev/null
    for _ in $(seq 1 20); do group_alive "$HARNESS_PGID" || break; sleep 1; done
    group_alive "$HARNESS_PGID" && kill -KILL -- "-$HARNESS_PGID" 2>/dev/null && sleep 2
  fi
  group_alive "$HARNESS_PGID" && left="$left harness-group:$HARNESS_PGID"
  for pid in $(cat .gateway-pids 2>/dev/null); do
    if [ -d "/proc/$pid" ]; then
      kill -TERM "$pid" 2>/dev/null
      for _ in $(seq 1 30); do [ -d "/proc/$pid" ] || break; sleep 1; done
      [ -d "/proc/$pid" ] && kill -KILL "$pid" 2>/dev/null && sleep 2
    fi
    [ -d "/proc/$pid" ] && left="$left gateway:$pid"
  done
  echo "$left"
}

# EVERYTHING THE RECONCILIATION NEEDS, CAPTURED WHILE THE STORES ARE STILL UP.
#
# PostgreSQL runs on tmpfs here, so `compose down` destroys the ledger, the dispatch records and the budget trust
# state together. That is exactly how the 16 September evidence was lost: the audit logs survived, the rows they
# would have been joined against did not, and no amount of later analysis could reconstruct them. This runs BEFORE
# teardown, and a retention failure is recorded rather than swallowed - a run that lost its own evidence must not
# read as fully qualified.
capture_evidence() {
  local d="$EVIDENCE/capture" failed=""
  mkdir -p "$d"
  # A consistent logical snapshot of the whole database, plus flat CSVs for the tables the report joins - all
  # of them describing ONE instant, dump included.
  echo "capture began $(stamp)" >> "$d/manifest.txt"
  # ONE SNAPSHOT ACROSS EVERY EXPORT.
  #
  # These four tables are JOINED by the reconciliation. Exporting them in four independently timed transactions
  # means a request that settles between the usage_events copy and the provider_dispatches copy appears in one
  # and not the other - a phantom unmatched row that no amount of later analysis can distinguish from a real
  # one. At 200 rps the window between exports is thousands of requests wide.
  #
  # A holder transaction exports a snapshot id; every COPY then runs SET TRANSACTION SNAPSHOT against it, so all
  # four see the identical instant. Each COPY still streams to stdout on the host rather than writing inside the
  # container, because usage_events is over a gigabyte and the container must not absorb that.
  # The id is written to a file INSIDE the container with \g rather than to psql's stdout. Redirected stdout is
  # block-buffered, so the id would sit unflushed in psql's buffer while this loop timed out waiting for it and
  # fell back to unsnapshotted exports - a silent downgrade of exactly the guarantee being added.
  local snap="" holder_pid=""
  compose exec -T postgres rm -f /tmp/pointsman-snap.txt 2>/dev/null
  compose exec -T postgres psql -U postgres -d pointsman -At >> "$d/psql.err" 2>&1 <<'HOLDER' &
begin isolation level repeatable read;
select pg_export_snapshot() \g /tmp/pointsman-snap.txt
select pg_sleep(600);
HOLDER
  holder_pid=$!
  for _ in $(seq 1 60); do
    snap="$(compose exec -T postgres cat /tmp/pointsman-snap.txt 2>/dev/null | tr -d '\r\n ')"
    [ -n "$snap" ] && break
    sleep 0.5
  done
  if [ -n "$snap" ]; then
    echo "  snapshot: $snap (one instant shared by pg_dump and every CSV)" >> "$d/manifest.txt"
  else
    # Say so rather than letting four independent exports pass as a snapshot.
    echo "  snapshot: NOT EXPORTED - the CSVs below are independently timed and may disagree across the join" \
      >> "$d/manifest.txt"
    failed="$failed snapshot;"
  fi
  for t in usage_events provider_dispatches budget_trust budget_counter_init; do
    if [ -n "$snap" ]; then
      compose exec -T postgres psql -U postgres -d pointsman -At -F',' \
        -c "begin isolation level repeatable read; set transaction snapshot '$snap';
            copy (select * from $t) to stdout with (format csv, header true)" > "$d/$t.csv" 2>>"$d/psql.err" \
        || failed="$failed $t;"
    else
      compose exec -T postgres psql -U postgres -d pointsman -At -F',' \
        -c "copy (select * from $t) to stdout with (format csv, header true)" > "$d/$t.csv" 2>>"$d/psql.err" \
        || failed="$failed $t;"
    fi
    echo "  $t: $(( $(wc -l < "$d/$t.csv" 2>/dev/null || echo 1) - 1 )) rows" >> "$d/manifest.txt"
  done
  # The dump shares the SAME snapshot, so the archival artefact and the reconciliation's inputs describe one
  # instant rather than two. It MUST run before the holder is killed: the snapshot dies with its transaction.
  if [ -n "$snap" ]; then
    compose exec -T postgres pg_dump -U postgres -d pointsman -Fc --snapshot="$snap" \
      > "$d/pointsman.dump" 2>"$d/pg_dump.err" || failed="$failed pg_dump;"
  else
    compose exec -T postgres pg_dump -U postgres -d pointsman -Fc \
      > "$d/pointsman.dump" 2>"$d/pg_dump.err" || failed="$failed pg_dump;"
  fi
  [ -s "$d/pointsman.dump" ] && (cd "$d" && sha256sum pointsman.dump > pointsman.dump.sha256)
  echo "capture ended $(stamp)" >> "$d/manifest.txt"
  [ -n "$holder_pid" ] && kill "$holder_pid" 2>/dev/null
  wait "$holder_pid" 2>/dev/null
  # Per-replica journal manifests: what each replica still held, by name, before anything was torn down.
  for port in 8080 8081; do
    local jd="out/journal-$port"
    { echo "journal-$port: $( [ -d "$jd" ] && ls -A "$jd" | wc -l || echo "ABSENT") entries"
      [ -d "$jd" ] && ls -la "$jd"; } > "$d/journal-$port.manifest" 2>&1 || failed="$failed journal-$port;"
    [ -d "$jd" ] && cp -a "$jd" "$d/journal-$port" 2>/dev/null
  done
  # Redis counter state, which the trust rows are about.
  docker exec "$PROJECT-redis-counter-1" redis-cli --scan --pattern 'pointsman*' > "$d/counter-keys.txt" 2>&1 \
    || failed="$failed counter-keys;"
  # PROVIDER RECEIPTS, from the provider's own side: which physical attempts actually arrived. Only fixture v3
  # keeps this journal; with v2 the endpoint answers with journalling disabled, and that is recorded as a category
  # NOT CAPTURED rather than as zero receipts - an absent journal is not evidence that nothing was received.
  if curl -fsS -m 30 "http://localhost:8089/__admin/requests?limit=200000" > "$d/provider-receipts.json" 2>"$d/provider-receipts.err"; then
    echo "  provider receipts: $(grep -o '"url"' "$d/provider-receipts.json" 2>/dev/null | wc -l) entries" >> "$d/manifest.txt"
  else
    echo "  provider receipts: NOT CAPTURED (journal disabled or admin API unreachable - not a count of zero)" >> "$d/manifest.txt"
  fi
  chmod -R go-rwx "$d" 2>/dev/null   # diagnostic artefacts stay access-restricted
  if [ -n "$failed" ]; then
    echo "EVIDENCE RETENTION INCOMPLETE:$failed" >> "$EVIDENCE/facts.txt"
    echo "evidence retention incomplete:$failed" | tee -a "$STATUS"
  else
    echo "evidence captured before teardown: $(du -sh "$d" 2>/dev/null | cut -f1)" >> "$EVIDENCE/facts.txt"
  fi
}

# RECONCILIATION, over the captured evidence, before the verdict is announced. A fault run exists to qualify the
# ACCOUNTING, so a run whose accounting cannot be reconciled has not qualified however cleanly its HTTP traffic
# behaved. Receipts are mandatory here: this profile ships fixture v3 precisely so the provider's own side is
# recorded, and an accidental capture failure must fail the gate rather than become an accepted limitation.
reconcile_evidence() {
  local rc=0 since=""
  # Scope the report to THIS run. The seeded ledger is millions of historical rows; unscoped totals stay
  # arithmetically true and become useless, leaving the reader to subtract the seed by hand - which is where
  # mistakes about money get made.
  # The format matters: facts.txt records 2026-09-16T14:03:46Z, psql renders 2026-09-16 14:03:46.221189+00, and
  # the comparison is lexicographic. Passing the ISO form unchanged compares ' ' (0x20) against 'T' (0x54) at the
  # separator, so every row on the START DATE sorts BEFORE the start and is thrown out as pre-existing - the run
  # would scope away its own traffic and report an empty run against a full ledger. Rows from earlier days are
  # unaffected, which is what makes it easy to miss: the bug only shows on the day the run happens, which is
  # every day it actually runs.
  since="$(sed -n 's/^started=\(.*\)Z$/\1/p' "$EVIDENCE/facts.txt" 2>/dev/null | head -1 | tr 'T' ' ')"
  RECONCILE_REQUIRE_RECEIPTS=1 FIXTURE_JOURNAL_ENTRIES="${FIXTURE_JOURNAL_ENTRIES:-150000}" \
    RECONCILE_SINCE="$since" \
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

finish() {
  [ "$finished" = 1 ] && return
  finished=1
  local problem="" left remaining
  left="$(stop_run)"
  capture_evidence
  reconcile_evidence
  [ -n "$left" ] && problem="$problem processes still running: $left;"
  cp -a out/gateway-8080.log out/gateway-8081.log "$EVIDENCE/" 2>/dev/null
  compose logs --no-color > "$EVIDENCE/infra.log" 2>&1 || true
  if ! compose down > "$EVIDENCE/infra-down.log" 2>&1; then problem="$problem compose down failed;"; fi
  remaining="$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT" | tr '\n' ' ')"
  [ -n "${remaining// /}" ] && problem="$problem containers remain: $remaining;"
  echo "cleanup verified: ${problem:-yes}" >> "$EVIDENCE/facts.txt"
  # Accounting first: a PASS on traffic that cannot be reconciled is the claim this whole profile exists to refuse.
  if [ -n "$reconcile_problem" ]; then
    local was_r="$verdict_word rc=$verdict_rc $verdict_reason"
    verdict_word=FAIL; verdict_rc=21; verdict_reason="$reconcile_problem (traffic verdict was: $was_r)"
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

# THE GATES PROVE THEMSELVES FIRST, before a single container starts. Every shape in gate-selftest.sh once passed
# these gates and should not have, and each was found by review rather than by the gates - so a run that trusts an
# unproven checker is spending forty minutes to produce an unfalsifiable verdict. Cheap (about a second) and it
# fails before any infrastructure exists.
if [ "${GATE_SELFTEST:-on}" = on ]; then
  ./gate-selftest.sh > "$EVIDENCE/gate-selftest.log" 2>&1 \
    || fail_setup 20 "the harness gates failed their own self-test: $(grep FAIL "$EVIDENCE/gate-selftest.log" | head -3 | tr '\n' ' ')"
fi

{
  echo "started=$(stamp)"
  echo "source=$(cat ../source-commit.txt 2>/dev/null || git -C .. rev-parse --short HEAD 2>/dev/null || echo unknown)"
  echo "fault: $FAULT (warmup ${WARMUP_S}s, steady ${STEADY_S}s, fault ${FAULT_S}s, recovery ${RECOVERY_S}s) at $RPS rps"
  echo "ledger seed: $LEDGER_ROWS rows on the capped identity, current calendar month"
  echo "stores: $STORES_OVERRIDE; cache max-documents $CACHE_MAX_DOCUMENTS; cache maxmemory $CACHE_REDIS_MAXMEMORY"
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
for stale in out/journal-*; do
  [ -d "$stale" ] || continue
  mv "$stale" "$EVIDENCE/stale-$(basename "$stale")" || fail_setup 12 "could not move the stale journal $stale aside"
done
if [ "$STORES_OVERRIDE" != none ]; then
  STORE_ENV=(COUNTER_REDIS_PORT=6381 BUDGET_STORE_CHECKS=enforce CACHE_STORE_CHECKS=enforce CACHE_MAX_DOCUMENTS="$CACHE_MAX_DOCUMENTS")
  HARNESS_REDIS_URI="redis://localhost:6381"
else
  STORE_ENV=(); HARNESS_REDIS_URI="redis://localhost:6380"
fi
env "${STORE_ENV[@]}" JOURNAL="$JOURNAL" OTEL_ENABLED="$OTEL_ENABLED" ./run-gateways.sh > "$EVIDENCE/run-gateways.log" 2>&1 \
  || fail_setup 12 "gateways did not start"
PA="$(sed -n 1p .gateway-pids)"; PB="$(sed -n 2p .gateway-pids)"
taskset -a -p -c "$CPUS_A" "$PA" > "$EVIDENCE/taskset-8080.txt" && taskset -a -p -c "$CPUS_B" "$PB" > "$EVIDENCE/taskset-8081.txt" \
  || fail_setup 13 "gateway pinning failed"
echo "gateway pids: $PA $PB" >> "$EVIDENCE/facts.txt"

if [ "$STORES_OVERRIDE" != none ]; then
  step STORES
  stores_ok=0
  for _ in $(seq 1 90); do
    all=1
    for port in 8080 8081; do
      curl -s -m 5 "http://localhost:$port/actuator/health" > "$EVIDENCE/health-stores-$port.json" 2>/dev/null || all=0
      jq -e '.components.budgetStoreChecks.details.passing == true
             and .components.l2WriteAdmission.details.storeChecksPassing == true' \
        "$EVIDENCE/health-stores-$port.json" > /dev/null 2>&1 || all=0
    done
    if [ "$all" = 1 ]; then stores_ok=1; break; fi
    sleep 2
  done
  [ "$stores_ok" = 1 ] || fail_setup 16 "store checks not passing after 180 s"
fi

step COMPILE
mvn --no-transfer-progress -q compile > "$EVIDENCE/harness-compile.log" 2>&1 \
  || fail_setup 14 "harness did not compile: $(grep -m1 -E 'ERROR.*\.java' "$EVIDENCE/harness-compile.log" | sed -e 's/^.*src/src/')"

step LOAD
# THE DETECTOR IS VERIFIED AGAINST A REAL SPEND QUERY BEFORE THE RUN, because a detector that has never seen a
# positive cannot evidence a negative. The previous one searched for the literal 'sum(u.cost_usd)' - the JPQL
# spelling - while Hibernate emits 'sum(ue1_0.cost_usd)' with a generated alias, so it reported a confident zero
# through every run while the sums executed in plain sight (16 September).
pg() { docker exec "$PROJECT-postgres-1" psql -U postgres -d pointsman -At -c "$1" 2>/dev/null; }
spend_calls() { pg "select coalesce(sum(calls), 0) from pg_stat_statements where query ~* 'sum\(\s*[a-z0-9_]*\.?cost_usd'"; }
# Statements PostgreSQL LOGGED that look like a spend sum. This is the instrument that sees what pg_stat_statements
# cannot: calls counts only executions that COMPLETED, so a query cancelled by the one-second advisory timeout - now
# part of the defence, and therefore an expected event - consumes resources and increments nothing.
# Prints EXACTLY ONE integer when the log is readable; returns non-zero when it is not, so the caller can tell
# "no matches" from "the log could not be fetched". `grep -c` prints 0 AND exits 1 when nothing matches, so the
# obvious `grep -c ... || echo 0` emits "0\n0" - two lines, which then break every numeric test they are fed to
# while the test's own error is discarded, letting the check pass. That bug was fixed in the final collection and
# reintroduced here five lines later; the count is now produced and normalised in exactly one place.
spend_logged() {
  local raw n
  raw="$(docker logs "$PROJECT-postgres-1" 2>&1)" || return 1
  n="$(printf '%s' "$raw" | grep -ciE 'sum\([a-z0-9_]*\.?cost_usd')" || n=0
  printf '%s' "$n"
}

# Refuses anything that is not a single non-negative integer. No numeric comparison in this script may run on a
# value that has not been through here.
require_count() {   # require_count <value> <what it was>
  case "$1" in
    ''|*[!0-9]*) fail_setup 19 "$2 could not be measured (read '$1'), so a zero from it would prove nothing" ;;
  esac
}

pg "create extension if not exists pg_stat_statements" > /dev/null
pg "select pg_stat_statements_reset()" > /dev/null
after_reset="$(spend_calls)"
# POSITIVE CONTROL 1: a spend sum that COMPLETES must be counted.
pg "select coalesce(sum(ue1_0.cost_usd), 0) from usage_events ue1_0 where ue1_0.origin = 'UPSTREAM'" > /dev/null
completed_seen="$(spend_calls)"
# POSITIVE CONTROL 2: a spend sum CANCELLED mid-flight. Recorded to establish what each instrument can and cannot
# see, not to be tolerated: if calls does not move for it, every "zero executions" claim resting on calls alone is
# unfalsifiable for exactly the queries this fix causes to be cancelled.
logged_before_cancel="$(spend_logged)" || logged_before_cancel=""
require_count "$logged_before_cancel" "the postgres spend-statement count before the cancelled control"
pg "set statement_timeout = 1; select coalesce(sum(ue1_0.cost_usd), 0) from usage_events ue1_0, generate_series(1, 1000000)" > /dev/null
cancelled_calls="$(spend_calls)"
logged_after_cancel="$(spend_logged)" || logged_after_cancel=""
require_count "$logged_after_cancel" "the postgres spend-statement count after the cancelled control"
{
  echo "detector self-test: after reset=${after_reset:-?}; after one COMPLETED spend sum=${completed_seen:-?}; after one CANCELLED spend sum=${cancelled_calls:-?}"
  echo "detector self-test: postgres-logged spend statements ${logged_before_cancel:-?} -> ${logged_after_cancel:-?} across the cancelled query"
} >> "$EVIDENCE/facts.txt"
if [ "${after_reset:-1}" != 0 ]; then
  fail_setup 19 "pg_stat_statements_reset did not zero the spend-sum counter (read ${after_reset:-unset}), so the run's cumulative deltas would be measured from an unknown baseline"
fi
if [ -z "$completed_seen" ] || [ "$completed_seen" -lt 1 ] 2>/dev/null; then
  fail_setup 19 "the spend-sum detector cannot see a deliberately COMPLETED spend query: pg_stat_statements is absent or the pattern is wrong, so its zeros would prove nothing"
fi
# No 2>/dev/null here. Both operands have been through require_count, so this comparison cannot fail for a
# reason other than the one it is testing - and if it ever did, the error must be seen, not swallowed.
if [ "$logged_after_cancel" -le "$logged_before_cancel" ]; then
  fail_setup 19 "a deliberately CANCELLED spend query left no trace in the postgres log (count stayed at $logged_after_cancel), so cancelled queries would be invisible to every instrument this run has"
fi
pg "select pg_stat_statements_reset()" > /dev/null
# Samples while the run proceeds: the spend-sum queries this path must no longer run, the pool they exhausted, the
# breaker that opens, and the cache's admission state.
(
  # NA, never blank and never 0, is what an unreachable gateway records. 18 of 19 samples in the 16 September
  # latency run carried no pool metrics at all because the actuator could not answer within the timeout - and the
  # gateway was saturated, which is the opposite of what a zero would have said. Missing telemetry is missing
  # evidence; gate_samples below refuses a run whose pool state went unobserved through the fault.
  echo "time,marker,spend_sums_running,spend_sums_executed,pg_active_backends,cache_evicted_keys,gw8080_pending,gw8080_active,gw8080_max,gw8080_breaker,gw8080_writes,gw8080_documents,gw8080_reason,gw8080_maxdocs,gw8080_inflight,gw8080_shed,gw8080_seen,gw8081_pending,gw8081_active,gw8081_max,gw8081_breaker,gw8081_writes,gw8081_documents,gw8081_reason,gw8081_maxdocs,gw8081_inflight,gw8081_shed,gw8081_seen" > "$EVIDENCE/samples.csv"
  while true; do
    now="$(date -u +%T)"
    # pid <> pg_backend_pid(): this very query contains the pattern, so without the exclusion the count is its own
    # reflection and proves nothing (it read a constant 1 through the first rehearsal).
    # THE PATTERN IS THE ONE POSTGRES SEES, NOT THE ONE JPQL IS WRITTEN IN. The repository says sum(u.costUsd);
    # Hibernate emits sum(ue1_0.cost_usd) with a generated alias. Matching the literal 'sum(u.cost_usd)' therefore
    # read zero through every run while the sums were executing in plain sight (16 September). Match any alias.
    sums="$(docker exec "$PROJECT-postgres-1" psql -U postgres -d pointsman -At -c \
      "select count(*) from pg_stat_activity where state = 'active' and pid <> pg_backend_pid() \
       and query ~* 'sum\(\s*[a-z0-9_]*\.?cost_usd'" 2>/dev/null)"
    backends="$(docker exec "$PROJECT-postgres-1" psql -U postgres -d pointsman -At -c \
      "select count(*) from pg_stat_activity where state = 'active'" 2>/dev/null)"
    # CUMULATIVE executions since the reset below, which is the only thing that can carry a claim about
    # queries that RAN. The running count above is a snapshot and can miss an entire flood between samples.
    executed="$(docker exec "$PROJECT-postgres-1" psql -U postgres -d pointsman -At -c \
      "select coalesce(sum(calls), 0) from pg_stat_statements where query ~* 'sum\(\s*[a-z0-9_]*\.?cost_usd'" 2>/dev/null)"
    # Redis's OWN eviction counter. A falling document count proves the index shrank, not WHY: expiry and
    # deletion shrink it too. Only evicted_keys rising says the maxmemory policy did it.
    evicted="$(docker exec "$PROJECT-redis-1" redis-cli info stats 2>/dev/null | awk -F: '/^evicted_keys:/ {gsub(/\r/,"",$2); print $2; exit}')"
    row="$now,$(cat "$MARKER"),${sums:-NA},${executed:-NA},${backends:-NA},${evicted:-NA}"
    # BOTH replicas: recovery is a property of the estate, and one healthy gateway cannot vouch for the other.
    for port in 8080 8081; do
      prom="$(curl -s -m 3 "http://localhost:$port/actuator/prometheus" 2>/dev/null)"
      health="$(curl -s -m 3 "http://localhost:$port/actuator/health" 2>/dev/null)"
      if [ -z "$prom" ] && [ -z "$health" ]; then
        row="$row,NA,NA,NA,NA,NA,NA,NA,NA,NA,NA,no"
        continue
      fi
      pending="$(printf '%s' "$prom" | awk '/^hikaricp_connections_pending/ {print $2; exit}')"
      active="$(printf '%s' "$prom" | awk '/^hikaricp_connections_active/ {print $2; exit}')"
      maxconn="$(printf '%s' "$prom" | awk '/^hikaricp_connections_max/ {print $2; exit}')"
      # INTAKE, at the sampler's 5s cadence. The 16 September counter-pause run shed 2,085 requests with 503
      # overloaded and the only trace of it in the retained evidence was a startup log line - these two series
      # existed in the gateway all along and nothing recorded them. The SHED COUNTER matters more than the depth
      # gauge: the clean re-run sat at 32-35 in flight against a ceiling of 256 while its shed counter stood
      # still, so the ceiling is crossed in bursts. A sparsely sampled gauge misses bursts; a monotonic counter
      # differenced between samples cannot.
      inflight="$(printf '%s' "$prom" | awk '/^gateway_intake_in_flight / {print $2; exit}')"
      shedtotal="$(printf '%s' "$prom" | awk '/^gateway_intake_shed_total / {print $2; exit}')"
      # NOT `// "NA"`. jq's alternative operator yields its right side when the left is null OR **false**, so a
      # CLOSED cache guard (writesAdmitted=false) was recorded as "NA" - indistinguishable from telemetry that
      # was never collected. The cache-threshold run of 16 September shows it plainly: documents reach the cap,
      # and the column reads NA rather than false, so closure could not be asserted on it at all. An explicit
      # null test keeps `false` a value.
      jqf() { printf '%s' "$2" | jq -r "$1"' | if . == null then "NA" else . end' 2>/dev/null; }
      breaker="$(jqf '.components.counterStore.details.breaker' "$health")"
      writes="$(jqf '.components.l2WriteAdmission.details.writesAdmitted' "$health")"
      documents="$(jqf '.components.l2WriteAdmission.details.documents' "$health")"
      # WHY writes closed, and WHAT the cap was. "closed" alone cannot tell a guard that reached its document
      # cap (reason=full) from one shut by a failing store check or a stale decision - so a transient inspection
      # failure followed by expiry produced the same closed-then-open shape as a real threshold cycle.
      wreason="$(jqf '.components.l2WriteAdmission.details.reason' "$health")"
      wmax="$(jqf '.components.l2WriteAdmission.details.maxDocuments' "$health")"
      # seen=yes MEANS EVERY MANDATORY METRIC WAS READ, not that something answered. An actuator that returns a
      # body while the pool gauges are absent is missing evidence, and writing "yes" for it let a run whose pool
      # state was never observed pass the gate - the same mistake as reading a blank as a healthy zero, one
      # level up. Breaker state and the three pool gauges are mandatory; cache counters are not (they are absent
      # by design when the L2 admission bean is off).
      seen=yes
      for mandatory in "$pending" "$active" "$maxconn" "$breaker"; do
        case "$mandatory" in ""|NA|null) seen=no ;; esac
      done
      row="$row,${pending:-NA},${active:-NA},${maxconn:-NA},${breaker:-NA},${writes:-NA},${documents:-NA},${wreason:-NA},${wmax:-NA},${inflight:-NA},${shedtotal:-NA},$seen"
    done
    echo "$row" >> "$EVIDENCE/samples.csv"
    sleep "$SAMPLE_SECONDS"
  done
) &
SAMPLER_PID=$!

# The fault schedule: the scenario seeds the ledger first, so the clock starts when its load does. It logs
# "load running for" once the ticker is up; the schedule waits for that line rather than guessing the seeding time.
(
  for _ in $(seq 1 3600); do grep -q "load running for" "$EVIDENCE/fault.log" 2>/dev/null && break; sleep 1; done
  sleep $((WARMUP_S + STEADY_S))
  case "$FAULT" in
    counter-pause)
      docker pause "$PROJECT-redis-counter-1" >> "$EVIDENCE/fault-injection.log" 2>&1 || echo "INJECT-FAILED" >> "$EVIDENCE/fault-injection.log" ;;
    counter-latency)
      NETEM_PID="$(container_pid "$PROJECT-redis-counter-1")"
      nsenter -t "$NETEM_PID" -n tc qdisc add dev eth0 root netem delay "${NETEM_DELAY_MS}ms" >> "$EVIDENCE/fault-injection.log" 2>&1 \
        || echo "INJECT-FAILED" >> "$EVIDENCE/fault-injection.log"
      echo "$NETEM_PID" > out/fault-netem-pid ;;
    cache-latency)
      NETEM_PID="$(container_pid "$PROJECT-redis-1")"
      nsenter -t "$NETEM_PID" -n tc qdisc add dev eth0 root netem delay "${CACHE_DELAY_MS}ms" >> "$EVIDENCE/fault-injection.log" 2>&1 \
        || echo "INJECT-FAILED" >> "$EVIDENCE/fault-injection.log"
      echo "$NETEM_PID" > out/fault-netem-pid ;;
    cache-threshold)
      used="$(docker exec "$PROJECT-redis-1" redis-cli info memory | awk -F: '/used_memory:/ {print int($2 / 2); exit}')"
      # Recorded so REMOVAL can be verified against it rather than against a value nothing wrote: the check
      # "maxmemory is no longer the lowered figure" needs the lowered figure to exist.
      echo "$used" > out/fault-cache-maxmemory
      docker exec "$PROJECT-redis-1" redis-cli config set maxmemory "$used" >> "$EVIDENCE/fault-injection.log" 2>&1 \
        || echo "INJECT-FAILED" >> "$EVIDENCE/fault-injection.log" ;;
  esac
  echo "active" > "$MARKER"
  echo "fault injected $(stamp)" >> "$EVIDENCE/facts.txt"
  sleep "$FAULT_S"
  # REMOVAL IS VERIFIED BEFORE THE MARKER SAYS SO. The marker is the clock every request is labelled by, so a
  # removal that silently failed would relabel a still-faulted window as "recovery" and the run would measure a
  # recovery that never had a chance to happen. tc qdisc del writes nothing on success OR on some failures, so its
  # exit status alone is not evidence: the state is read back.
  removal_ok=1
  case "$FAULT" in
    counter-pause)
      docker unpause "$PROJECT-redis-counter-1" >> "$EVIDENCE/fault-injection.log" 2>&1
      paused="$(docker inspect -f '{{.State.Paused}}' "$PROJECT-redis-counter-1" 2>/dev/null)"
      [ "$paused" = false ] || removal_ok=0
      echo "verify: container paused=$paused (want false)" >> "$EVIDENCE/fault-injection.log" ;;
    counter-latency|cache-latency)
      nsenter -t "$(cat out/fault-netem-pid)" -n tc qdisc del dev eth0 root >> "$EVIDENCE/fault-injection.log" 2>&1
      qdisc="$(nsenter -t "$(cat out/fault-netem-pid)" -n tc qdisc show dev eth0 2>/dev/null)"
      printf 'verify: qdisc after removal: %s\n' "$qdisc" >> "$EVIDENCE/fault-injection.log"
      printf '%s' "$qdisc" | grep -q netem && removal_ok=0 ;;
    cache-threshold)
      docker exec "$PROJECT-redis-1" redis-cli config set maxmemory "$CACHE_REDIS_MAXMEMORY" >> "$EVIDENCE/fault-injection.log" 2>&1
      restored="$(docker exec "$PROJECT-redis-1" redis-cli config get maxmemory 2>/dev/null | tail -1)"
      lowered="$(cat out/fault-cache-maxmemory 2>/dev/null || echo 0)"
      printf 'verify: maxmemory now %s (lowered was %s)\n' "$restored" "$lowered" >> "$EVIDENCE/fault-injection.log"
      [ -n "$restored" ] && [ "$restored" != "$lowered" ] || removal_ok=0 ;;
  esac
  if [ "$removal_ok" != 1 ]; then
    echo "INJECT-FAILED (removal could not be verified)" >> "$EVIDENCE/fault-injection.log"
  fi
  echo "removed" > "$MARKER"
  echo "fault removed $(stamp)" >> "$EVIDENCE/facts.txt"
) &
SCHEDULE_PID=$!

DRIVER_LIMIT_MIN=$(( (WARMUP_S + STEADY_S + FAULT_S + RECOVERY_S) / 60 + 45 ))
FAULT="$FAULT" RPS="$RPS" LEDGER_ROWS="$LEDGER_ROWS" FAULT_MARKER_FILE="$MARKER" REDIS_URI="$HARNESS_REDIS_URI" \
  FAULT_WARMUP_SECONDS="$WARMUP_S" FAULT_STEADY_SECONDS="$STEADY_S" FAULT_SECONDS="$FAULT_S" \
  FAULT_RECOVERY_SECONDS="$RECOVERY_S" CAPPED_UNDER_FAULT="${CAPPED_UNDER_FAULT:-refused-503}" \
  SETTLE_ALLOWANCE_MS="${SETTLE_ALLOWANCE_MS:-30000}" \
  setsid timeout --kill-after=60 "${DRIVER_LIMIT_MIN}m" taskset -c "$CPUS_HARNESS" \
  mvn --no-transfer-progress -q exec:java -Dexec.mainClass=dev.pointsman.loadtest.FaultScenario \
  > "$EVIDENCE/fault.log" 2>&1 &
HARNESS_PGID=$!
echo "harness process group: $HARNESS_PGID" >> "$EVIDENCE/facts.txt"
wait "$HARNESS_PGID"
rc=$?
# THE SAMPLES ARE A GATE, NOT A DECORATION. Three things the client-side percentages cannot see, each of which
# was true of a run that would otherwise have been read as healthy on 16 September:
#   - a spend-sum flood while the fault is active or clearing (the claim this whole fix exists to support);
#   - a saturated connection pool, which starves identity resolution and takes the gateway down for ALL traffic;
#   - telemetry that was never collected, which is missing evidence and must never read as a healthy zero.
gate_samples() {
  [ -s "$EVIDENCE/samples.csv" ] || { echo "no samples were recorded"; return; }
  # Columns: 1 time, 2 marker, 3 sums_running, 4 sums_executed, 5 backends, 6 cache_evicted_keys,
  # 7-15 gw8080 (7 pending, 8 active, 9 max, 10 breaker, 11 writes, 12 documents, 13 reason, 14 maxdocs,
  # 15 seen), 16-24 gw8081 (same order, 24 = seen).
  # KEEP THESE IN STEP WITH THE HEADER. A shifted column reads a confident value off the wrong field and the
  # gate passes - the same failure as the spend detector that matched the wrong string and reported zero.
  awk -F, -v mincover="${GATE_MIN_FAULT_SAMPLES:-6}" 'NR > 1 {
      faulted = ($2 != "none")
      if (!faulted) { if ($4 != "NA") { baseline = $4 + 0; havebase = 1 } ; next }
      rows++
      if ($15 != "yes" || $24 != "yes") unseen++
      # The DB counters are mandatory too: an NA here is a sample where nothing was learned about spend
      # queries, and treating that as "none ran" is the unfalsifiable zero this gate exists to prevent.
      if ($3 == "NA" || $4 == "NA") dbunseen++
      if ($3 != "NA" && $3 + 0 > 0) { snap++; if ($3 + 0 > peak) peak = $3 + 0 }
      if ($4 != "NA") { last = $4 + 0; havelast = 1 }
      if (($7 != "NA" && $7 + 0 > 0) || ($16 != "NA" && $16 + 0 > 0)) saturated++
      # OCCUPANCY, not just waiters. A pool with every connection checked out and no waiter yet sampled is
      # already the state that starves identity resolution; waiting for a waiter to appear in a 5s sample is
      # waiting for the symptom instead of the condition. (active >= max, per replica.)
      if (($8 != "NA" && $9 != "NA" && $9 + 0 > 0 && $8 + 0 >= $9 + 0) ||
          ($17 != "NA" && $18 != "NA" && $18 + 0 > 0 && $17 + 0 >= $18 + 0)) occupied++
    }
    END {
      if (rows == 0) { print "no sample covered the fault or recovery window"; exit }
      if (rows < mincover) printf "only %d samples covered the fault and recovery window (need %d): too little coverage to conclude anything; ", rows, mincover
      if (unseen > 0) printf "pool state went unobserved in %d of %d fault/recovery samples (missing evidence, never a healthy zero); ", unseen, rows
      if (dbunseen > 0) printf "spend-query counters went unread in %d of %d fault/recovery samples; ", dbunseen, rows
      if (!havebase || !havelast) { printf "the cumulative spend-query counter has no usable baseline or final reading, so no execution claim can be made; " }
      else { executed = last - baseline
             if (executed > 0) printf "%d historical spend sums EXECUTED during the fault and recovery (cumulative); ", executed }
      if (snap > 0) printf "spend sums were caught running in %d samples (peak %d concurrent); ", snap, peak
      if (saturated > 0) printf "the connection pool had waiters in %d fault/recovery samples; ", saturated
      if (occupied > 0) printf "the connection pool was fully checked out in %d fault/recovery samples; ", occupied
    }' "$EVIDENCE/samples.csv"
}
# THE LOG IS A SECOND, INDEPENDENT INSTRUMENT, and it is the only one that can see a spend sum that was CANCELLED
# by the one-second advisory timeout - pg_stat_statements.calls counts completed executions only, so cancellation
# (now part of the defence, and therefore an expected event) increments nothing. A claim that no spend query ran on
# the admission path has to survive both instruments or it is not a claim about executions at all. The self-test at
# LOAD proves this detector fires on a deliberately cancelled query before the run is allowed to rely on it.
# FETCH AND COUNT ARE SEPARATE STEPS. `docker logs ... | grep -c ... || true` cannot fail loudly: when docker logs
# errors, its message goes down the same pipe, grep counts no matches, and the "0" that comes out is nonempty - so
# an unreadable log reads as a clean zero. That is the missing-evidence-as-healthy-zero mistake yet again, in the
# instrument added to catch it. Capture first, check the exit status, then count only output we know we have.
pg_log_raw="$(docker logs "$PROJECT-postgres-1" 2>&1)"; pg_log_rc=$?
if [ "$pg_log_rc" -ne 0 ]; then
  spend_logged_final=""
else
  spend_logged_final="$(printf '%s' "$pg_log_raw" | grep -ciE 'sum\([a-z0-9_]*\.?cost_usd')"
  [ -z "$spend_logged_final" ] && spend_logged_final=0
fi
spend_calls_final="$(docker exec "$PROJECT-postgres-1" psql -U postgres -d pointsman -At -c \
  "select coalesce(sum(calls), 0) from pg_stat_statements where query ~* 'sum\(\s*[a-z0-9_]*\.?cost_usd'" 2>/dev/null)"
{
  echo "final spend evidence (after traffic drained): pg_stat_statements calls=${spend_calls_final:-unreadable}, postgres-logged statements=${spend_logged_final:-unreadable}"
  echo "  baseline logged at the detector self-test: ${logged_after_cancel:-unknown} (which includes the deliberate controls)"
} >> "$EVIDENCE/facts.txt"
log_problem=""
# NUMERIC, not merely non-empty. An emptiness test is not a readability test: a malformed value reaches the
# arithmetic below, and `$(( ))` on it either errors or coerces to zero - either way an unreadable instrument
# would be reported as "no spend queries ran". Same defect class as the counting bypass, one branch over.
case "$spend_calls_final" in ''|*[!0-9]*) spend_calls_final="" ;; esac
case "$spend_logged_final" in ''|*[!0-9]*) spend_logged_final="" ;; esac
case "${logged_after_cancel:-}" in ''|*[!0-9]*) logged_after_cancel="" ;; esac
if [ -z "$spend_calls_final" ] || [ -z "$spend_logged_final" ] || [ -z "$logged_after_cancel" ]; then
  log_problem="the final spend-query evidence could not be read as a number (calls='${spend_calls_final}', logged='${spend_logged_final}', baseline='${logged_after_cancel}'), so no execution claim can be made; "
else
  # Anything logged beyond the deliberate self-test controls is a spend sum the admission path ran. A count that
  # went DOWN is not "no new queries" either - the log was rotated or truncated, so the baseline no longer means
  # what it did, and the comparison is void rather than passing.
  extra_logged=$(( spend_logged_final - ${logged_after_cancel:-0} ))
  [ "$extra_logged" -lt 0 ] && log_problem="the postgres spend-statement count FELL from ${logged_after_cancel:-0} to ${spend_logged_final} (log rotated or truncated), so the cumulative comparison is void; "
  [ "$extra_logged" -gt 0 ] && log_problem="${extra_logged} spend-sum statement(s) appear in the postgres log beyond the deliberate self-test controls (cancelled queries are invisible to pg_stat_statements, which read ${spend_calls_final}); "
  [ "${spend_calls_final:-0}" -gt 0 ] && log_problem="${log_problem}pg_stat_statements recorded ${spend_calls_final} completed spend sum(s) after the reset; "
fi
# THE CACHE GUARD'S WHOLE LIFECYCLE, asserted rather than merely recorded. A cache-threshold run that simply kept
# serving proved only that requests survived the setup; it never required the guard to CLOSE at the cap, eviction to
# actually reduce the index, or writes to REOPEN - on both replicas. (This could not even have been written before
# the jq fix above: a closed guard was recorded as "NA", indistinguishable from telemetry never collected.)
gate_cache_lifecycle() {
  [ "$FAULT" = cache-threshold ] || return 0
  # Columns as documented in gate_samples: writes 11/20, documents 12/21, reason 13/22, maxdocs 14/23,
  # and the cache eviction counter at 6.
  # (Keep apostrophes out of these comments: this awk program lives in a single-quoted shell string, and one
  # contraction here already terminated it mid-program.)
  awk -F, -v cap="${CACHE_MAX_DOCUMENTS:-200000}" '
    # A READABLE MEASUREMENT IS A NON-NEGATIVE INTEGER, nothing looser. Testing only for "NA" let an empty field,
    # a stray word or -1 through, and awk coerces every one of those to 0 - so an unreadable count became the
    # strongest possible evidence that the index had fallen. In this gateway a NEGATIVE count means precisely
    # that the value could not be read, so it must never satisfy a numeric comparison here.
    function isnum(v) { return v ~ /^[0-9]+$/ }
    NR > 1 {
      split("11 20", w, " "); split("12 21", d, " "); split("13 22", r, " "); split("14 23", m, " ")
      if (isnum($6)) { if (!haveev) { evfirst = $6 + 0; haveev = 1 } ; evlast = $6 + 0 }
      for (i = 1; i <= 2; i++) {
        wv = $(w[i]); dv = $(d[i]); rv = $(r[i]); mv = $(m[i])
        if (isnum(mv) && mv + 0 > 0) capseen[i] = mv + 0
        if (isnum(dv) && dv + 0 > peak[i]) peak[i] = dv + 0
        # writes must be a boolean and the reason a non-empty token: anything else is a sample that was not read.
        if ((wv != "true" && wv != "false") || rv == "" || rv == "NA") { unknown[i]++; continue }
        # CLOSURE MUST BE THE THRESHOLD ONE. reason=full at or above the cap is the guard doing its job; a
        # close for store_checks or a stale decision produces the same closed-then-open shape without ever
        # reaching the cap, and that shape used to satisfy this gate.
        if (wv == "false") {
          closed[i]++
          if (rv == "full") { fullclose[i]++; lim = (capseen[i] > 0 ? capseen[i] : cap); if (isnum(dv) && dv + 0 >= lim) atcap[i] = 1 }
        }
        if (wv == "true" && fullclose[i]) {
          reopened[i]++
          # A MEASURED count, or none at all. Leaving fell[] at the awk default of 0 turned "the document count
          # was never readable after reopening" into "it fell to zero" - a missing measurement becoming the
          # strongest possible evidence of reduction, which is the same mistake as reading a blank as a healthy
          # zero, one level further in.
          if (isnum(dv)) { if (!havefell[i] || dv + 0 < fell[i]) { fell[i] = dv + 0; havefell[i] = 1 } }
        }
      }
    }
    END {
      split("A B", name, " ")
      for (i = 1; i <= 2; i++) {
        lim = (capseen[i] > 0 ? capseen[i] : cap)
        if (unknown[i] > 0) { printf "gateway %s cache write state or reason was unreadable in %d samples; ", name[i], unknown[i]; continue }
        if (!fullclose[i]) {
          printf "gateway %s never closed cache writes with reason full (cap %d, peaked at %d, closures seen %d); ", name[i], lim, peak[i], closed[i]
          continue
        }
        if (!atcap[i]) printf "gateway %s closed with reason full but never at or above the cap %d (peaked at %d); ", name[i], lim, peak[i]
        if (!reopened[i]) { printf "gateway %s closed cache writes at %d documents and never reopened them; ", name[i], peak[i]; continue }
        if (!havefell[i]) { printf "gateway %s reopened cache writes but its document count was never readable afterwards, so no reduction is shown; ", name[i]; continue }
        if (fell[i] >= lim) printf "gateway %s reopened while still at or above the cap %d (low after reopen %d); ", name[i], lim, fell[i]
        else if (fell[i] >= peak[i] * 0.75) printf "gateway %s reopened without the index falling materially (peak %d, low after reopen %d); ", name[i], peak[i], fell[i]
      }
      # EVICTION, from Redis rather than inferred. A rise here proves the maxmemory policy evicted keys DURING
      # the run; it does NOT establish that eviction accounted for the whole fall in the index, since expiry and
      # deletion shrink it too and this gate does not apportion the reduction between them. What it rules out is
      # a run where the index fell with no eviction at all - a TTL sweep reading as a working memory guard.
      if (!haveev) printf "the cache eviction counter was never read, so a falling index cannot be attributed to eviction; "
      else if (evlast - evfirst <= 0) printf "the cache evicted no keys during the run (evicted_keys %d -> %d): the index fell for some other reason; ", evfirst, evlast
    }' "$EVIDENCE/samples.csv"
}
samples_problem="$(gate_samples)${log_problem}$(gate_cache_lifecycle)"
fail_reason="$(grep -m1 'VERDICT: FAIL' "$EVIDENCE/fault.log" | sed -e 's/^.*[]] //')"
abort_reason="$(grep -m1 'FAULT RUN ABORTED' "$EVIDENCE/fault.log" | sed -e 's/^.*[]] //')"
# grep -q, not grep -c: with no match grep PRINTS 0 and EXITS 1, so `$(grep -c ... || echo 0)` yields "0\n0" and every
# clean run reads as a failed injection (the first rehearsal reported rc=17 while the breaker showed the fault landed).
if grep -q 'INJECT-FAILED' "$EVIDENCE/fault-injection.log" 2>/dev/null; then
  set_verdict ERROR 17 "the fault could not be injected or removed (see fault-injection.log)"
else
  case "$rc" in
    0)   if [ -n "$samples_problem" ]; then set_verdict FAIL 18 "the client gates passed but the stack did not: $samples_problem"
         else set_verdict PASS 0 "the fault's expected outcomes held"; fi ;;
    1)   set_verdict FAIL 1 "$fail_reason" ;;
    2)   set_verdict FAIL 2 "scenario aborted: $abort_reason" ;;
    124) set_verdict FAIL 124 "driver timeout after ${DRIVER_LIMIT_MIN} min" ;;
    *)   set_verdict FAIL "$rc" "scenario exited $rc" ;;
  esac
fi
finish
exit "$verdict_rc"
