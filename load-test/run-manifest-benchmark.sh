#!/usr/bin/env bash
# SLICE S1 / U1: the synchronous reservation manifest's cost, measured against a MATCHED BASELINE - AS A GATE.
#
# Two runs of the mixed profile at the qualified rate on the same host and fixture, ten measured minutes each:
#   baseline    run-soak.sh alone;
#   manifest    run-soak.sh with ManifestBenchmark running the representative manifest transactions against the
#               soak's own PostgreSQL, seeded during the warmup, started AT the gateway's measured window (the harness
#               waits for the instant the soak log records) and running through it.
# CONTRACT (review of 18 September: the first version logged every failure and exited 0 with "DONE"):
#   $EVIDENCE/benchmark-status  progress lines, then exactly one last line  BENCHMARK PASS | BENCHMARK FAIL <reason>
#   exit code                   0 only for BENCHMARK PASS; 41 the baseline failed; 42 the seed failed; 43 the measured
#                               window never began; 44 the harness load failed; 45 the manifest soak failed; 2 setup
# Every wait is bounded; evidence is never deleted; both soaks keep run-soak.sh's own contract in their directories.
# What this establishes: the database-side cost at rate and its interference with the request path (per-cohort p99 of
# both runs; Postgres CPU computed over the gateway's measured window only). What it does not: the request-path
# latency with the write IN LINE - slice S2.
# Usage: EVIDENCE=<root> ./run-manifest-benchmark.sh    (knobs: RPS 200, MINUTES 10, WARMUP_MIN 8, SEED_ROWS 4400000)
# IN_LINE=1 (slice S2): the manifest run starts its GATEWAYS with POINTSMAN_BUDGET_MANIFEST_ENABLED=true, so the
# gateway itself writes the manifest in line with admission and settlement; no harness load runs. A sampler reads the
# gateways' manifest timers (/actuator/prometheus, percentiles) and the table's state counts every 30 s through the
# measured window into manifest/harness/inline-samples.txt (a PRE-END view: the last sample precedes the drain). The
# gate is then the soak PASS plus manifest-coverage-check.py over the POST-DRAIN capture: every measured served request
# joined to its CAPS reservation rows, all SETTLED with exactly one charge each, both replicas present, and a positive
# settle-timer delta over the window on each replica; its exit code and its COVERAGE PASS line are both required.
# (The first gate compared a cumulative SETTLED count - warmup rows included, caps omitted - and exercised nothing.)
# Self-test (gate-selftest.sh): BENCH_STUBS=<file> sources stubs for run_soak, seed_cmd, load_cmd and the window wait.
set -uo pipefail
cd "$(dirname "$0")"
ROOT="${EVIDENCE:?set EVIDENCE}"; RPS="${RPS:-200}"; MINUTES="${MINUTES:-10}"; WARMUP_MIN="${WARMUP_MIN:-8}"
SEED_ROWS="${SEED_ROWS:-4400000}"; CAPS="${CAPS:-2}"; MIX="${MIX:-sync=45,hit=15,sse=20,sse_slow=5,sse_cancel=5,sync_cancel=5,large=5}"
LOCK="${BENCH_LOCK:-/var/lock/pointsman-fault.lock}"; CURRENT_RUN_FILE="${CURRENT_RUN_FILE:-/srv/pointsman-testing/CURRENT_RUN}"
mkdir -p "$ROOT"; STATUS="$ROOT/benchmark-status"
stamp() { date -u +%FT%TZ; }
say() { echo "$(stamp) $*" | tee -a "$STATUS"; }
verdict_word=""; verdict_rc=""; verdict_reason=""; finished=0
finish() {   # the one terminal line, last; the exit code agrees with it
  [ "$finished" = 1 ] && exit "$verdict_rc"
  finished=1
  [ -n "$verdict_word" ] || { verdict_word=FAIL; verdict_rc=1; verdict_reason="driver stopped before a verdict"; }
  echo "BENCHMARK $verdict_word rc=$verdict_rc $verdict_reason $(stamp)" | tee -a "$STATUS"
  exit "$verdict_rc"
}
fail() { verdict_word=FAIL; verdict_rc=$1; verdict_reason="$2"; say "FAILED: $2"; finish; }
trap 'finish' EXIT
trap 'exit 130' INT TERM

IN_LINE="${IN_LINE:-0}"
run_soak() {   # run_soak <dir> [extra gateway env]  -> run-soak.sh's TERMINAL line decides
  EVIDENCE="$1" RPS="$RPS" WARMUP_MIN="$WARMUP_MIN" SOAK_MIN="$MINUTES" PROJECT=soak SOAK_MIX="$MIX" \
    GATEWAY_EXTRA_ENV="${2:-}" RECONCILE_MAX_ROWS=2000000 RECONCILE_HEAP=6g flock -n "$LOCK" ./run-soak.sh > "$1/driver.log" 2>&1
}
# In-line sampler: the gateways' manifest timers and the manifest table's state counts, every 30 s until the window ends.
inline_sampler() {   # inline_sampler <out file> <window start epoch ms>
  local end=$(( $2 / 1000 + MINUTES * 60 + 5 ))
  while [ "$(date +%s)" -lt "$end" ]; do
    { echo "== $(stamp)"
      for port in 8080 8081; do curl -fsS "http://localhost:$port/actuator/prometheus" 2>/dev/null | grep '^pointsman_budget_manifest' | sed "s/^/$port /"; done
      docker exec soak-postgres-1 psql -U postgres -d pointsman -qAt -c "select state, count(*) from counter_reservation where instance_id <> 'seed' group by state order by state" 2>/dev/null | sed 's/^/rows /'
    } >> "$1"
    sleep 30
  done
}
coverage_cmd() { python3 ./manifest-coverage-check.py "$1" --caps "$CAPS" --replicas 2; }   # the in-line gate proper
seed_cmd() { OUT="$1" taskset -c 0-2 mvn -q --no-transfer-progress exec:java -Dexec.mainClass=dev.pointsman.loadtest.ManifestBenchmark -Dexec.args="seed $SEED_ROWS" < /dev/null; }
load_cmd() { OUT="$1" RPS="$RPS" MINUTES="$MINUTES" taskset -c 0-2 mvn -q --no-transfer-progress exec:java -Dexec.mainClass=dev.pointsman.loadtest.ManifestBenchmark -Dexec.args="load $2" < /dev/null; }
# The gateway's measured window, from the soak log's own line ("[soak <iso>] soak N min…"): its epoch ms, or nothing.
window_start_ms() { grep -m1 "soak $MINUTES min" "$1/soak.log" 2>/dev/null | sed -E 's/^\[soak ([^]]+)\].*/\1/' | python3 -c 'import sys,datetime; t=sys.stdin.read().strip(); t=t[:26]+"Z" if len(t)>27 else t; print(int(datetime.datetime.strptime(t,"%Y-%m-%dT%H:%M:%S.%fZ").replace(tzinfo=datetime.timezone.utc).timestamp()*1000)) if t else None' 2>/dev/null; }
# shellcheck disable=SC1090
[ -n "${BENCH_STUBS:-}" ] && . "$BENCH_STUBS"
terminal_of() { grep -m1 '^TERMINAL' "$1/status" 2>/dev/null; }
result_lines() { awk '/SOAK RESULT/,0' "$1/soak.log" 2>/dev/null | grep -E "latency  |latency by cohort|VERDICT|store agreement" | cut -c1-220; }
# Postgres CPU over the measured window only: resources.csv rows are HH:MM:SS; the window is [start, start + MINUTES].
pg_cpu_window() {   # pg_cpu_window <stage dir> <window start epoch ms>
  local from to; from=$(date -u -d "@$(( $2 / 1000 ))" +%H:%M:%S); to=$(date -u -d "@$(( $2 / 1000 + MINUTES * 60 ))" +%H:%M:%S)
  awk -F, -v from="$from" -v to="$to" '$2=="soak-postgres-1" && $1>=from && $1<=to {gsub("%","",$3); v=$3+0; n++; s+=v; if (v>m) m=v} END {if (n) printf "postgres cpu over the measured window %s-%s: avg %.1f%% max %.1f%% (%d samples)\n", from, to, s/n, m, n; else print "postgres cpu: no samples in the window"}' "$1/resources.csv"
}

flock -n "$LOCK" true || fail 2 "host lock held"
[ "$(docker ps -q 2>/dev/null | wc -l)" = 0 ] || fail 2 "containers running"
say "identity: source $(cat ../source-commit.txt 2>/dev/null || echo unknown); harness sha256 $(sha256sum src/main/java/dev/pointsman/loadtest/ManifestBenchmark.java | cut -c1-16)"

# ── baseline ──
B="$ROOT/baseline"; mkdir -p "$B"; echo "$B" > "$CURRENT_RUN_FILE"
say "baseline START ($MINUTES min measured at $RPS rps, warmup $WARMUP_MIN min)"
run_soak "$B"
bt="$(terminal_of "$B")"; say "baseline END: ${bt:-no terminal line}"
case "$bt" in "TERMINAL PASS"*) ;; *) fail 41 "baseline did not pass: ${bt:-no terminal line}" ;; esac
bw="$(window_start_ms "$B")"; [ -n "$bw" ] || fail 41 "baseline: the measured window's start is not recorded"
result_lines "$B" | tee -a "$STATUS"; pg_cpu_window "$B" "$bw" | tee -a "$STATUS"
sleep "${BETWEEN_S:-30}"

# ── with the manifest load ──
M="$ROOT/manifest"; mkdir -p "$M/harness"; echo "$M" > "$CURRENT_RUN_FILE"
say "manifest START"
[ "$IN_LINE" = 1 ] && say "IN-LINE mode: gateways start with POINTSMAN_BUDGET_MANIFEST_ENABLED=true ${INLINE_EXTRA_ENV:-}; no harness load"
# INLINE_EXTRA_ENV: further gateway environment for the in-line stage (slice S4b: the applier and transaction-first).
run_soak "$M" "$([ "$IN_LINE" = 1 ] && echo "POINTSMAN_BUDGET_MANIFEST_ENABLED=true ${INLINE_EXTRA_ENV:-}")" & soak_pid=$!
for _ in $(seq 1 "${STORES_WAIT_TRIES:-120}"); do grep -q '^SOAK ' "$M/status" 2>/dev/null && break; kill -0 $soak_pid 2>/dev/null || break; sleep "${POLL_S:-5}"; done
grep -q '^SOAK ' "$M/status" 2>/dev/null || { wait $soak_pid; fail 45 "the manifest soak never reached its load phase: $(terminal_of "$M")"; }
say "seeding $SEED_ROWS rows during the warmup"
# (in-line mode: the gateways were started with the flag and created the tables; the seed finds them and fills them)
if ! seed_cmd "$M/harness" > "$M/harness/seed.log" 2>&1; then wait $soak_pid; fail 42 "seed failed (see manifest/harness/seed.log)"; fi
say "seed: $(grep -m1 'seeded' "$M/harness/manifest-benchmark.txt" 2>/dev/null | cut -c1-200)"
# The measurement barrier: the soak log's own window line, waited for with a bound, never assumed.
ws=""
for _ in $(seq 1 "${WINDOW_WAIT_TRIES:-300}"); do ws="$(window_start_ms "$M")"; [ -n "$ws" ] && break; kill -0 $soak_pid 2>/dev/null || break; sleep "${POLL_S:-2}"; done
[ -n "$ws" ] || { wait $soak_pid; fail 43 "the gateway's measured window never began (soak: $(terminal_of "$M"))"; }
say "measured window began at $(date -u -d "@$(( ws / 1000 ))" +%FT%TZ); $([ "$IN_LINE" = 1 ] && echo "in-line sampler START" || echo "harness load START aligned to it")"
if [ "$IN_LINE" = 1 ]; then
  inline_sampler "$M/harness/inline-samples.txt" "$ws"; lrc=0
  grep -q "pointsman_budget_manifest_seconds" "$M/harness/inline-samples.txt" 2>/dev/null || lrc=44
  say "in-line sampler END rc=$lrc ($(grep -c '^==' "$M/harness/inline-samples.txt" 2>/dev/null) samples)"
else
  load_cmd "$M/harness" "$ws" > "$M/harness/load.log" 2>&1; lrc=$?
  say "harness load END rc=$lrc: $(grep -m1 '^\[load.*TERMINAL' "$M/harness/manifest-benchmark.txt" 2>/dev/null | sed -E 's/^\[[^]]*\] //' | cut -c1-200)"
fi
wait $soak_pid
mt="$(terminal_of "$M")"; say "manifest END: ${mt:-no terminal line}"
[ "$lrc" = 0 ] || fail 44 "$([ "$IN_LINE" = 1 ] && echo "the in-line sampler saw no manifest timers" || echo "the harness load did not pass (rc=$lrc)")"
case "$mt" in "TERMINAL PASS"*) ;; *) fail 45 "the manifest soak did not pass: ${mt:-no terminal line}" ;; esac
result_lines "$M" | tee -a "$STATUS"; pg_cpu_window "$M" "$ws" | tee -a "$STATUS"
if [ "$IN_LINE" = 1 ]; then
  # The last sample: timers (count, sum, quantiles) per gateway and the rows by state; the gate on settled rows.
  last=$(grep -n '^==' "$M/harness/inline-samples.txt" | tail -1 | cut -d: -f1)
  sed -n "${last},\$p" "$M/harness/inline-samples.txt" | grep -E 'quantile|_count|^rows' | tee -a "$STATUS"
  say "in-line: the rows above are the last PRE-END sample (before the drain), not a reconciled count; the coverage check reads the post-drain capture"
  coverage_cmd "$M" > "$M/harness/coverage.txt" 2>&1; crc=$?
  tee -a "$STATUS" < "$M/harness/coverage.txt"
  { [ "$crc" = 0 ] && grep -q '^COVERAGE PASS$' "$M/harness/coverage.txt"; } \
    || fail 44 "the identity-level coverage check did not pass (rc=$crc; manifest/harness/coverage.txt)"
else
  grep -E "PREPARE tx|SETTLE  tx|ACK     tx|COMBINED|pool wait|sizes|window|SQL differences" "$M/harness/manifest-benchmark.txt" | tee -a "$STATUS"
fi
verdict_word=PASS; verdict_rc=0; verdict_reason="baseline and manifest runs passed; harness load passed"
exit 0
