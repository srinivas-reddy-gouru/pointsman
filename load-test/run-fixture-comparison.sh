#!/usr/bin/env bash
# CONTROLLED FIXTURE COMPARISON for the recovery failure of 16 September.
#
# Every counter-fault run that passed (rerun, qualification, revalidation, overnight) used fixture version 2; every
# one that failed its recovery gates (three incident runs) used version 3. gateway/ and docker/ were byte-identical
# between those trees, so the fixture and the harness are what differ. This runs the SAME fault at the SAME profile
# on the SAME tree, one arm at a time, changing ONLY the fixture override and whether its receipts can be required:
#
#   v2  soak-fixture.compose.yml   --no-request-journal                     CAPTURE_RECEIPTS=off
#   v3  fault-fixture.compose.yml  --max-request-journal-entries 150000     CAPTURE_RECEIPTS=required
#   v4  receipts-fixture.compose.yml  journal, no bound (no per-request scan)  CAPTURE_RECEIPTS=required
#
# provider-path-sampler.py runs beside every arm identically (socket queues at each hop, per-thread-group CPU), so
# an arm that fails leaves contemporaneous evidence of where calls waited, not a reconstruction after traffic.
#
# Usage: ARMS="v2 v3" [FAULT=counter-latency] ./run-fixture-comparison.sh <evidence root>
# Arms run strictly in sequence under the fault lock. The sequence stops at the first arm that preserved its stores
# (ERROR 22) or left containers behind, because the next arm would collide with them.
set -uo pipefail
cd "$(dirname "$0")"
ROOT="${1:?evidence root directory}"
ARMS="${ARMS:-v2 v3}"
FAULT="${FAULT:-counter-latency}"
LOCK=/var/lock/pointsman-fault.lock
mkdir -p "$ROOT"; chmod 700 "$ROOT"
SEQ="$ROOT/sequence-status"
stamp() { date -u +%FT%TZ; }

for arm in $ARMS; do
  case "$arm" in
    v2) fixture=soak-fixture.compose.yml;    receipts=off;      journal_cap=150000 ;;
    v3) fixture=fault-fixture.compose.yml;   receipts=required; journal_cap=150000 ;;
    v4) fixture=receipts-fixture.compose.yml; receipts=required; journal_cap=0 ;;   # unbounded: no cap to judge
    *)  echo "ARM $arm UNKNOWN - stopping $(stamp)" >> "$SEQ"; exit 2 ;;
  esac
  E="$ROOT/$FAULT-fixture-$arm-$(date -u +%Y%m%dT%H%M%SZ)"
  mkdir -p "$E"; chmod 700 "$E"
  {
    echo "CONTROLLED COMPARISON ARM $arm of [$ARMS]: $FAULT, fixture $fixture, CAPTURE_RECEIPTS=$receipts, FIXTURE_JOURNAL_ENTRIES=$journal_cap."
    echo "Everything else is held identical across arms: tree, gateway source, harness, profile, sampler."
    echo "source=$(cat ../source-commit.txt 2>/dev/null || echo unknown)"
    echo "fixture sha256 $(sha256sum "$fixture" | cut -c1-64)"
    echo "mappings sha256 $(cat wiremock/mappings/*.json | sha256sum | cut -c1-64) ($(ls wiremock/mappings | tr '\n' ' '))"
    echo "comparison driver sha256 $(sha256sum "$0" | cut -c1-64); sampler sha256 $(sha256sum provider-path-sampler.py | cut -c1-64)"
    echo "harness manifest check: $(sha256sum -c --quiet ../harness-*.sha256 > /dev/null 2>&1 && echo matches || echo MISMATCH)"
  } > "$E/PROFILE.txt"
  echo "$E" > /srv/pointsman-testing/CURRENT_RUN
  echo "ARM $arm START $E $(stamp)" >> "$SEQ"

  EVIDENCE="$E" PROJECT=fault python3 provider-path-sampler.py > "$E/path-sampler.log" 2>&1 &
  sampler=$!
  # FIXTURE_DUMPS_AFTER_REMOVAL="60 90 120": thread dumps of the FIXTURE JVM (never the gateway under test) at those
  # offsets after the driver records the fault's removal. The WireMock image ships a JRE without jcmd or jstack, so
  # the dump is SIGQUIT, which the JVM prints to stdout; docker logs is read before teardown can discard it. Applied
  # identically to every arm of an invocation, and recorded in PROFILE.txt, because a dump is a brief safepoint.
  dumper=""
  if [ -n "${FIXTURE_DUMPS_AFTER_REMOVAL:-}" ]; then
    echo "fixture thread dumps at +${FIXTURE_DUMPS_AFTER_REMOVAL// /s, +}s after removal (SIGQUIT to the fixture JVM)" >> "$E/PROFILE.txt"
    (
      until grep -q '^fault removed ' "$E/facts.txt" 2>/dev/null; do
        grep -q '^TERMINAL ' "$E/status" 2>/dev/null && exit 0
        sleep 1
      done
      removed_at=$(date -d "$(sed -n 's/^fault removed //p' "$E/facts.txt" | head -1)" +%s)
      for offset in $FIXTURE_DUMPS_AFTER_REMOVAL; do
        while [ "$(date +%s)" -lt $((removed_at + offset)) ]; do sleep 0.5; done
        before=$(docker logs fault-wiremock-1 2>&1 | wc -l)
        docker kill -s QUIT fault-wiremock-1 > /dev/null 2>&1 || { echo "dump +$offset: fixture gone" >> "$E/fixture-dumps.log"; exit 0; }
        sleep 3
        docker logs fault-wiremock-1 2>&1 | tail -n +$((before + 1)) > "$E/fixture-threaddump-plus${offset}s.txt"
        echo "dump +${offset}s at $(date -u +%FT%TZ): $(grep -c 'java.lang.Thread.State' "$E/fixture-threaddump-plus${offset}s.txt") threads" >> "$E/fixture-dumps.log"
      done
    ) &
    dumper=$!
  fi
  EVIDENCE="$E" FAULT="$FAULT" PROJECT=fault RPS=200 LEDGER_ROWS=5000000 \
    FAULT_WARMUP_SECONDS=120 FAULT_STEADY_SECONDS=60 FAULT_SECONDS=120 FAULT_RECOVERY_SECONDS=180 \
    FIXTURE_OVERRIDE="$fixture" CAPTURE_RECEIPTS="$receipts" FIXTURE_JOURNAL_ENTRIES="$journal_cap" \
    flock -n "$LOCK" ./run-fault.sh > "$E/driver.log" 2>&1
  rc=$?
  # The driver publishes TERMINAL last; the sampler stops on it. A driver refused by the lock never wrote one.
  grep -q '^TERMINAL ' "$E/status" 2>/dev/null || echo "TERMINAL ERROR rc=$rc comparison driver: no terminal line (lock refused?) $(stamp)" >> "$E/status"
  wait "$sampler"
  [ -n "$dumper" ] && wait "$dumper"
  echo "ARM $arm END rc=$rc $(grep -m1 '^TERMINAL ' "$E/status" | cut -c1-160)" >> "$SEQ"

  left="$(docker ps -a --format '{{.Names}}' | grep -c '^fault-')"
  if [ "$rc" = 22 ] || [ "$left" != 0 ]; then
    echo "SEQUENCE STOPPED after arm $arm: rc=$rc, $left fault containers remain $(stamp)" >> "$SEQ"
    exit 3
  fi
  sleep 60   # let the host settle between arms: the next arm's seed would otherwise start on a warm write burst
done
echo "SEQUENCE COMPLETE $(stamp)" >> "$SEQ"
