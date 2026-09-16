#!/usr/bin/env bash
# THE OVERNIGHT SEQUENCER: four fault qualifications, then - only if every one of them passed - the four-hour soak.
#
# It exists because the qualification and the soak together run for about five hours, far longer than any session
# that launches them. Everything here is therefore designed to be recoverable from disk alone:
#
#   $ROOT/status        durable progress, one timestamped line per transition, and exactly ONE terminal line
#                       published LAST:  TERMINAL <PASS|FAIL|ERROR> rc=<n> <reason>
#   $ROOT/overnight.pid this driver's pid, used to refuse a second copy
#   $ROOT/repo/         the FROZEN candidate; nothing in it is edited after the run starts
#   $ROOT/evidence/<phase>/   one directory per attempt, including failed ones, never reused
#
#   A waiter polls:     until grep -q '^TERMINAL ' "$ROOT/status"; do sleep 60; done
#
# EXIT CODES  0 only when every phase passed. 40 = another driver or a live workload is already running;
#             41 = the frozen snapshot does not match its recorded checksum; 42 = preflight failed (compile or
#             the harness gate self-test); 43 = a qualification failed, so the soak was NOT started;
#             44 = the soak failed; 45 = a phase stalled and was terminated after diagnostics were captured.
#
# WHAT IT WILL NOT DO
#   - advance to the soak on anything short of four qualification passes;
#   - reuse an evidence directory, so a failed attempt is never overwritten by its retry;
#   - report PASS before each phase has verified its own cleanup (both sub-drivers publish TERMINAL last);
#   - kill a phase without first capturing thread dumps, container state and the tail of its evidence.
set -uo pipefail
cd "$(dirname "$0")"
HARNESS_DIR="$(pwd)"

ROOT="${OVERNIGHT_ROOT:-/srv/pointsman-testing/overnight}"
STATUS="$ROOT/status"
SNAPSHOT_SHA="${SNAPSHOT_SHA:-}"
RPS="${RPS:-200}"
LEDGER_ROWS="${LEDGER_ROWS:-5000000}"
SOAK_MIN="${SOAK_MIN:-240}"
WARMUP_MIN="${WARMUP_MIN:-5}"
QUAL_DEADLINE_MIN="${QUAL_DEADLINE_MIN:-45}"
SOAK_DEADLINE_MIN="${SOAK_DEADLINE_MIN:-330}"
STALL_MIN="${STALL_MIN:-12}"          # no progress in the phase's own status for this long = stalled
SKIP_SOAK="${SKIP_SOAK:-0}"

mkdir -p "$ROOT/evidence"
stamp() { date -u +%FT%TZ; }
say()   { echo "$(stamp)  $*" | tee -a "$STATUS" > /dev/null; }

verdict_word=""; verdict_rc=""; verdict_reason=""
set_verdict() { [ -n "$verdict_word" ] || { verdict_word="$1"; verdict_rc="$2"; verdict_reason="$3"; }; }
publish() {
  # ONE terminal line, last. Anything that reads this file can trust that nothing follows.
  echo "TERMINAL ${verdict_word:-ERROR} rc=${verdict_rc:-99} ${verdict_reason:-no verdict recorded} $(stamp)" >> "$STATUS"
  rm -f "$ROOT/overnight.pid"
  exit "${verdict_rc:-99}"
}

# ── duplicate-workload protection ────────────────────────────────────────────────────────────────────────────
if [ -f "$ROOT/overnight.pid" ] && kill -0 "$(cat "$ROOT/overnight.pid" 2>/dev/null)" 2>/dev/null; then
  echo "$(stamp)  REFUSED: overnight driver $(cat "$ROOT/overnight.pid") is already running" >> "$STATUS"
  exit 40
fi
echo $$ > "$ROOT/overnight.pid"
: > "$STATUS"
say "OVERNIGHT start  host=$(hostname)  harness=$HARNESS_DIR"
say "  clocks: UTC $(date -u +%FT%TZ) / Chicago $(TZ=America/Chicago date '+%F %T %Z')"

live="$(docker ps --format '{{.Names}}' | grep -E '^(soak|fault|qual|reval|rerun|gatechk|faultrun)-' | tr '\n' ' ')"
if [ -n "$live" ]; then
  set_verdict ERROR 40 "containers from another workload are still up: $live"
  say "  REFUSED: $live"; publish
fi
for other in /srv/pointsman-testing/*/run.pid /srv/pointsman-testing/*/runs.pid; do
  [ -f "$other" ] || continue
  case "$other" in "$ROOT/"*) continue ;; esac
  p="$(cat "$other" 2>/dev/null)"
  if [ -n "$p" ] && kill -0 "$p" 2>/dev/null; then
    set_verdict ERROR 40 "another validation driver is alive: pid $p ($other)"
    say "  REFUSED: pid $p from $other"; publish
  fi
done

# ── the frozen candidate ─────────────────────────────────────────────────────────────────────────────────────
if [ -n "$SNAPSHOT_SHA" ] && [ -f "$ROOT/candidate.tar" ]; then
  actual="$(sha256sum "$ROOT/candidate.tar" | awk '{print $1}')"
  if [ "$actual" != "$SNAPSHOT_SHA" ]; then
    set_verdict ERROR 41 "the frozen snapshot does not match its recorded checksum (want $SNAPSHOT_SHA, have $actual)"
    say "  REFUSED: checksum mismatch"; publish
  fi
  say "  candidate snapshot verified: $actual"
else
  say "  candidate snapshot checksum: NOT VERIFIED (SNAPSHOT_SHA unset or candidate.tar absent)"
fi
say "  gateway source: $(cat "$HARNESS_DIR/../source-commit.txt" 2>/dev/null || echo 'unrecorded')"

# ── diagnostics, captured BEFORE anything is killed ──────────────────────────────────────────────────────────
capture() {   # capture <evidence dir> <why>
  local e="$1" why="$2" d="$1/diagnostics"
  mkdir -p "$d"
  { echo "captured $(stamp): $why"; } > "$d/why.txt"
  docker ps -a > "$d/docker-ps.txt" 2>&1
  ps -eo pid,etime,time,pcpu,rss,args > "$d/processes.txt" 2>&1
  uptime > "$d/uptime.txt" 2>&1
  df -h > "$d/disk.txt" 2>&1
  free -m > "$d/memory.txt" 2>&1
  # THE GATEWAY JVMs, selected by what they actually are. The previous pattern matched any process whose command
  # line mentioned the path - which caught postgres backends and the driver's own shell, and captured ZERO thread
  # dumps on the one occasion diagnostics were needed. A thread dump is the single artefact that distinguishes a
  # wedged gateway from a watchdog misfiring, so it must not depend on a loose string match.
  # THE PIDS THE RUN ITSELF RECORDED come first: run-gateways.sh writes .gateway-pids, which is authoritative and
  # cannot drift with how the JVM happens to be launched. Verified against a live soak: the gateways run as
  # `/usr/bin/java ... ../gateway/target/gateway-0.1.0-SNAPSHOT.jar` with NO main class on the command line, so a
  # pattern like 'java .*GatewayApplication' matches nothing at all - which is how the previous capture produced
  # zero thread dumps. jcmd -l sees them (it reports the jar) and is the fallback; a name match is the last resort.
  local jvms
  jvms="$(cat "$HARNESS_DIR/.gateway-pids" 2>/dev/null | tr -d ' ' | head -4)"
  [ -z "$jvms" ] && jvms="$(jcmd -l 2>/dev/null | grep -iE 'gateway.*\.jar|GatewayApplication' | awk '{print $1}' | head -4)"
  [ -z "$jvms" ] && jvms="$(pgrep -f 'java .*gateway.*\.jar' 2>/dev/null | head -4)"
  echo "gateway JVM pids considered: ${jvms:-none}" >> "$d/why.txt"
  for pid in $jvms; do
    jcmd "$pid" Thread.print > "$d/threads-$pid.txt" 2>&1 || true
    jcmd "$pid" VM.native_memory summary > "$d/nmt-$pid.txt" 2>&1 || true
    jcmd "$pid" GC.heap_info > "$d/heap-$pid.txt" 2>&1 || true
  done
  # Liveness of the phase itself, independent of any filename this driver might guess wrong.
  ls -lat "$e" | head -20 > "$d/evidence-mtimes.txt" 2>&1 || true
  tail -100 "$e/status" > "$d/status-tail.txt" 2>&1 || true
  tail -200 "$e/samples.csv" > "$d/samples-tail.csv" 2>&1 || true
  say "    diagnostics captured to $d"
}

# ── one phase, with its own deadline and a PROGRESS watchdog ─────────────────────────────────────────────────
# The sub-drivers have internal timeouts; those bound total duration, not silence. A run that wedges with its
# clock still ticking would burn its whole deadline producing nothing, so progress is judged by whether the
# phase's own status file is still being written.
run_phase() {   # run_phase <name> <deadline_min> <command...>
  local name="$1" deadline="$2"; shift 2
  local e="$ROOT/evidence/$name"
  if [ -d "$e" ]; then
    e="$ROOT/evidence/${name}-retry-$(date -u +%H%M%S)"   # never overwrite a previous attempt
  fi
  mkdir -p "$e"
  say "PHASE $name -> $e (deadline ${deadline}m, stall ${STALL_MIN}m)"
  ( EVIDENCE="$e" "$@" > "$e/driver.out" 2>&1 ) &
  local pid=$! start now
  start=$(date +%s)
  while kill -0 "$pid" 2>/dev/null; do
    sleep 60
    now=$(date +%s)
    # PROGRESS IS ANY FILE IN THE EVIDENCE DIRECTORY BEING WRITTEN - not the status file growing.
    #
    # Both sub-drivers write status at PHASE TRANSITIONS only. A fault run transitions every few minutes so
    # watching status happened to work; a soak reaches LOAD and then runs silently for four hours while
    # samples.csv, the gateway logs and the harness log grow every few seconds. Judging progress by status
    # alone therefore declared a perfectly healthy soak stalled after thirteen minutes and killed it - the
    # watchdog destroying the run it existed to protect. The signal must be the evidence the phase actually
    # produces while it works.
    if [ -n "$(find "$e" -type f -newermt "-${STALL_MIN} min" -print -quit 2>/dev/null)" ]; then
      continue_check=fresh
    else
      say "  STALLED: $name wrote NOTHING anywhere in $e for ${STALL_MIN}m"
      capture "$e" "stalled: no file in the evidence directory written for ${STALL_MIN} minutes"
      kill -TERM "$pid" 2>/dev/null; sleep 20; kill -KILL "$pid" 2>/dev/null
      set_verdict FAIL 45 "$name stalled and was terminated after diagnostics"
      say "PHASE $name STALLED"; return 45
    fi
    if [ $(( now - start )) -gt $(( deadline * 60 )) ]; then
      say "  DEADLINE: $name exceeded ${deadline}m"
      capture "$e" "deadline: exceeded ${deadline} minutes"
      kill -TERM "$pid" 2>/dev/null; sleep 20; kill -KILL "$pid" 2>/dev/null
      set_verdict FAIL 45 "$name exceeded its ${deadline}m deadline"
      say "PHASE $name DEADLINE"; return 45
    fi
  done
  wait "$pid"; local rc=$?
  local terminal
  terminal="$(grep -m1 '^TERMINAL ' "$e/status" 2>/dev/null)"
  say "  $name exit=$rc"
  say "  $name ${terminal:-<no terminal line published>}"
  grep -E 'FAULT RESULT|GATE FAILED|VERDICT|SOAK RESULT' "$e"/*.log 2>/dev/null | sed -e 's/^.*[]] //' | head -12 \
    | while read -r l; do say "    $l"; done
  phase_verdict "$e" "$rc" "$name"
}

# THE ACCEPTANCE RULE, extracted so it can be tested without spawning a child. A phase passes only if BOTH its
# exit code and its own published verdict agree - and this used to SAY exactly that while doing the opposite: the
# case matched only TERMINAL PASS and then fell through to `return "${rc:-1}"`, which returns SUCCESS for any
# child that exited zero. A run that published TERMINAL FAIL, or none at all because the driver died before
# verifying cleanup, was accepted as a pass. The comment asserting the rule sat two lines above the code breaking
# it, which is why this now has fixtures rather than a comment.
#
# 46 = contradictory or duplicate verdicts (the contract allows exactly one, published last)
# 47 = exited zero without publishing a verdict
# 48 = exited zero but published a non-PASS verdict
phase_verdict() {   # phase_verdict <evidence dir> <child rc> <name>
  local e="$1" rc="$2" name="${3:-phase}" verdicts terminal
  verdicts="$(grep -c '^TERMINAL ' "$e/status" 2>/dev/null)" || verdicts=0
  case "$verdicts" in ''|*[!0-9]*) verdicts=0 ;; esac
  terminal="$(grep -m1 '^TERMINAL ' "$e/status" 2>/dev/null)"
  if [ "$verdicts" -gt 1 ]; then
    # The first line is not authoritative over a contradicting second, so neither is trusted.
    say "  $name REJECTED: $verdicts terminal lines published; the contract allows exactly one"
    return 46
  fi
  [ "$rc" -ne 0 ] && return "$rc"
  case "$terminal" in
    "TERMINAL PASS "*) return 0 ;;
    "")  say "  $name REJECTED: exited 0 without publishing a terminal verdict"; return 47 ;;
    *)   say "  $name REJECTED: exited 0 but published a non-PASS verdict: $terminal"; return 48 ;;
  esac
}

# ── preflight ────────────────────────────────────────────────────────────────────────────────────────────────
say "PHASE preflight"
cd "$HARNESS_DIR"
if ! timeout 20m mvn --no-transfer-progress -q compile > "$ROOT/preflight-compile.log" 2>&1; then
  set_verdict ERROR 42 "the harness did not compile: $(grep -m1 ERROR "$ROOT/preflight-compile.log" | cut -c1-160)"
  say "  compile FAILED"; publish
fi
say "  harness compiled"
if ! ./gate-selftest.sh > "$ROOT/preflight-gates.log" 2>&1; then
  set_verdict ERROR 42 "the harness gates failed their own self-test: $(grep -m2 FAIL "$ROOT/preflight-gates.log" | tr '\n' ' ')"
  say "  gate self-test FAILED"; publish
fi
say "  gate self-test: $(tail -1 "$ROOT/preflight-gates.log")"

# ── the four qualifications, in order, each gating the next ──────────────────────────────────────────────────
qual() {   # qual <name> <extra env assignments...>
  run_phase "$1" "$QUAL_DEADLINE_MIN" env PROJECT=qual RPS="$RPS" LEDGER_ROWS="$LEDGER_ROWS" \
    FAULT_WARMUP_SECONDS=120 FAULT_STEADY_SECONDS=60 FAULT_SECONDS=120 FAULT_RECOVERY_SECONDS=180 \
    "${@:2}" "$HARNESS_DIR/run-fault.sh"
}
failed=""
qual counter-pause   FAULT=counter-pause                                            || failed="counter-pause"
[ -z "$failed" ] && { qual counter-latency FAULT=counter-latency                    || failed="counter-latency"; }
[ -z "$failed" ] && { qual cache-latency   FAULT=cache-latency CAPPED_UNDER_FAULT=served || failed="cache-latency"; }
[ -z "$failed" ] && { qual cache-threshold FAULT=cache-threshold CAPPED_UNDER_FAULT=served CACHE_MAX_DOCUMENTS=20000 || failed="cache-threshold"; }

if [ -n "$failed" ]; then
  set_verdict FAIL 43 "qualification failed at $failed; the soak was NOT started"
  say "GATE: qualification incomplete - refusing to advance to the soak"
  publish
fi
say "GATE: all four qualifications passed"

if [ "$SKIP_SOAK" = 1 ]; then
  set_verdict PASS 0 "four qualifications passed; the soak was skipped by request"
  publish
fi

# ── the soak, only now ───────────────────────────────────────────────────────────────────────────────────────
say "PHASE soak (${SOAK_MIN}m measured after ${WARMUP_MIN}m warmup at ${RPS} rps)"
if run_phase soak "$SOAK_DEADLINE_MIN" env PROJECT=soak RPS="$RPS" WARMUP_MIN="$WARMUP_MIN" SOAK_MIN="$SOAK_MIN" \
     JOURNAL=on OTEL_ENABLED=false "$HARNESS_DIR/run-soak.sh"; then
  set_verdict PASS 0 "four qualifications and the four-hour soak passed"
else
  set_verdict FAIL 44 "the soak did not pass; its evidence and diagnostics are under $ROOT/evidence/soak"
fi
publish
