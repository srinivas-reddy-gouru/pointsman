#!/usr/bin/env bash
# Direct provider-fixture capacity check (review of 08a20a75): before a gateway run relies on the fixture, prove the
# fixture alone sustains the soak's rate with headroom - same request shape, same delay distribution - while measuring
# the fixture container's CPU and the generator's CPU. No gateway, no PostgreSQL, no Redis.
#
# CONTRACT (same as run-soak.sh)
#   $EVIDENCE/status  progress lines, then exactly one final line, published LAST (after cleanup is verified):
#                     TERMINAL <PASS|FAIL|ERROR> rc=<n> <reason>
#   exit code         0 only when every rate in RATES passed. 1-3 = the rate test's own verdict at the first failing
#                     rate; 10 = the fixture did not start; 11 = pinning failed; 14 = compile failed; 15 = cleanup failed.
#
# KNOBS (env): RATES ("200 400") FIXTURE_SECONDS (180) FIXTURE_STREAM_PCT (0) PROJECT (fixture) CPUS_WIREMOCK (15) CPUS_HARNESS (0-3)
#              FIXTURE_OVERRIDE (soak-fixture.compose.yml; "none" = the shared docker-compose.yml fixture, version 1)
#              SAMPLE_SECONDS (2) EVIDENCE (required)
set -uo pipefail

cd "$(dirname "$0")"
: "${EVIDENCE:?set EVIDENCE to the evidence directory for this run}"
RATES="${RATES:-200 400}"; FIXTURE_SECONDS="${FIXTURE_SECONDS:-180}"; PROJECT="${PROJECT:-fixture}"
CPUS_WIREMOCK="${CPUS_WIREMOCK:-15}"; CPUS_HARNESS="${CPUS_HARNESS:-0-3}"
FIXTURE_OVERRIDE="${FIXTURE_OVERRIDE:-soak-fixture.compose.yml}"; SAMPLE_SECONDS="${SAMPLE_SECONDS:-2}"
mkdir -p "$EVIDENCE"
STATUS="$EVIDENCE/status"
: > "$STATUS"

files=(-f docker-compose.yml)
[ "$FIXTURE_OVERRIDE" != none ] && files+=(-f "$FIXTURE_OVERRIDE")
compose() { docker compose -p "$PROJECT" "${files[@]}" "$@"; }
stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$STATUS"; }

verdict_word=""; verdict_rc=""; verdict_reason=""
set_verdict() { if [ -z "$verdict_word" ]; then verdict_word="$1"; verdict_rc="$2"; verdict_reason="$3"; fi; }
HARNESS_PGID=""; SAMPLER_PID=""; finished=0
group_alive() { [ -n "$1" ] && pgrep -g "$1" > /dev/null 2>&1; }

stop_harness() {   # this run's generator only, by its recorded process group; prints what is left
  if [ -n "$SAMPLER_PID" ] && [ -d "/proc/$SAMPLER_PID" ]; then kill "$SAMPLER_PID" 2>/dev/null; fi
  if group_alive "$HARNESS_PGID"; then
    kill -TERM -- "-$HARNESS_PGID" 2>/dev/null
    for _ in $(seq 1 20); do group_alive "$HARNESS_PGID" || break; sleep 1; done
    group_alive "$HARNESS_PGID" && kill -KILL -- "-$HARNESS_PGID" 2>/dev/null && sleep 2
  fi
  group_alive "$HARNESS_PGID" && echo "harness-group:$HARNESS_PGID"
}

finish() {
  [ "$finished" = 1 ] && return
  finished=1
  local problem="" left remaining
  left="$(stop_harness)"
  [ -n "$left" ] && problem="$problem processes still running: $left;"
  compose logs --no-color > "$EVIDENCE/fixture.log" 2>&1 || true
  if ! compose down > "$EVIDENCE/fixture-down.log" 2>&1; then problem="$problem compose down failed;"; fi
  remaining="$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT" | tr '\n' ' ')"
  [ -n "${remaining// /}" ] && problem="$problem containers remain: $remaining;"
  echo "cleanup verified: ${problem:-yes}" >> "$EVIDENCE/facts.txt"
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
  lscpu 2>/dev/null | grep -E '^(Model name|CPU\(s\)|Hypervisor vendor)'
  echo "fixture files: ${files[*]} ($( [ "$FIXTURE_OVERRIDE" = none ] && echo 'fixture version 1' || grep -m1 -o 'VERSION [0-9]*' "$FIXTURE_OVERRIDE"))"
  echo "stream share: ${FIXTURE_STREAM_PCT:-0}% of requests stream=true (SSE stub; complete only at [DONE])"
  echo "rates: $RATES rps, $FIXTURE_SECONDS s each; generator host JVM (Maven exec, own process group) taskset $CPUS_HARNESS; wiremock cpuset $CPUS_WIREMOCK"
} > "$EVIDENCE/facts.txt"

step FIXTURE
compose up -d wiremock > "$EVIDENCE/fixture-up.log" 2>&1 || fail_setup 10 "fixture did not start"
up=0
for _ in $(seq 1 60); do
  code="$(curl -s -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' --data '{}' \
    http://localhost:8089/v1/chat/completions 2>/dev/null || true)"
  [ "$code" = 200 ] && up=1 && break
  sleep 1
done
[ "$up" = 1 ] || fail_setup 10 "fixture never answered 200"
docker update --cpuset-cpus "$CPUS_WIREMOCK" "$PROJECT-wiremock-1" > /dev/null || fail_setup 11 "fixture pinning failed"

step COMPILE
mvn --no-transfer-progress -q compile > "$EVIDENCE/harness-compile.log" 2>&1 \
  || fail_setup 14 "harness did not compile: $(grep -m1 -E 'ERROR.*\.java' "$EVIDENCE/harness-compile.log" | sed -e 's/^.*src/src/')"

TICKS="$(getconf CLK_TCK)"
for rate in $RATES; do
  step "RATE_$rate"
  mvn_log="$EVIDENCE/rate-$rate.log"
  setsid timeout --kill-after=30 "$(( FIXTURE_SECONDS / 60 + 6 ))m" taskset -c "$CPUS_HARNESS" \
    env FIXTURE_RPS="$rate" FIXTURE_SECONDS="$FIXTURE_SECONDS" \
    mvn --no-transfer-progress -q exec:java -Dexec.mainClass=dev.pointsman.loadtest.ProviderFixtureRateScenario \
    > "$mvn_log" 2>&1 &
  HARNESS_PGID=$!
  (
    echo "time,process,cpu_percent,memory" > "$EVIDENCE/resources-$rate.csv"
    last=""
    while true; do
      now="$(date -u +%T)"
      t=0
      for p in $(pgrep -g "$HARNESS_PGID" 2>/dev/null); do
        [ -r "/proc/$p/stat" ] && t=$(( t + $(awk '{print $14+$15}' "/proc/$p/stat") ))
      done
      [ -n "$last" ] && echo "$now,generator-group,$(( (t - last) * 100 / (TICKS * SAMPLE_SECONDS) )),-" >> "$EVIDENCE/resources-$rate.csv"
      last="$t"
      docker stats --no-stream --format "$now,{{.Name}},{{.CPUPerc}},{{.MemUsage}}" "$PROJECT-wiremock-1" 2>/dev/null \
        >> "$EVIDENCE/resources-$rate.csv"
      sleep "$SAMPLE_SECONDS"
    done
  ) &
  SAMPLER_PID=$!
  wait "$HARNESS_PGID"
  rc=$?
  kill "$SAMPLER_PID" 2>/dev/null
  SAMPLER_PID=""
  result="$(grep -m1 'FIXTURE RESULT' "$mvn_log" | sed -e 's/^.*[]] //')"
  verdict="$(grep -m1 'VERDICT' "$mvn_log" | sed -e 's/^.*[]] //')"
  echo "rate $rate rc=$rc | $result | $verdict" | tee -a "$EVIDENCE/summary.txt"
  if [ "$rc" != 0 ]; then
    set_verdict FAIL "$rc" "rate $rate: $verdict"
    break
  fi
done
set_verdict PASS 0 "fixture sustained $RATES rps for $FIXTURE_SECONDS s each"
finish
exit "$verdict_rc"
