#!/usr/bin/env bash
# SLICE S1 / U1: the synchronous reservation manifest's cost, measured against a MATCHED BASELINE.
#
# Two runs of the mixed profile at the qualified rate on the same host and fixture, ten measured minutes each:
#   baseline    run-soak.sh alone;
#   manifest    run-soak.sh with ManifestBenchmark running the representative manifest transactions (PREPARE, SETTLE,
#               ACK per simulated request, 200 rps, two caps) against the soak's own PostgreSQL through the measured
#               window, after seeding SEED_ROWS reservations and charges during the warmup for representative growth.
# Recorded: per-cohort request latency of both runs (the soak's own gates and result block), the transactions'
# latency histograms and pool wait, table and index sizes before and after, commits, and the Postgres container's
# CPU from the soak's resources.csv. What this establishes: the database-side cost at rate and its interference with
# the request path. What it does not: the request-path latency with the write IN LINE - that needs slice S2's write
# inside the gateway behind a flag; the harness prints the serial sum of the transaction medians as an ESTIMATE only.
# Usage: EVIDENCE=<root> ./run-manifest-benchmark.sh        (knobs: RPS 200, MINUTES 10, WARMUP_MIN 8, SEED_ROWS 4400000)
set -uo pipefail
cd "$(dirname "$0")"
ROOT="${EVIDENCE:?set EVIDENCE}"; RPS="${RPS:-200}"; MINUTES="${MINUTES:-10}"; WARMUP_MIN="${WARMUP_MIN:-8}"
SEED_ROWS="${SEED_ROWS:-4400000}"; MIX="${MIX:-sync=45,hit=15,sse=20,sse_slow=5,sse_cancel=5,sync_cancel=5,large=5}"
LOCK=/var/lock/pointsman-fault.lock
mkdir -p "$ROOT"; stamp() { date -u +%FT%TZ; }
say() { echo "$(stamp) $*" | tee -a "$ROOT/benchmark-status"; }

run_soak() {   # run_soak <dir>
  EVIDENCE="$1" RPS="$RPS" WARMUP_MIN="$WARMUP_MIN" SOAK_MIN="$MINUTES" PROJECT=soak SOAK_MIX="$MIX" \
    RECONCILE_MAX_ROWS=2000000 RECONCILE_HEAP=6g ./run-soak.sh > "$1/driver.log" 2>&1
}
result_lines() { awk '/SOAK RESULT/,0' "$1/soak.log" | grep -E "latency  |latency by cohort|VERDICT|store agreement" | cut -c1-220; }
pg_cpu() { awk -F, '$2=="soak-postgres-1" {gsub("%","",$3); v=$3+0; n++; s+=v; if (v>m) m=v} END {if (n) printf "postgres cpu avg %.1f%% max %.1f%% over %d samples\n", s/n, m, n}' "$1/resources.csv"; }

flock -n "$LOCK" true || { say "host lock held; not started"; exit 2; }
[ "$(docker ps -q | wc -l)" = 0 ] || { say "containers running; not started"; exit 2; }
say "identity: source $(cat ../source-commit.txt 2>/dev/null || echo unknown); harness $(sha256sum src/main/java/dev/pointsman/loadtest/ManifestBenchmark.java | cut -c1-16)"

# ── baseline ──
B="$ROOT/baseline"; mkdir -p "$B"; echo "$B" > /srv/pointsman-testing/CURRENT_RUN
say "baseline START ($MINUTES min measured at $RPS rps, warmup ${WARMUP_MIN} min)"
flock -n "$LOCK" bash -c "$(declare -f run_soak); RPS=$RPS WARMUP_MIN=$WARMUP_MIN MINUTES=$MINUTES MIX='$MIX'; run_soak '$B'"
say "baseline END: $(grep -m1 '^TERMINAL' "$B/status")"
result_lines "$B" | tee -a "$ROOT/benchmark-status"; pg_cpu "$B" | tee -a "$ROOT/benchmark-status"
sleep 30

# ── with the manifest load ──
M="$ROOT/manifest"; mkdir -p "$M" "$M/harness"; echo "$M" > /srv/pointsman-testing/CURRENT_RUN
say "manifest START"
( flock -n "$LOCK" bash -c "$(declare -f run_soak); RPS=$RPS WARMUP_MIN=$WARMUP_MIN MINUTES=$MINUTES MIX='$MIX'; run_soak '$M'" ) &
soak_pid=$!
# Wait for the stores, seed during the warmup, then load through the measured window.
for _ in $(seq 1 120); do grep -q '^SOAK ' "$M/status" 2>/dev/null && break; sleep 5; done
grep -q '^SOAK ' "$M/status" || { say "the soak never reached its measured phase; harness not started"; wait $soak_pid; exit 1; }
say "seeding $SEED_ROWS rows during the warmup"
OUT="$M/harness" taskset -c 0-2 mvn -q --no-transfer-progress exec:java -Dexec.mainClass=dev.pointsman.loadtest.ManifestBenchmark -Dexec.args="seed $SEED_ROWS" > "$M/harness/seed.log" 2>&1 < /dev/null
say "seed: $(tail -1 "$M/harness/manifest-benchmark.txt" 2>/dev/null | cut -c1-200)"
for _ in $(seq 1 240); do grep -q "soak $MINUTES min" "$M/soak.log" 2>/dev/null && break; sleep 2; done
say "measured window began; harness load START"
OUT="$M/harness" RPS="$RPS" MINUTES="$MINUTES" taskset -c 0-2 mvn -q --no-transfer-progress exec:java -Dexec.mainClass=dev.pointsman.loadtest.ManifestBenchmark -Dexec.args="load" > "$M/harness/load.log" 2>&1 < /dev/null
say "harness load END rc=$?"
wait $soak_pid
say "manifest END: $(grep -m1 '^TERMINAL' "$M/status")"
result_lines "$M" | tee -a "$ROOT/benchmark-status"; pg_cpu "$M" | tee -a "$ROOT/benchmark-status"
grep -E "PREPARE tx|SETTLE  tx|ACK     tx|pool wait|sizes|held|request-path estimate" "$M/harness/manifest-benchmark.txt" | tee -a "$ROOT/benchmark-status"
say "DONE"
