#!/usr/bin/env bash
# Deliberate failure drills for the soak harness, run-soak.sh and its waiter (reviews of the 15 September soak and of
# 08a20a75). Each drill plants one fault in a short run and requires: exactly one TERMINAL line; a non-zero exit code
# that matches; the waiter seeing the terminal line; and, AT THE MOMENT the terminal line appears (no grace sleep),
# none of that run's processes or containers left. Runs on the soak host.
set -uo pipefail
LT="$(cd "$(dirname "$0")/.." && pwd)"
ROOT="${DRILL_OUT:-$LT/out/driver-drills}"
mkdir -p "$ROOT"
failures=0
verdict() { printf '%s\t%s\n' "$1" "$2" | tee -a "$ROOT/verdicts.tsv"; [ "$1" = PASS ] || failures=$((failures + 1)); }

# The waiter contract from run-soak.sh; on seeing TERMINAL it immediately snapshots what this run left behind.
waiter() {
  local ev="$1" project="$2" deadline=$((SECONDS + 1800))
  until grep -q '^TERMINAL ' "$ev/status" 2>/dev/null; do
    [ "$SECONDS" -gt "$deadline" ] && return 1
    sleep 1
  done
  local pids="" p left=0
  [ -f "$LT/.gateway-pids" ] && pids="$(tr '\n' ' ' < "$LT/.gateway-pids")"
  for p in $pids; do [ -d "/proc/$p" ] && left=$((left + 1)); done
  local group; group="$(grep -o 'harness process group: [0-9]*' "$ev/facts.txt" 2>/dev/null | grep -o '[0-9]*$')"
  [ -n "$group" ] && pgrep -g "$group" > /dev/null 2>&1 && left=$((left + 1))
  echo "$left" > "$ev/left-at-terminal"
  docker ps -aq --filter "label=com.docker.compose.project=$project" | wc -l | tr -d ' ' > "$ev/containers-at-terminal"
}

drill() {   # drill <name> <expected-rc-pattern> <expected-verdict-word> <expect-clean-at-terminal: yes|no> <env...> -- <fault>
  local name="$1" expect_rc="$2" expect_word="$3" expect_clean="$4"; shift 4
  local envs=()
  while [ "$1" != "--" ]; do envs+=("$1"); shift; done
  shift
  local fault="$*" ev="$ROOT/$name" project="drill$name"
  rm -rf "$ev"; mkdir -p "$ev"
  echo "=== drill $name"
  ( cd "$LT" && env EVIDENCE="$ev" PROJECT="$project" WARMUP_MIN=1 SOAK_MIN=1 RPS=20 "${envs[@]}" ./run-soak.sh > "$ev/driver.out" 2>&1; echo $? > "$ev/driver.rc" ) &
  local driver=$!
  [ -n "$fault" ] && ( bash -c "$fault" > "$ev/fault.out" 2>&1 ) &
  if waiter "$ev" "$project"; then verdict PASS "$name.waiter_saw_terminal"; else verdict FAIL "$name.waiter_saw_terminal"; fi
  wait "$driver"
  local rc; rc="$(cat "$ev/driver.rc")"
  [ "$(grep -c '^TERMINAL ' "$ev/status")" = 1 ] && verdict PASS "$name.exactly_one_terminal" || verdict FAIL "$name.exactly_one_terminal"
  echo "$rc" | grep -Eq "^($expect_rc)$" && verdict PASS "$name.exit_code_$rc" || verdict FAIL "$name.exit_code_$rc(expected $expect_rc)"
  grep -q "^TERMINAL $expect_word " "$ev/status" && verdict PASS "$name.terminal_is_$expect_word" \
    || verdict FAIL "$name.terminal_is_$(grep '^TERMINAL ' "$ev/status" | cut -d' ' -f2)(expected $expect_word)"
  [ "$rc" != 0 ] && verdict PASS "$name.nonzero_exit" || verdict FAIL "$name.nonzero_exit"
  if [ "$expect_clean" = yes ]; then
    [ "$(cat "$ev/left-at-terminal")" = 0 ] && verdict PASS "$name.no_processes_at_terminal" \
      || verdict FAIL "$name.no_processes_at_terminal($(cat "$ev/left-at-terminal"))"
    [ "$(cat "$ev/containers-at-terminal")" = 0 ] && verdict PASS "$name.no_containers_at_terminal" \
      || verdict FAIL "$name.no_containers_at_terminal($(cat "$ev/containers-at-terminal"))"
  else
    grep -q 'cleanup failed:' "$ev/status" && verdict PASS "$name.cleanup_failure_reported" \
      || verdict FAIL "$name.cleanup_failure_reported"
    grep -q 'run verdict was:' "$ev/status" && verdict PASS "$name.original_verdict_kept_in_reason" \
      || verdict FAIL "$name.original_verdict_kept_in_reason"
  fi
  # A drill that deliberately left gateways running stops them now, by recorded PID only.
  if [ -f "$LT/.gateway-pids" ]; then
    for p in $(cat "$LT/.gateway-pids"); do [ -d "/proc/$p" ] && kill "$p" 2>/dev/null; done
    sleep 5
  fi
  cat "$ev/status"
}

# 1. Setup aborts (wrong admin credentials): the harness exits 2 with the cause; clean at TERMINAL.
drill setup-abort 2 FAIL yes ADMIN_PASS=wrong-password --
# 2. The provider disappears during warmup: the warmup gate fails (1) or the progress watchdog stops it (2).
drill warmup-fails '1|2' FAIL yes PROGRESS_STALL_SECONDS=45 -- 'sleep 75; docker stop drillwarmup-fails-wiremock-1'
# 3. The run outlives its deadline: the harness halts itself (3).
drill deadline 3 FAIL yes DEADLINE_MARGIN_MIN=0 PROGRESS_STALL_SECONDS=600 --
# 4. Cleanup cannot be verified (gateways deliberately left running): ERROR 15, never the run's own verdict.
drill cleanup-fails 15 ERROR no DRILL_SKIP_GATEWAY_STOP=1 ADMIN_PASS=wrong-password --

echo "driver drills: $failures failed checks"
[ "$failures" = 0 ]
