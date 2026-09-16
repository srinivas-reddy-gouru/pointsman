#!/usr/bin/env bash
# THE HARNESS GATES, PROVED AGAINST FIXTURES WHOSE VERDICTS ARE KNOWN, before a run is allowed to trust them.
#
# Same reasoning as the spend-detector self-test inside run-fault.sh: a checker that has never been shown to FAIL
# is not evidence of anything when it passes. Every fixture below is a shape that once passed these gates and
# should not have - each one found by review, not by the gates themselves:
#
#   - a two-line "0" from `grep -c ... || echo 0`, which broke the numeric test it was fed to while that test's
#     own error was discarded, so an instrument that never saw the cancelled query read as clean;
#   - a cache guard that closed below its document cap, or for a reason other than `full`, which made a transient
#     store-check failure followed by expiry look identical to a real threshold cycle;
#   - a guard that reopened while its document count was unreadable, where awk's default 0 turned a missing
#     measurement into the strongest possible evidence of reduction;
#   - a fault window where the pool gauges never parsed but something answered, so missing telemetry read as a
#     healthy zero.
#
# The functions are EXTRACTED from run-fault.sh rather than copied, so this tests the text that actually runs.
# Exit 0 = every gate behaved; non-zero = a gate is not trustworthy and no run should rely on it.
set -uo pipefail
cd "$(dirname "$0")"
SRC=run-fault.sh
failures=0
note() { printf '  %-58s %s\n' "$1" "$2"; }
expect_empty() { if [ -z "$2" ]; then note "$1" "ok (silent)"; else note "$1" "FAIL - expected silence, got: $2"; failures=$((failures + 1)); fi; }
expect_match() {
  case "$2" in *"$3"*) note "$1" "ok (caught)" ;;
    *) note "$1" "FAIL - expected to catch '$3', got: ${2:-<silence>}"; failures=$((failures + 1)) ;;
  esac
}

# ── the count normaliser ─────────────────────────────────────────────────────────────────────────────────────
fail_setup() { return 1; }          # stub: require_count calls it, and here a rejection is the expected outcome
# shellcheck disable=SC1090
. <(awk '/^require_count\(\) \{/,/^\}/' "$SRC")
for good in 0 5 12345; do
  if (require_count "$good" x) 2>/dev/null; then note "require_count accepts [$good]" "ok"; else
    note "require_count accepts [$good]" "FAIL - a valid count was rejected"; failures=$((failures + 1)); fi
done
for bad in "" abc "0
0" " 1" "1 1"; do
  label="$(printf '%s' "$bad" | tr '\n' '/')"
  if (require_count "$bad" x) 2>/dev/null; then
    note "require_count rejects [${label:-<empty>}]" "FAIL - accepted an unusable count"; failures=$((failures + 1))
  else note "require_count rejects [${label:-<empty>}]" "ok"; fi
done
# The old idiom, kept as a CANARY: if this ever stops emitting two lines, the producer fixtures below stop
# testing anything and this says so rather than passing quietly.
old="$(printf 'nothing here' | grep -ciE 'sum\([a-z0-9_]*\.?cost_usd' || echo 0)"
[ "$(printf '%s\n' "$old" | wc -l | tr -d ' ')" = 2 ] \
  && note "the old 'grep -c || echo 0' idiom still emits two lines" "ok (the fixtures below still bite)" \
  || { note "the old idiom no longer reproduces" "FAIL - this fixture no longer tests anything"; failures=$((failures + 1)); }

# THE PRODUCER ITSELF, extracted and driven against a stubbed docker. The previous version of this file asserted
# a hand-written expression LABELLED "the shipped form" - which tests the resemblance, not the code: replacing
# spend_logged with an implementation that always emitted two zeros left all cases here passing.
# shellcheck disable=SC1090
. <(awk '/^spend_logged\(\) \{/,/^\}/' "$SRC")
PROJECT=stub
FAKE_RC=0
FAKE_LOG=''
docker() { [ "${1:-}" = logs ] || return 0; printf '%s' "$FAKE_LOG"; return "$FAKE_RC"; }
check_logged() {   # check_logged <label> <docker rc> <log text> <expected count> <expected status>
  FAKE_RC="$2"; FAKE_LOG="$3"
  local out st lines
  out="$(spend_logged)"; st=$?
  lines="$(printf '%s\n' "$out" | wc -l | tr -d ' ')"
  if [ "$st" = "$5" ] && { [ "$5" != 0 ] || { [ "$out" = "$4" ] && [ "$lines" = 1 ]; }; }; then
    note "$1" "ok"
  else
    note "$1" "FAIL - got [$out] ($lines line(s), status $st), wanted [$4] status $5"
    failures=$((failures + 1))
  fi
}
check_logged "spend_logged: no matching statements -> a single 0" 0 "nothing of interest here" "0" 0
check_logged "spend_logged: two matching statements -> 2" 0 "STATEMENT: select coalesce(sum(ue1_0.cost_usd), 0) from usage_events
STATEMENT: select coalesce(sum(u2_0.cost_usd), 0) from usage_events" "2" 0
check_logged "spend_logged: the alias-free spelling still matches" 0 "select sum(cost_usd) from usage_events" "1" 0
check_logged "spend_logged: an unreadable log reports failure, not zero" 1 "" "" 1
unset -f docker

# ── the sample gates ─────────────────────────────────────────────────────────────────────────────────────────
# shellcheck disable=SC1090
. <(awk '/^gate_samples\(\) \{/,/^\}/' "$SRC")
# shellcheck disable=SC1090
. <(awk '/^gate_cache_lifecycle\(\) \{/,/^\}/' "$SRC")
HDR='time,marker,spend_sums_running,spend_sums_executed,pg_active_backends,cache_evicted_keys,gw8080_pending,gw8080_active,gw8080_max,gw8080_breaker,gw8080_writes,gw8080_documents,gw8080_reason,gw8080_maxdocs,gw8080_seen,gw8081_pending,gw8081_active,gw8081_max,gw8081_breaker,gw8081_writes,gw8081_documents,gw8081_reason,gw8081_maxdocs,gw8081_seen'
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
gw() { echo "0.0,1.0,20.0,closed,$1,$2,$3,20000,yes"; }
mk() { d="$1"; shift; mkdir -p "$TMP/$d"; { echo "$HDR"; printf '%s\n' "$@"; } > "$TMP/$d/samples.csv"; }
run_cache() { EVIDENCE="$TMP/$1" FAULT=cache-threshold CACHE_MAX_DOCUMENTS=20000 gate_cache_lifecycle; }
run_samples() { EVIDENCE="$TMP/$1" gate_samples; }

mk c_good     "t,none,0,1,1,0,$(gw true 10000 open),$(gw true 10000 open)" "t,none,0,1,1,0,$(gw false 20737 full),$(gw false 20737 full)" "t,active,0,1,1,900,$(gw true 9990 open),$(gw true 9990 open)"
mk c_unread   "t,none,0,1,1,0,$(gw false 20737 full),$(gw false 20737 full)" "t,active,0,1,1,900,$(gw true NA open),$(gw true NA open)"
mk c_belowcap "t,none,0,1,1,0,$(gw false 1000 full),$(gw false 1000 full)"   "t,active,0,1,1,900,$(gw true 500 open),$(gw true 500 open)"
mk c_notfull  "t,none,0,1,1,0,$(gw false 20737 store_checks),$(gw false 20737 store_checks)" "t,active,0,1,1,900,$(gw true 9990 open),$(gw true 9990 open)"
mk c_noevict  "t,none,0,1,1,0,$(gw false 20737 full),$(gw false 20737 full)" "t,active,0,1,1,0,$(gw true 9990 open),$(gw true 9990 open)"
mk c_neverend "t,none,0,1,1,0,$(gw false 20737 full),$(gw false 20737 full)" "t,active,0,1,1,900,$(gw false 20737 full),$(gw false 20737 full)"
mk c_onlyB    "t,none,0,1,1,0,$(gw true 10000 open),$(gw false 20737 full)"  "t,active,0,1,1,900,$(gw true 11000 open),$(gw true 9990 open)"

mk c_empty    "t,none,0,1,1,0,$(gw false 20737 full),$(gw false 20737 full)" "t,active,0,1,1,900,$(gw true '' open),$(gw true '' open)"
mk c_junk     "t,none,0,1,1,0,$(gw false 20737 full),$(gw false 20737 full)" "t,active,0,1,1,900,$(gw true abc open),$(gw true abc open)"
mk c_negative "t,none,0,1,1,0,$(gw false 20737 full),$(gw false 20737 full)" "t,active,0,1,1,900,$(gw true -1 open),$(gw true -1 open)"
# EVERY eviction reading non-numeric, so the counter is never read at all. An earlier version of this fixture put
# a valid 0 in the first row, which set the baseline and then correctly refused the junk - a real catch, but of
# the "evicted no keys" condition rather than the unreadable-counter one it claimed to test.
mk c_badev    "t,none,0,1,1,abc,$(gw false 20737 full),$(gw false 20737 full)" "t,active,0,1,1,NA,$(gw true 9990 open),$(gw true 9990 open)"

expect_empty "cache: a complete closure/eviction/reopen cycle"        "$(run_cache c_good)"
expect_match "cache: reopened with an unreadable document count"      "$(run_cache c_unread)"   "never readable afterwards"
expect_match "cache: reopened with an EMPTY document count"           "$(run_cache c_empty)"    "never readable afterwards"
expect_match "cache: reopened with a non-numeric document count"      "$(run_cache c_junk)"     "never readable afterwards"
expect_match "cache: reopened with a NEGATIVE document count"         "$(run_cache c_negative)" "never readable afterwards"
expect_match "cache: the eviction counter never readable"             "$(run_cache c_badev)"    "never read"
expect_match "cache: closed below the configured cap"                 "$(run_cache c_belowcap)" "never at or above the cap"
expect_match "cache: closed for a reason other than full"             "$(run_cache c_notfull)"  "never closed cache writes with reason full"
expect_match "cache: index fell with no eviction at all"              "$(run_cache c_noevict)"  "evicted no keys"
expect_match "cache: closed and never reopened"                       "$(run_cache c_neverend)" "never reopened them"
expect_match "cache: only one replica completed the cycle"            "$(run_cache c_onlyB)"    "gateway A"

clean_rows() { for _ in 1 2 3 4 5 6; do echo "t,active,0,10,1,0,$(gw true 100 open),$(gw true 100 open)"; done; }
mk s_clean "t,none,0,10,1,0,$(gw true 100 open),$(gw true 100 open)" "$(clean_rows)"
mk s_unseen "t,none,0,10,1,0,$(gw true 100 open),$(gw true 100 open)" "t,active,0,10,1,0,NA,NA,NA,NA,NA,NA,NA,NA,no,$(gw true 100 open)"
mk s_sums "t,none,0,10,1,0,$(gw true 100 open),$(gw true 100 open)" "t,active,0,130,1,0,$(gw true 100 open),$(gw true 100 open)"
mk s_occupied "t,none,0,10,1,0,$(gw true 100 open),$(gw true 100 open)" "t,active,0,10,1,0,0.0,20.0,20.0,closed,true,100,open,20000,yes,0.0,20.0,20.0,closed,true,100,open,20000,yes"
mk s_nodb "t,none,0,10,1,0,$(gw true 100 open),$(gw true 100 open)" "t,active,NA,NA,1,0,$(gw true 100 open),$(gw true 100 open)"

expect_empty "samples: a clean fault window"                          "$(run_samples s_clean)"
expect_match "samples: pool metrics never read"                       "$(run_samples s_unseen)"   "went unobserved"
expect_match "samples: spend sums executed during the fault"          "$(run_samples s_sums)"     "EXECUTED"
expect_match "samples: pool fully checked out with no waiter sampled" "$(run_samples s_occupied)" "fully checked out"
expect_match "samples: spend-query counters unreadable"               "$(run_samples s_nodb)"     "went unread"

# ── the sequencer's phase-acceptance rule ────────────────────────────────────────────────────────────────────
# Reviewed 16 September: the rule accepted ANY child that exited zero, including one that published TERMINAL FAIL
# or no verdict at all, because the case fell through to `return "${rc:-1}"`. The recorded qualifications were
# unaffected (their own status files and exit codes genuinely say PASS), but the sequencer's protection for
# future runs was not there. These five cases are the ones that distinguish the rule from the bug.
say() { :; }   # phase_verdict logs through say(); silence it here
# shellcheck disable=SC1090
. <(awk '/^phase_verdict\(\) \{/,/^\}/' overnight.sh)
check_verdict() {   # check_verdict <label> <child rc> <status file contents> <expected exit>
  local d got; d="$(mktemp -d)"
  if [ -n "$3" ]; then printf '%s\n' "$3" > "$d/status"; else : > "$d/status"; fi
  phase_verdict "$d" "$2" fixture; got=$?
  rm -rf "$d"
  if [ "$got" = "$4" ]; then note "$1" "ok"
  else note "$1" "FAIL - returned $got, wanted $4"; failures=$((failures + 1)); fi
}
check_verdict "acceptance: exit 0 + TERMINAL PASS accepted"          0 "TERMINAL PASS rc=0 all gates passed" 0
check_verdict "acceptance: exit 0 + NO verdict rejected"             0 "" 47
check_verdict "acceptance: exit 0 + TERMINAL FAIL rejected"          0 "TERMINAL FAIL rc=1 a gate failed" 48
check_verdict "acceptance: exit 0 + TERMINAL ERROR rejected"         0 "TERMINAL ERROR rc=15 cleanup failed" 48
check_verdict "acceptance: exit 0 + contradictory verdicts rejected" 0 "TERMINAL PASS rc=0 a
TERMINAL FAIL rc=1 b" 46
check_verdict "acceptance: nonzero exit is never a pass"             3 "TERMINAL PASS rc=0 all gates passed" 3

# ── the reconciliation verdict mapping ───────────────────────────────────────────────────────────────────────
# reconcile.sh's own exit codes were proved directly (clean 0, violating 30, incomplete 31). What that does NOT
# prove is the half that decides the run: finish() turning those codes into a verdict. A wrapper with correct
# exit codes and a driver that ignores them is the same defect as the sequencer that accepted any child exiting
# zero - the gate exists, and nothing consults it.
# shellcheck disable=SC1090
. <(awk '/^reconcile_evidence\(\) \{/,/^\}/' "$SRC")
probe_reconcile() {   # $1 = the exit code a stubbed reconcile.sh returns; prints the resulting reconcile_problem
  local d out; d="$(mktemp -d)"
  printf '#!/bin/sh\nexit %s\n' "$1" > "$d/reconcile.sh"; chmod +x "$d/reconcile.sh"
  out="$( cd "$d"; EVIDENCE="$d"; reconcile_problem=""; reconcile_evidence; printf '%s' "$reconcile_problem" )"
  rm -rf "$d"
  printf '%s' "$out"
}
expect_empty "reconcile: rc=0 leaves the traffic verdict alone"   "$(probe_reconcile 0)"
expect_match "reconcile: rc=30 fails the run"                     "$(probe_reconcile 30)" "rule violations"
expect_match "reconcile: rc=31 fails the run"                     "$(probe_reconcile 31)" "incomplete inputs"
expect_match "reconcile: rc=40 fails the run"                     "$(probe_reconcile 40)" "did not reach a verdict"
expect_match "reconcile: an unexpected rc is never silently fine" "$(probe_reconcile 7)"  "did not reach a verdict"

# CANARY: if the probe never actually invokes the stub, every case above passes vacuously - an empty
# reconcile_problem would read as "rc=0 accepted" whether or not a single line of the function ran.
canary_d="$(mktemp -d)"
printf '#!/bin/sh\nexit 30\n' > "$canary_d/reconcile.sh"; chmod +x "$canary_d/reconcile.sh"
( cd "$canary_d"; EVIDENCE="$canary_d"; reconcile_problem=""; reconcile_evidence )
if grep -q "reconciliation rc=30" "$canary_d/facts.txt" 2>/dev/null; then
  note "reconcile: the probe really runs the shipped function" "ok"
else
  note "reconcile: the probe really runs the shipped function" "FAIL - no rc line in facts.txt, the cases above prove nothing"
  failures=$((failures + 1))
fi
rm -rf "$canary_d"

if [ "$failures" -ne 0 ]; then
  echo "GATE SELF-TEST FAILED: $failures case(s) - the gates are not trustworthy, so no run may rely on them"
  exit 1
fi
echo "gate self-test: all cases behaved"
