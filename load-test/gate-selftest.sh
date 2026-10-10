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
# reconcile_evidence and the capture gate live in the shared library both drivers source, so this sources the same
# text the drivers run rather than a copy of it.
# shellcheck disable=SC1091
. ./evidence-capture.sh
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

# ── the samples.csv layout the gates read BY POSITION ─────────────────────────────────────────────────────────
# The gates above take their columns by number, and their fixtures were written by hand against the same numbers -
# so when the driver's header gained two columns inside each replica block, gates and fixtures still agreed with
# each other while the real file had moved: "seen" at column 15 became a gauge value. This reads the header the
# DRIVER actually writes and checks every position the gates depend on, so the layout cannot drift unnoticed.
real_hdr="$(grep -m1 'echo "time,marker' "$SRC" | sed 's/^[^"]*"//; s/".*$//')"
check_col() {   # check_col <position> <name the gates assume>
  local got; got="$(printf '%s\n' "$real_hdr" | cut -d, -f"$1")"
  if [ "$got" = "$2" ]; then note "samples layout: column $1 is $2" "ok"
  else note "samples layout: column $1 is $2" "FAIL - the driver writes '$got' there"; failures=$((failures + 1)); fi
}
check_col 6 cache_evicted_keys
check_col 7 gw8080_pending;  check_col 11 gw8080_writes;  check_col 12 gw8080_documents
check_col 13 gw8080_reason;  check_col 14 gw8080_maxdocs; check_col 15 gw8080_seen
check_col 16 gw8081_pending; check_col 20 gw8081_writes;  check_col 21 gw8081_documents
check_col 22 gw8081_reason;  check_col 23 gw8081_maxdocs; check_col 24 gw8081_seen
if [ "$(printf '%s\n' "$real_hdr" | cut -d, -f1-24)" = "$HDR" ]; then
  note "samples layout: the fixtures' header is the driver's first 24 columns" "ok"
else
  note "samples layout: the fixtures' header is the driver's first 24 columns" "FAIL - fixtures and driver disagree"
  failures=$((failures + 1))
fi

# ── the evidence capture gate (review of 16 September) ───────────────────────────────────────────────────────
# Four defects, each of which let a run destroy or misread its only evidence and still pass: psql status lines
# (BEGIN, SET) written ahead of the CSV header; a failed dump overlooked because the CSVs were readable; a
# snapshot that silently fell back to independently timed exports; journal copy errors sent to /dev/null. These
# drive the SHIPPED capture_evidence against a stubbed database, so they test the text that runs.

csv_fixture() { local f; f="$(mktemp)"; printf '%b' "$1" > "$f"; printf '%s' "$f"; }
f="$(csv_fixture 'BEGIN\nSET\nevent_id,request_id\n1,2\n')"
if csv_header_ok "$f" event_id; then note "capture: BEGIN/SET ahead of the header is refused" "FAIL - accepted"; failures=$((failures + 1))
else note "capture: BEGIN/SET ahead of the header is refused" "ok (caught)"; fi
f="$(csv_fixture 'id,event_id,request_id\n1,E1,R1\n')"
if csv_header_ok "$f" event_id; then note "capture: a real header naming its join column is accepted" "ok"
else note "capture: a real header naming its join column is accepted" "FAIL - rejected"; failures=$((failures + 1)); fi
f="$(csv_fixture 'id,request_id\n1,R1\n')"
if csv_header_ok "$f" event_id; then note "capture: a header missing its join column is refused" "FAIL - accepted"; failures=$((failures + 1))
else note "capture: a header missing its join column is refused" "ok (caught)"; fi
f="$(csv_fixture 'COPY 5\n')"
if csv_looks_like_header "$f"; then note "capture: a bare command tag is not a header" "FAIL - accepted"; failures=$((failures + 1))
else note "capture: a bare command tag is not a header" "ok (caught)"; fi

probe_capture() {   # probe_capture <scenario> <journals required|off>  ->  "<capture_problem>|<manifest status line>"
  local tmp; tmp="$(mktemp -d)"
  (
    cd "$tmp" || exit 1
    SCEN="$1"; EVIDENCE="$tmp/ev"; STATUS="$tmp/ev/status"; PROJECT=stub; mkdir -p "$EVIDENCE"
    CAPTURE_RECEIPTS=required; CAPTURE_JOURNALS="$2"; CAPTURE_COUNTER_KEYS=off
    if [ "$2" = required ] && [ "$SCEN" != nojournals ]; then
      mkdir -p out/journal-8080 out/journal-8081; echo '{}' > out/journal-8080/R1.json
    fi
    stamp() { echo 2026-09-16T00:00:00Z; }
    sleep() { :; }
    docker() { return 0; }
    curl() {
      [ "$SCEN" = nocurl ] && return 22
      local total=1; [ "$SCEN" = partial ] && total=2
      printf '{"requests":[{"request":{"url":"/v1/chat/completions","loggedDate":1}}],"meta":{"total":%s},"requestJournalDisabled":false}' "$total"
    }
    compose() {
      [ "$1" = exec ] || return 0
      shift 3
      local cmd="$1" sql=""; shift
      case "$cmd" in
        rm) return 0 ;;
        cat) [ "$SCEN" = nosnap ] && return 1; printf '00000003-00000005-1\n' ;;
        pg_dump) if [ "$SCEN" = dumpfail ]; then echo "pg_dump: error" >&2; return 1; fi; printf 'PGDMP-stub-dump' ;;
        psql)
          while [ $# -gt 0 ]; do [ "$1" = -c ] && sql="$2"; shift; done
          if [ -z "$sql" ]; then cat > /dev/null; return 0; fi   # the snapshot holder reads its script from stdin
          case "$sql" in
            *pg_cancel_backend*) return 0 ;;
            *usage_events*) [ "$SCEN" = begin ] && printf 'BEGIN\nSET\n'; printf 'id,event_id,request_id\n1,E1,R1\n'
                            # A statement that fails after COPY has already written a valid-looking header and a row:
                            # only the exit status (ON_ERROR_STOP) can say the export is incomplete.
                            if [ "$SCEN" = exportfail ]; then echo "ERROR:  canceling statement due to conflict" >&2; return 3; fi ;;
            *provider_dispatches*) printf 'id,dispatch_id,request_id\n1,D1,R1\n' ;;
            *) printf 'id,scope_path\n' ;;
          esac ;;
      esac
    }
    capture_evidence
    printf '%s|%s' "$capture_problem" "$(grep '^capture status:' "$EVIDENCE/capture/manifest.txt")"
  )
  rm -rf "$tmp"
}
# CANARY: the clean scenario must reach COMPLETE, which only happens if the stubbed exports really ran and passed
# their header checks. A probe that never reached the database would read INCOMPLETE here, not silence.
expect_match "capture: complete evidence is COMPLETE (canary)"      "$(probe_capture ok required)"         "|capture status: COMPLETE"
expect_match "capture: a failed dump is not overlooked"            "$(probe_capture dumpfail required)"   "pg_dump;"
expect_match "capture: BEGIN/SET output fails the export"          "$(probe_capture begin required)"      "usage_events-header;"
expect_match "capture: no shared snapshot fails the capture"       "$(probe_capture nosnap required)"     "snapshot;"
expect_match "capture: mandatory receipts that fail are a failure" "$(probe_capture nocurl required)"     "provider-receipts;"
expect_match "capture: absent mandatory journals are a failure"    "$(probe_capture nojournals required)" "journal-8080-absent;"
expect_match "capture: receipts cut short by the page limit fail"  "$(probe_capture partial required)"    "provider-receipts-partial;"
expect_match "capture: a failed SQL export after a valid header fails" "$(probe_capture exportfail required)" "usage_events-export;"

probe_verdict() {   # probe_verdict <traffic word> <traffic rc> <capture_problem> <reconcile_problem> -> "<word> <rc>"
  ( verdict_word="$1"; verdict_rc="$2"; verdict_reason="traffic"; capture_problem="$3"; reconcile_problem="$4"
    apply_evidence_verdict; printf '%s %s' "$verdict_word" "$verdict_rc" )
}
expect_match "verdict: clean traffic + lost evidence is ERROR 22"          "$(probe_verdict PASS 0 "lost" "")"     "ERROR 22"
expect_match "verdict: failed traffic + lost evidence is still ERROR 22"   "$(probe_verdict FAIL 1 "lost" "")"     "ERROR 22"
expect_match "verdict: clean traffic + unreconciled accounting is FAIL 21" "$(probe_verdict PASS 0 "" "gap")"      "FAIL 21"
expect_match "verdict: lost evidence outranks a reconciliation failure"    "$(probe_verdict PASS 0 "lost" "gap")"  "ERROR 22"
expect_match "verdict: complete, reconciled evidence leaves PASS alone"    "$(probe_verdict PASS 0 "" "")"         "PASS 0"
if ( capture_problem="lost"; teardown_allowed ); then note "teardown: refused while evidence is incomplete" "FAIL - allowed"; failures=$((failures + 1))
else note "teardown: refused while evidence is incomplete" "ok (caught)"; fi
if ( capture_problem=""; teardown_allowed ); then note "teardown: allowed once evidence is complete" "ok"
else note "teardown: allowed once evidence is complete" "FAIL - refused"; failures=$((failures + 1)); fi

# ── reconcile.sh never overwrites an earlier verdict ──────────────────────────────────────────────────────────
# Found on a live proof run: a manual re-run after retry-capture replaced the driver's INCOMPLETE report in place, so
# the failed verdict survived only because reconcile.log happened to hold stdout. This runs the SHIPPED wrapper with
# a stub java on PATH (the wrapper only needs its cached classpath to exist) and checks both reports survive.
rot="$(mktemp -d)"
mkdir -p "$rot/tool/target/classes" "$rot/bin" "$rot/evid"
cp reconcile.sh "$rot/tool/"; echo "stub.jar" > "$rot/tool/target/reconciler-classpath.txt"
printf '#!/bin/sh\nfor a; do d="$a"; done\necho NEW > "$d/reconciliation.txt"\nexit 0\n' > "$rot/bin/java"; chmod +x "$rot/bin/java"
echo OLD > "$rot/evid/reconciliation.txt"; touch -d '2026-01-02 03:04:05 UTC' "$rot/evid/reconciliation.txt" 2>/dev/null
PATH="$rot/bin:$PATH" "$rot/tool/reconcile.sh" "$rot/evid" > /dev/null 2>&1; rot_rc=$?
if [ "$rot_rc" = 0 ] && [ "$(cat "$rot/evid/reconciliation.txt" 2>/dev/null)" = NEW ] \
   && [ "$(cat "$rot/evid"/reconciliation-*.txt 2>/dev/null)" = OLD ]; then
  note "reconcile: an earlier report is moved aside, not overwritten" "ok"
else
  note "reconcile: an earlier report is moved aside, not overwritten" "FAIL - rc=$rot_rc, files: $(ls "$rot/evid" | tr '\n' ' ')"
  failures=$((failures + 1))
fi
rm -rf "$rot"

# ── the journal drill's evidence contract (journal-drill-lib.sh) ──────────────────────────────────────────────
# The drill's first version deleted its volumes in an EXIT trap after a capture failure, suppressed cleanup errors and
# printed PASS before cleanup. These probe the SHIPPED library with stubbed compose/docker/psql, in a subshell.
# THE DRILL AS A PROCESS. Earlier cases sourced the library with stubs and read its variables; they could not see
# that the EXIT trap printed "ERROR rc=15" while the process exited 0, nor that preservation thawed the gateway. These
# run the real wrapper (run-journal-replay-drill.sh) with DRILL_SELFTEST_SCENARIO, and assert the process exit code,
# the status file and the recorded stub calls.
run_drill() {   # run_drill <scenario> [gateway state] -> "rc=<n>|<STATUS lines joined by ;>|unpause=<n>|down=<n>"
  local tmp rc; tmp="$(mktemp -d)"
  ( cd "$tmp" && EVIDENCE="$tmp/ev" DRILL_SELFTEST_SCENARIO="$1" STUB_GATEWAY_STATE="${2:-paused}" \
      "$OLDPWD/run-journal-replay-drill.sh" > "$tmp/out" 2>&1 ); rc=$?
  printf 'rc=%s|%s|unpause=%s|down=%s|%s' "$rc" "$(tr '\n' ';' < "$tmp/ev/status" 2>/dev/null)" \
    "$(grep -c '^UNPAUSE' "$tmp/ev/status" 2>/dev/null || true)" "$(grep -c '^DOWN' "$tmp/ev/status" 2>/dev/null || true)" \
    "$(tr '\n' ';' < "$tmp/out")"
}
terminal_lines() { printf '%s' "$1" | tr ';' '\n' | grep -c '^TERMINAL'; }
r_ok="$(run_drill ok)"; r_cap="$(run_drill capture-fail)"; r_clean="$(run_drill cleanup-fail)"; r_down="$(run_drill down-fail)"
r_crash="$(run_drill crash)"; r_term="$(run_drill terminated)"; r_stopfail="$(run_drill crash-stopfail)"
expect_match "drill process: a clean run exits 0 with TERMINAL PASS after DOWN"     "$r_ok"    "rc=0|"
expect_match "drill process: a clean run publishes PASS after cleanup"             "$r_ok"    "DOWN;TERMINAL PASS rc=0"
expect_match "drill process: an incomplete capture exits 22"                       "$r_cap"   "rc=22|"
expect_match "drill process: an incomplete capture is TERMINAL ERROR rc=22"        "$r_cap"   "TERMINAL ERROR rc=22"
expect_match "drill process: an incomplete capture preserves the stores"           "$r_cap"   "stores preserved"
expect_match "drill process: preservation leaves the gateway frozen (not thawed)"  "$r_cap"   "unpause=0|"
expect_match "drill process: preservation runs no compose down"                    "$r_cap"   "down=0|"
expect_match "drill process: a cleanup that leaves containers exits 15"            "$r_clean" "rc=15|"
expect_match "drill process: a cleanup that leaves containers is ERROR rc=15"      "$r_clean" "TERMINAL ERROR rc=15"
expect_match "drill process: a failed compose down exits 15, not 0"                "$r_down"  "rc=15|"
expect_match "drill process: a crash before a verdict exits nonzero"               "$r_crash" "rc=1|"
expect_match "drill process: a crash before a verdict says so"                     "$r_crash" "driver stopped before a verdict"
# review 56: a crash (ERROR) with complete capture is a FAILED fixture - stopped and retained, never torn down
expect_match "drill process: a crash with complete capture is stopped and retained" "$r_crash" "down=0|"
expect_match "drill process: a retained crash says so in its status"              "$r_crash" "failed fixture retained"
# review 57 F1: "stopped" is verified - a failed stop is a cleanup ERROR 15 carrying the drill's own verdict, never a
# claim that the fixture stopped, and never a fallback teardown
expect_match "drill process: a failed stop of a retained fixture exits 15"        "$r_stopfail" "rc=15|"
expect_match "drill process: a failed stop is not reported as stopped"            "$r_stopfail" "failed fixture NOT verified stopped"
expect_match "drill process: a failed stop keeps the drill's own verdict as context" "$r_stopfail" "drill verdict was: ERROR rc=1"
expect_match "drill process: a failed stop runs no compose down"                  "$r_stopfail" "down=0|"
expect_match "drill process: SIGTERM still publishes a verdict"                    "$r_term"  "TERMINAL ERROR rc=1 driver stopped before a verdict"
expect_match "drill process: SIGTERM exits with the verdict's code"                "$r_term"  "rc=1|"
for pair in "ok:$r_ok" "capture-fail:$r_cap" "cleanup-fail:$r_clean" "crash:$r_crash" "terminated:$r_term" "crash-stopfail:$r_stopfail"; do
  case "$(terminal_lines "${pair#*:}")" in 1) note "drill process: exactly one terminal line (${pair%%:*})" "ok" ;;
    *) note "drill process: exactly one terminal line (${pair%%:*})" "FAIL - $(terminal_lines "${pair#*:}") lines"; failures=$((failures + 1)) ;; esac
done
r_rq="$(run_drill retry-quiescent paused)"; r_rnq="$(run_drill retry-not-quiescent running)"
expect_match "drill process: retry-capture against a paused gateway completes (exit 0)" "$r_rq"  "rc=0|"
expect_match "drill process: retry-capture refuses a running gateway (exit 22)"         "$r_rnq" "rc=22|"
expect_match "drill process: retry-capture names the non-quiescent state"               "$r_rnq" "NOT quiescent"

# THE ENDURANCE RUNNER AS A PROCESS: its watchdog must stop a stalled stage's WHOLE session (the first version
# signalled a process group that did not exist), refuse a launch it cannot own, treat a missing terminal line as DEAD,
# and treat a PASS line beside a nonzero exit as a disagreement, not a pass. Each case runs the real run-endurance.sh
# with STAGE_CMD pointing at a scripted stage. Needs an idle host (no running containers, lock free), like a real run.
# R46-3 (review 46): the probes run the real runner on stub stages against an ISOLATED lock file (ENDURANCE_TEST_LOCK),
# never the host lock: a launcher that holds the host lock for this whole self-test (its exclusive host coordination)
# must not turn these probes into "host busy". They still need a coordinated host - the host lock free, or provably
# held by the process that launched this self-test (GATE_PARENT_LOCK_PID, checked with fuser) - because the stall
# probe kills stray `sleep 600` processes, which is only safe when no other workload can be running.
ENDURANCE_PROBE_LOCK="$(mktemp)"
HOST_LOCK="${GATE_HOST_LOCK:-/var/lock/pointsman-fault.lock}"   # overridable for the lock-arrangement control only
host_coordinated() {
  flock -n "$HOST_LOCK" true && return 0
  [ -n "${GATE_PARENT_LOCK_PID:-}" ] && fuser "$HOST_LOCK" 2>/dev/null | tr -s ' ' '\n' | grep -qx "$GATE_PARENT_LOCK_PID"
}
probe_endurance() {   # probe_endurance <scenario> -> "rc=<n>|<sequence-status joined by ;>|leftover=<n>|lock=<free|held>"
  local tmp rc stage; tmp="$(mktemp -d)"; stage="$tmp/stage.sh"
  case "$1" in
    pass)         cat > "$stage" <<'S'
#!/usr/bin/env bash
echo "INFRA t" >> "$EVIDENCE/status"; echo "SOAK t" >> "$EVIDENCE/status"
for i in 1 2 3; do echo "row$i" >> "$EVIDENCE/client-outcomes.csv"; sleep 1; done
echo "SOAK RESULT" >> "$EVIDENCE/soak.log"; echo "TERMINAL PASS rc=0 all gates passed (self-test)" >> "$EVIDENCE/status"; exit 0
S
    ;;
    pass-nonzero) cat > "$stage" <<'S'
#!/usr/bin/env bash
echo "SOAK t" >> "$EVIDENCE/status"; echo row >> "$EVIDENCE/client-outcomes.csv"; sleep 1
echo "TERMINAL PASS rc=0 all gates passed (self-test)" >> "$EVIDENCE/status"; exit 3
S
    ;;
    no-terminal)  cat > "$stage" <<'S'
#!/usr/bin/env bash
echo "SOAK t" >> "$EVIDENCE/status"; echo row >> "$EVIDENCE/client-outcomes.csv"; sleep 1; exit 0
S
    ;;
    stall)        cat > "$stage" <<'S'
#!/usr/bin/env bash
echo "SOAK t" >> "$EVIDENCE/status"; echo row >> "$EVIDENCE/client-outcomes.csv"
bash -c 'trap "" TERM; sleep 600' &    # a descendant that ignores TERM: only a KILL of the group removes it
sleep 600; wait
S
    ;;
    launch-fail)  cat > "$stage" <<'S'
#!/usr/bin/env bash
echo "TERMINAL PASS rc=0 (must never run)" >> "$EVIDENCE/status"; exit 0
S
    ;;
  esac
  chmod +x "$stage"
  local holder=""
  if [ "$1" = launch-fail ]; then ( flock "$ENDURANCE_PROBE_LOCK" sleep 30 ) & holder=$!; sleep 0.5; fi
  STAGE_CMD="$stage" ENDURANCE_TEST_LOCK="$ENDURANCE_PROBE_LOCK" WATCH_SECONDS=2 WARMUP_MIN=0 VALIDATION_MIN=1 SOAK_MIN=1 \
    GRACE_MIN=0 STOP_WAIT_S=3 BETWEEN_S=0 CURRENT_RUN_FILE="$tmp/current" ./run-endurance.sh "$tmp/root" > "$tmp/out" 2>&1; rc=$?
  [ -n "$holder" ] && { kill "$holder" 2>/dev/null; pkill -P "$holder" 2>/dev/null; wait "$holder" 2>/dev/null; }
  local leftover; leftover="$(pgrep -f "$tmp/stage.sh|sleep 600" | wc -l | tr -d ' ')"
  pkill -KILL -f "sleep 600" 2>/dev/null   # never leave a self-test process behind, whatever the runner did
  printf 'rc=%s|%s|leftover=%s|lock=%s' "$rc" "$(tr '\n' ';' < "$tmp/root/sequence-status" 2>/dev/null)" "$leftover" \
    "$(flock -n "$ENDURANCE_PROBE_LOCK" true && echo free || echo held)"
}
if [ "$(docker ps -q 2>/dev/null | wc -l | tr -d ' ')" = 0 ] && host_coordinated; then
  e_pass="$(probe_endurance pass)"; e_nz="$(probe_endurance pass-nonzero)"; e_nt="$(probe_endurance no-terminal)"
  e_stall="$(probe_endurance stall)"; e_lf="$(probe_endurance launch-fail)"
  expect_match "endurance: two passing stages are SEQUENCE PASS, exit 0"            "$e_pass"  "SEQUENCE PASS"
  expect_match "endurance: two passing stages exit 0"                               "$e_pass"  "rc=0|"
  expect_match "endurance: the stage's session/group is verified"                   "$e_pass"  "verified"
  expect_match "endurance: a PASS line beside a nonzero exit is not a pass"          "$e_nz"    "the two disagree"
  expect_match "endurance: a PASS line beside a nonzero exit is SEQUENCE FAIL"       "$e_nz"    "SEQUENCE FAIL validation-1h"
  expect_match "endurance: a PASS line beside a nonzero exit exits 1"               "$e_nz"    "rc=1|"
  expect_match "endurance: a driver without a terminal line is DEAD"               "$e_nt"    "SEQUENCE DEAD validation-1h"
  expect_match "endurance: a driver without a terminal line exits 2"               "$e_nt"    "rc=2|"
  expect_match "endurance: a stalled stage is stopped and DEAD"                    "$e_stall" "STALLED"
  expect_match "endurance: a stalled stage's session is gone afterwards"           "$e_stall" "leftover=0|"
  expect_match "endurance: a stalled stage's descendants did not survive the KILL" "$e_stall" "|lock=free"
  case "$e_stall" in *"STILL PRESENT"*|*"STILL HELD"*) note "endurance: nothing left behind after a stall" "FAIL - $e_stall"; failures=$((failures + 1)) ;;
    *) note "endurance: nothing left behind after a stall" "ok" ;; esac
  expect_match "endurance: a held host lock is DEAD at launch"                     "$e_lf"    "SEQUENCE DEAD launch: the host lock is held"
  expect_match "endurance: a held host lock exits 2"                               "$e_lf"    "rc=2|"
  case "$e_lf" in *"must never run"*) note "endurance: a refused launch runs no stage" "FAIL"; failures=$((failures + 1)) ;;
    *) note "endurance: a refused launch runs no stage" "ok" ;; esac
else
  note "endurance: runner cases" "NOT RUN - host not coordinated (containers running, or the host lock held by a process other than GATE_PARENT_LOCK_PID); rerun on an idle host or under the launcher's lock"
  failures=$((failures + 1))
fi

# THE MANIFEST BENCHMARK RUNNER AS A GATE (review of 18 September: the first version logged failing children and
# exited 0 with "DONE"). Each case runs the real run-manifest-benchmark.sh with stubbed children (BENCH_STUBS) and
# asserts the exit code and the single terminal line.
probe_benchmark() {   # probe_benchmark <scenario> [inline 0|1] -> "rc=<n>|<terminal lines joined by ;>|count=<terminal count>"
  local tmp rc; tmp="$(mktemp -d)"
  cat > "$tmp/stubs.sh" <<S
SCEN="$1"
inline_sampler() {   # in-line mode: the sampler's file, with or without a settle timer, per scenario
  mkdir -p "\$(dirname "\$1")"
  case "\$SCEN" in inline-no-samples) : > "\$1" ;; *) printf '== t\n8080 pointsman_budget_manifest_seconds_count{tx="settle"} 1\nrows SETTLED|1\n' > "\$1" ;; esac
}
coverage_cmd() {   # the identity-level check, stubbed: its exit code and its PASS line are both gated
  case "\$SCEN" in
    inline-coverage-fail) echo "COVERAGE FAIL 3 served measured request(s) have fewer than 2 reservation rows"; return 1 ;;
    inline-coverage-silent-zero) echo "coverage: something"; return 0 ;;
    *) echo "COVERAGE PASS"; return 0 ;;
  esac
}
run_soak() {   # writes a status with a terminal line and a soak.log with the window line, per scenario
  mkdir -p "\$1"; echo "INFRA t" > "\$1/status"; echo "SOAK t" >> "\$1/status"
  : > "\$1/resources.csv"
  case "\$SCEN:\$(basename "\$1")" in
    baseline-fail:baseline) echo "TERMINAL FAIL rc=41 gates failed" >> "\$1/status"; return 1 ;;
    no-window:manifest) echo "TERMINAL PASS rc=0" >> "\$1/status"; return 0 ;;
    soak-fail:manifest) echo "[soak 2026-09-18T00:00:00.000000Z] soak 10 min…" > "\$1/soak.log"; sleep 1; echo "TERMINAL FAIL rc=41 gates failed" >> "\$1/status"; return 1 ;;
    *) echo "[soak 2026-09-18T00:00:00.000000Z] soak 10 min…" > "\$1/soak.log"; echo "TERMINAL PASS rc=0 all gates passed" >> "\$1/status"; return 0 ;;
  esac
}
seed_cmd() { mkdir -p "\$1"; [ "\$SCEN" = seed-fail ] && { echo "seed exploded"; return 42; }; echo "[seed] seeded 1 rows" > "\$1/manifest-benchmark.txt"; return 0; }
load_cmd() { mkdir -p "\$1"; if [ "\$SCEN" = load-fail ]; then echo "[load t] TERMINAL FAIL 3 requests failed" >> "\$1/manifest-benchmark.txt"; return 42; fi; echo "[load t] TERMINAL PASS 1 requests" >> "\$1/manifest-benchmark.txt"; return 0; }
S
  ( cd "$OLDPWD" 2>/dev/null || true
    EVIDENCE="$tmp/ev" BENCH_STUBS="$tmp/stubs.sh" BENCH_LOCK="$tmp/lock" CURRENT_RUN_FILE="$tmp/current" BETWEEN_S=0 POLL_S=0.2 \
      STORES_WAIT_TRIES=10 WINDOW_WAIT_TRIES=5 MINUTES=10 IN_LINE="${2:-0}" ./run-manifest-benchmark.sh > "$tmp/out" 2>&1 ); rc=$?
  printf 'rc=%s|%s|count=%s' "$rc" "$(grep '^BENCHMARK' "$tmp/ev/benchmark-status" 2>/dev/null | tr '\n' ';')" "$(grep -c '^BENCHMARK' "$tmp/ev/benchmark-status" 2>/dev/null || true)"
}
b_pass="$(probe_benchmark pass)"; b_base="$(probe_benchmark baseline-fail)"; b_seed="$(probe_benchmark seed-fail)"
b_win="$(probe_benchmark no-window)"; b_load="$(probe_benchmark load-fail)"; b_soak="$(probe_benchmark soak-fail)"
expect_match "benchmark: all children passing is BENCHMARK PASS, exit 0"           "$b_pass" "rc=0|BENCHMARK PASS"
expect_match "benchmark: a failed baseline is BENCHMARK FAIL, exit 41"              "$b_base" "rc=41|BENCHMARK FAIL rc=41"
expect_match "benchmark: a failed seed is BENCHMARK FAIL, exit 42"                  "$b_seed" "rc=42|BENCHMARK FAIL rc=42"
expect_match "benchmark: a measured window that never begins is FAIL, exit 43"      "$b_win"  "rc=43|BENCHMARK FAIL rc=43"
expect_match "benchmark: a failed harness load is FAIL, exit 44"                    "$b_load" "rc=44|BENCHMARK FAIL rc=44"
expect_match "benchmark: a failed manifest soak is FAIL, exit 45"                   "$b_soak" "rc=45|BENCHMARK FAIL rc=45"
for pair in "pass:$b_pass" "baseline-fail:$b_base" "seed-fail:$b_seed" "no-window:$b_win" "load-fail:$b_load" "soak-fail:$b_soak"; do
  case "${pair#*:}" in *"|count=1") note "benchmark: exactly one terminal line (${pair%%:*})" "ok" ;;
    *) note "benchmark: exactly one terminal line (${pair%%:*})" "FAIL - ${pair#*:}"; failures=$((failures + 1)) ;; esac
done
# IN-LINE MODE (slice S2): the gate is the coverage check's exit code AND its PASS line, after a sampler that saw timers.
b_ip="$(probe_benchmark inline-pass 1)"; b_ins="$(probe_benchmark inline-no-samples 1)"
b_icf="$(probe_benchmark inline-coverage-fail 1)"; b_icz="$(probe_benchmark inline-coverage-silent-zero 1)"
expect_match "benchmark in-line: soak PASS + coverage PASS is BENCHMARK PASS"        "$b_ip"  "rc=0|BENCHMARK PASS"
expect_match "benchmark in-line: a sampler that saw no timers is FAIL 44"            "$b_ins" "rc=44|BENCHMARK FAIL rc=44"
expect_match "benchmark in-line: a failed coverage check is FAIL 44"                 "$b_icf" "rc=44|BENCHMARK FAIL rc=44"
expect_match "benchmark in-line: coverage exit 0 without a PASS line is FAIL 44"     "$b_icz" "rc=44|BENCHMARK FAIL rc=44"

# THE COVERAGE CHECK ITSELF (manifest-coverage-check.py), against fixtures whose verdicts are known. Each negative
# shape is one the first in-line gate (a cumulative SETTLED count plus present timer names) would have PASSED.
probe_coverage() {   # probe_coverage <scenario> -> "rc=<n>|<verdict line>"
  local d rc; d="$(mktemp -d)"; mkdir -p "$d/capture" "$d/harness"
  local phase=MEASURED r2rows=2 b2state=SETTLED dup="" inst2=gwB t8080b=20 t8081b=20 charge_b2=1
  local a1micros=35 a1key=k1 a1gen=1 a1ev=R1 b2key=k2 b2settled=35 dupmicros=35 orphan="" ownerless="" r2keys="k1 k2"
  case "$1" in
    warmup-only)          phase=WARMUP ;;
    zero-timers)          t8080b=10; t8081b=10 ;;
    one-inactive-replica) inst2=gwA ;;
    missing-counter-rows) r2rows=1 ;;
    duplicate-charges)    dup=yes ;;
    incomplete-drain)     b2state=ADMITTED; charge_b2=0 ;;
    wrong-amount)         a1micros=99000000 ;;          # ledger says 35 micros, the charge says 99,000,000
    wrong-counter)        a1key=k9 ;;                   # the charge names a counter its reservation row does not
    wrong-generation)     a1gen=7 ;;
    same-counter-twice)   b2key=k1 ;;                   # two reservation rows of one request naming one counter
    orphan-charge)        orphan=yes ;;                 # a charge whose reservation row does not exist
    wrong-event-id)       a1ev=E9 ;;                    # not the request's stable settlement identity
    ownerless-row)        ownerless=yes ;;              # a reservation row owned by no ledger request
    different-counters)   r2keys="k1 k3" ;;             # served requests do not all name the same counter set
    conflicting-duplicate) dup=yes; dupmicros=36 ;;      # duplicate charges that also disagree
  esac
  { echo "client_request_id,cohort,phase,replica,started_at_ms,latency_ms,http_status,error_code,id_echoed,cache_header,stream_chunks,stream_done,cancelled,prompt_chars"
    echo "c1,syc,$phase,A,1,5,200,(none),yes,(absent),0,no,no,10"; echo "c2,syc,$phase,B,1,5,200,(none),yes,(absent),0,no,no,10"
    echo "w1,syc,WARMUP,A,1,5,200,(none),yes,(absent),0,no,no,10"; } > "$d/client-outcomes.csv"
  { echo "id,status,error_type,origin,event_id,request_id,client_request_id,cost_usd"
    echo "1,200,,UPSTREAM,R1,R1,c1,0.000035"; echo "2,200,,UPSTREAM,R2,R2,c2,0.000035"; echo "3,200,,UPSTREAM,RW,RW,w1,0.000035"; } > "$d/capture/usage_events.csv"
  { echo "counter_reservation_id,request_id,instance_id,generation,counter_key,rule_id,bucket_id,state,settled_micros"
    echo "a1,R1,gwA,1,k1,rule1,p,SETTLED,35"; echo "a2,R1,gwA,1,k2,rule2,p,SETTLED,35"
    echo "b1,R2,$inst2,1,${r2keys%% *},rule1,p,SETTLED,35"; [ "$r2rows" = 2 ] && echo "b2,R2,$inst2,1,$([ "$b2key" = k1 ] && echo k1 || echo ${r2keys##* }),rule2,p,$b2state,$([ "$b2state" = SETTLED ] && echo 35)"
    echo "w1a,RW,gwA,1,k1,rule1,p,SETTLED,35"; echo "w1b,RW,gwA,1,k2,rule2,p,SETTLED,35"
    [ -n "$ownerless" ] && echo "x1,RX,gwA,1,k1,rule1,p,SETTLED,35"; } > "$d/capture/counter_reservation.csv"
  { echo "event_id,counter_reservation_id,counter_key,rule_id,bucket_id,micros,generation"
    echo "$a1ev,a1,$a1key,rule1,p,$a1micros,$a1gen"; [ -n "$dup" ] && echo "R1,a1,k1,rule1,p,$dupmicros,1"; echo "R1,a2,k2,rule2,p,35,1"
    echo "R2,b1,${r2keys%% *},rule1,p,35,1"; [ "$r2rows" = 2 ] && [ "$charge_b2" = 1 ] && echo "R2,b2,$([ "$b2key" = k1 ] && echo k1 || echo ${r2keys##* }),rule2,p,35,1"
    echo "RW,w1a,k1,rule1,p,35,1"; echo "RW,w1b,k2,rule2,p,35,1"
    [ -n "$orphan" ] && echo "R1,zz,k1,rule1,p,35,1"; } > "$d/capture/usage_charges.csv"
  { echo "== t0"; echo '8080 pointsman_budget_manifest_seconds_count{tx="settle"} 10'; echo '8081 pointsman_budget_manifest_seconds_count{tx="settle"} 10'
    echo "== t1"; echo "8080 pointsman_budget_manifest_seconds_count{tx=\"settle\"} $t8080b"; echo "8081 pointsman_budget_manifest_seconds_count{tx=\"settle\"} $t8081b"; } > "$d/harness/inline-samples.txt"
  python3 ./manifest-coverage-check.py "$d" --caps 2 --replicas 2 > "$d/out" 2>&1; rc=$?
  printf 'rc=%s|%s' "$rc" "$(grep '^COVERAGE' "$d/out" | tail -1)"
  rm -rf "$d"
}
expect_match "coverage: a complete measured window passes (canary)"       "$(probe_coverage good)"                 "rc=0|COVERAGE PASS"
expect_match "coverage: warmup-only rows cannot pass"                     "$(probe_coverage warmup-only)"          "no MEASURED client requests"
expect_match "coverage: a zero settle-timer delta cannot pass"            "$(probe_coverage zero-timers)"          "did not grow over the measured window"
expect_match "coverage: one inactive replica cannot pass"                 "$(probe_coverage one-inactive-replica)" "only 1 replica(s) wrote measured reservation rows"
expect_match "coverage: missing counter rows cannot pass"                 "$(probe_coverage missing-counter-rows)" "fewer than 2 reservation rows"
expect_match "coverage: a duplicate charge cannot pass"                   "$(probe_coverage duplicate-charges)"    "charged more than once"
expect_match "coverage: an incomplete drain cannot pass"                  "$(probe_coverage incomplete-drain)"     "not SETTLED after the drain"
# Accounting agreement (review of the identity-level version, which a wrong amount, a wrong counter and a doubled
# counter all passed): each of these shapes must fail on its own reason.
expect_match "coverage: a charge amount other than the ledger cost cannot pass"   "$(probe_coverage wrong-amount)"          "differ from their ledger row's cost"
expect_match "coverage: a charge on the wrong counter cannot pass"                "$(probe_coverage wrong-counter)"         "name a counter, rule or bucket other than"
expect_match "coverage: a charge in the wrong generation cannot pass"             "$(probe_coverage wrong-generation)"      "generation other than their reservation row's"
expect_match "coverage: two rows naming one counter cannot pass"                  "$(probe_coverage same-counter-twice)"    "naming the same counter"
expect_match "coverage: an orphan charge cannot pass"                             "$(probe_coverage orphan-charge)"         "reference no reservation row"
expect_match "coverage: an event id that is not the request's cannot pass"        "$(probe_coverage wrong-event-id)"        "not the request's stable settlement identity"
expect_match "coverage: a reservation row owned by no ledger request cannot pass" "$(probe_coverage ownerless-row)"         "belong to no ledger request"
expect_match "coverage: served requests with differing counter sets cannot pass"  "$(probe_coverage different-counters)"    "more than one set of counters"
expect_match "coverage: conflicting duplicate charges cannot pass"                "$(probe_coverage conflicting-duplicate)" "conflicting duplicate charges"
for sc in warmup-only zero-timers one-inactive-replica missing-counter-rows duplicate-charges incomplete-drain \
          wrong-amount wrong-counter wrong-generation same-counter-twice orphan-charge wrong-event-id ownerless-row different-counters conflicting-duplicate; do
  case "$(probe_coverage "$sc")" in rc=1\|COVERAGE\ FAIL*) note "coverage: $sc exits 1 with COVERAGE FAIL" "ok" ;;
    *) note "coverage: $sc exits 1 with COVERAGE FAIL" "FAIL - $(probe_coverage "$sc")"; failures=$((failures + 1)) ;; esac
done

if [ "$failures" -ne 0 ]; then
  echo "GATE SELF-TEST FAILED: $failures case(s) - the gates are not trustworthy, so no run may rely on them"
  exit 1
fi
echo "gate self-test: all cases behaved"
