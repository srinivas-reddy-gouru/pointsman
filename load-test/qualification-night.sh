#!/usr/bin/env bash
# THE QUALIFICATION NIGHT: the drills and the endurance run of the release qualification, one after another on ONE
# committed candidate, detached and recoverable from disk alone (the same discipline as overnight.sh).
#
#   $ROOT/status            one timestamped line per transition; the LAST line is exactly one of
#                             NIGHT PASS <stamp>                    every phase passed
#                             NIGHT FAIL <failed phases> <stamp>    at least one phase did not pass (the rest still ran)
#                             NIGHT DEAD <phase> <stamp>            the sequencer itself could not continue
#   $ROOT/<phase>/          each phase's own evidence (the child's own contract applies inside)
#   $ROOT/phases.tsv        phase, rc, seconds, terminal line
#
# PHASES (env PHASES, space-separated, in order; the default runs the whole night):
#   s6-drill          run-journal-replay-drill.sh with DRILL_MANIFEST=true - the crash/replay drill on OWED operations
#   backup-restore    run-backup-restore.sh: database restored with Redis retained, and with Redis lost
#   dependency-outage run-dependency-outage.sh: PostgreSQL stall, blackhole, pool lock; journal full and unwritable
#   fault-counter-pause fault-counter-latency fault-cache-latency fault-cache-threshold   run-fault.sh, one fault each
#   endurance         run-endurance.sh (1 h validation + 6 h soak) with the gap-closing knobs (ENDURANCE_* below)
#
# A failed phase is a FINDING, recorded, and the night continues to the next phase; a phase that overruns its
# deadline is killed as a process group and recorded DEAD-<phase>. The endurance stage runs last, whatever came before.
# Nothing here edits the candidate; the evidence directories are never reused.
set -uo pipefail
cd "$(dirname "$0")"
ROOT="${1:?evidence root}"
PHASES="${PHASES:-s6-drill backup-restore dependency-outage fault-counter-pause fault-counter-latency fault-cache-latency fault-cache-threshold endurance}"
LOCK=/var/lock/pointsman-fault.lock
mkdir -p "$ROOT"; chmod 700 "$ROOT"
STATUS="$ROOT/status"; PHASES_TSV="$ROOT/phases.tsv"
stamp() { date -u +%FT%TZ; }
say() { echo "$(stamp) $*" >> "$STATUS"; }
say "NIGHT start host=$(hostname) candidate=$(cat ../source-commit.txt 2>/dev/null || echo unrecorded)"
say "phases: $PHASES"
failed=""

# Endurance knobs (the gaps the six-hour soak declared): the L2 store sized so writes stay open for the whole run,
# near-context prompts under tokenizer mode with the model row declaring its encoding, slower readers. Applied to the
# ENDURANCE phase ONLY: the first night exported them for every phase, and the fault profiles ran under tokenizer mode
# with an eight-tokenization concurrency cap and a 1,000,000-document cache - not their qualified configuration.
ENDURANCE_ENV=(CACHE_MAX_DOCUMENTS="${ENDURANCE_CACHE_MAX_DOCUMENTS:-1000000}"
               CACHE_REDIS_MAXMEMORY="${ENDURANCE_CACHE_REDIS_MAXMEMORY:-4gb}"
               SOAK_LARGE_PROMPT_WORDS="${ENDURANCE_LARGE_PROMPT_WORDS:-35000}"
               SOAK_SLOW_PAUSE_MS="${ENDURANCE_SLOW_PAUSE_MS:-500}"
               SOAK_TOKEN_ENCODING="${ENDURANCE_TOKEN_ENCODING:-cl100k_base}"
               GATEWAY_EXTRA_ENV="${ENDURANCE_GATEWAY_EXTRA_ENV:-POINTSMAN_TOKENS_MODE=tokenizer POINTSMAN_TOKENS_MAX_CONCURRENT_TOKENIZATIONS=8}")

run_phase() {   # run_phase <name> <deadline minutes> <command...>
  local name="$1" deadline="$2"; shift 2
  local E="$ROOT/$name" pid pgid rc t0 terminal
  mkdir -p "$E"
  say "$name START (deadline ${deadline} min): $*"
  t0=$(date +%s)
  # Its own session, so a stall can be stopped as one group. The host lock is NOT held around a phase: the phases are
  # sequential here, each driver performs its own idle checks, the endurance runner takes the lock per stage itself,
  # and run-fault.sh's gate self-test needs the lock FREE for its endurance-runner cases (the first night held it
  # and every fault phase failed its self-test in a minute).
  EVIDENCE="$E" RESTORE_EVIDENCE_DIR="$E" OUTAGE_EVIDENCE_DIR="$E" setsid "$@" > "$E/driver.log" 2>&1 &
  pid=$!
  sleep 1
  pgid="$(ps -o pgid= -p "$pid" 2>/dev/null | tr -d ' ')"
  local end=$(( t0 + deadline * 60 ))
  while kill -0 "$pid" 2>/dev/null; do
    if [ "$(date +%s)" -gt "$end" ]; then
      say "$name OVERRAN its deadline; stopping process group ${pgid:-?}"
      [ -n "$pgid" ] && kill -TERM -- "-$pgid" 2>/dev/null; sleep 60
      [ -n "$pgid" ] && kill -KILL -- "-$pgid" 2>/dev/null; sleep 5
      break
    fi
    sleep 30
  done
  wait "$pid" 2>/dev/null; rc=$?
  terminal="$(grep -m1 '^TERMINAL' "$E/status" 2>/dev/null || grep -m1 '^SEQUENCE' "$E/sequence-status" 2>/dev/null || tail -1 "$E/verdicts.tsv" 2>/dev/null || echo none)"
  printf '%s\t%s\t%s\t%s\n' "$name" "$rc" "$(( $(date +%s) - t0 ))" "${terminal:0:200}" >> "$PHASES_TSV"
  say "$name END rc=$rc in $(( $(date +%s) - t0 ))s: ${terminal:0:220}"
  # Leftovers are the next phase's poison: say so, and give the host a moment.
  local live; live="$(docker ps --format '{{.Names}}' | grep -vE '^corpus-' | tr '\n' ' ')"
  [ -z "$live" ] || say "  containers still up after $name: $live"
  flock -n "$LOCK" true || say "  host lock still held after $name"
  [ "$rc" = 0 ] || failed="$failed $name"
  sleep 30
}

flock -n "$LOCK" true || { say "NIGHT DEAD launch: the host lock is held"; exit 2; }   # free at launch; never taken here
[ "$(docker ps --format '{{.Names}}' | grep -vcE '^corpus-')" = 0 ] || { say "NIGHT DEAD launch: containers are running"; exit 2; }

for phase in $PHASES; do
  case "$phase" in
    s6-drill)          DRILL_MANIFEST=true run_phase s6-drill 40 ./run-journal-replay-drill.sh ;;
    backup-restore)    run_phase backup-restore 60 ./run-backup-restore.sh ;;
    dependency-outage) run_phase dependency-outage 60 ./run-dependency-outage.sh ;;
    # Fixture VERSION 4 for every fault profile: version 3's bounded provider journal saturates the fixture after the
    # fault at the recovery rate (the 16 September finding; the counter faults were qualified on version 4), and the
    # night's first pass on the driver's version-3 default reproduced exactly that collapse.
    # Per-profile expectations, as overnight.sh set them for the 16 September qualification: a CACHE fault leaves
    # capped traffic SERVED (the counter store is healthy), and the threshold profile needs a cache small enough to
    # reach its threshold inside the run. The driver's own default (refused-503) is the counter faults' expectation.
    fault-counter-*)   FAULT="${phase#fault-}" FIXTURE_OVERRIDE="${FAULT_FIXTURE:-receipts-fixture.compose.yml}" run_phase "$phase" 75 ./run-fault.sh ;;
    fault-cache-latency)   FAULT=cache-latency CAPPED_UNDER_FAULT=served FIXTURE_OVERRIDE="${FAULT_FIXTURE:-receipts-fixture.compose.yml}" run_phase "$phase" 75 ./run-fault.sh ;;
    fault-cache-threshold) FAULT=cache-threshold CAPPED_UNDER_FAULT=served CACHE_MAX_DOCUMENTS=20000 FIXTURE_OVERRIDE="${FAULT_FIXTURE:-receipts-fixture.compose.yml}" run_phase "$phase" 75 ./run-fault.sh ;;
    endurance)         run_phase endurance 520 env "${ENDURANCE_ENV[@]}" ./run-endurance.sh "$ROOT/endurance" ;;
    *) say "unknown phase $phase: skipped"; failed="$failed $phase" ;;
  esac
done
if [ -z "$failed" ]; then say "NIGHT PASS"; exit 0; fi
say "NIGHT FAIL$failed"; exit 1
