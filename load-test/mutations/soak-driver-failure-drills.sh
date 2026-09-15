#!/usr/bin/env bash
# Deliberate failure drills for the soak harness, run-soak.sh and its waiter (review of the 15 September soak).
# Each drill plants one fault in a short run and requires: exactly one TERMINAL line, a non-zero exit code that
# matches, the waiter seeing the terminal line, and nothing left running afterwards. Runs on the soak host.
set -uo pipefail
LT="$(cd "$(dirname "$0")/.." && pwd)"
ROOT="${DRILL_OUT:-$LT/out/driver-drills}"
mkdir -p "$ROOT"
failures=0
verdict() { printf '%s\t%s\n' "$1" "$2" | tee -a "$ROOT/verdicts.tsv"; [ "$1" = PASS ] || failures=$((failures + 1)); }

waiter() {   # the waiter contract from run-soak.sh, with a ceiling so the drill itself cannot hang
  local status="$1" deadline=$((SECONDS + 1800))
  until grep -q '^TERMINAL ' "$status" 2>/dev/null; do
    [ "$SECONDS" -gt "$deadline" ] && return 1
    sleep 5
  done
}

drill() {   # drill <name> <expected-rc-pattern> <expected-verdict-word> <env...> -- <fault command run in background or empty>
  local name="$1" expect_rc="$2" expect_word="$3"; shift 3
  local envs=()
  while [ "$1" != "--" ]; do envs+=("$1"); shift; done
  shift
  local fault="$*"
  local ev="$ROOT/$name"
  rm -rf "$ev"; mkdir -p "$ev"
  echo "=== drill $name"
  ( cd "$LT" && env EVIDENCE="$ev" PROJECT="drill$name" WARMUP_MIN=1 SOAK_MIN=1 RPS=20 "${envs[@]}" ./run-soak.sh > "$ev/driver.out" 2>&1; echo $? > "$ev/driver.rc" ) &
  local driver=$!
  if [ -n "$fault" ]; then
    ( bash -c "$fault" > "$ev/fault.out" 2>&1 ) &
  fi
  if waiter "$ev/status"; then verdict PASS "$name.waiter_saw_terminal"; else verdict FAIL "$name.waiter_saw_terminal"; fi
  wait "$driver"
  local rc; rc="$(cat "$ev/driver.rc")"
  [ "$(grep -c '^TERMINAL ' "$ev/status")" = 1 ] && verdict PASS "$name.exactly_one_terminal" || verdict FAIL "$name.exactly_one_terminal"
  echo "$rc" | grep -Eq "^($expect_rc)$" && verdict PASS "$name.exit_code_$rc" || verdict FAIL "$name.exit_code_$rc(expected $expect_rc)"
  grep -q "^TERMINAL $expect_word " "$ev/status" && verdict PASS "$name.terminal_is_$expect_word" \
    || verdict FAIL "$name.terminal_is_$(grep '^TERMINAL ' "$ev/status" | cut -d' ' -f2)(expected $expect_word)"
  [ "$rc" != 0 ] && verdict PASS "$name.nonzero_exit" || verdict FAIL "$name.nonzero_exit"
  sleep 3
  local left; left="$(pgrep -f 'gateway-.*\.jar|dev.pointsman.loadtest' | wc -l)"
  [ "$left" = 0 ] && verdict PASS "$name.nothing_left_running" || verdict FAIL "$name.nothing_left_running($left)"
  [ "$(docker ps -q --filter "label=com.docker.compose.project=drill$name" | wc -l)" = 0 ] \
    && verdict PASS "$name.no_containers_left" || verdict FAIL "$name.no_containers_left"
  cat "$ev/status"
}

# 1. Setup aborts (wrong admin credentials): the harness must exit 2 with the cause, not hang.
drill setup-abort 2 FAIL ADMIN_PASS=wrong-password --
# 2. The provider disappears during warmup: warmup requests fail, the warmup gate fails the run (exit 1) or, if nothing
#    completes, the progress watchdog stops it (exit 2).
drill warmup-fails '1|2' FAIL PROGRESS_STALL_SECONDS=45 -- 'sleep 75; docker stop drillwarmup-fails-wiremock-1'
# 3. The run outlives its deadline: the harness halts itself (exit 3).
drill deadline 3 FAIL DEADLINE_MARGIN_MIN=0 PROGRESS_STALL_SECONDS=600 --

echo "driver drills: $failures failed checks"
[ "$failures" = 0 ]
