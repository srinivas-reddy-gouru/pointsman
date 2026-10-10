# STUBS FOR THE JOURNAL DRILL'S SELF-TEST. Sourced by run-journal-replay-drill.sh only when DRILL_SELFTEST_SCENARIO is
# set (gate-selftest.sh runs the real wrapper process with these). docker, compose and psql become functions whose
# behaviour the scenario chooses; every call that matters is recorded in $EVIDENCE/stub-calls so the test can assert
# what the wrapper DID (unpause, down) and not only what it printed. Nothing here is ever loaded in a real run.
STUB_CALLS="$EVIDENCE/stub-calls"; : > "$STUB_CALLS"
stub_gateway_state="${STUB_GATEWAY_STATE:-paused}"   # paused | running | exited
stamp() { echo 2026-09-18T00:00:00Z; }
JOURNAL="$EVIDENCE/stub-journal"; mkdir -p "$JOURNAL"; echo '{"eventId":"E1"}' > "$JOURNAL/E1.json"
docker() {
  echo "docker $*" >> "$STUB_CALLS"
  case "$1 $2" in
    "ps -aq")   # the project's containers exist until compose down has run (cleanup-fail: one survives it)
      if [ "${DRILL_SELFTEST_SCENARIO}" = cleanup-fail ] && [ -e "$EVIDENCE/.down" ]; then echo abc123
      elif [ ! -e "$EVIDENCE/.down" ]; then echo gw1; fi; return 0 ;;
    "volume ls") return 0 ;;
    "inspect --format")
      case "$3" in
        *State.Status*) [ -e "$EVIDENCE/.stopped" ] && { echo exited; return 0; }   # a verified `compose stop` (review 57 F1)
                        case "$stub_gateway_state" in
                          paused) case "$3" in *Paused*) echo "running (paused)" ;; *) echo running ;; esac ;;
                          *) echo "$stub_gateway_state" ;; esac ;;
        *State.Paused*) [ "$stub_gateway_state" = paused ] && echo true || echo false ;;
        *Mounts*) echo "$JOURNAL" ;;
        *) echo "" ;;
      esac; return 0 ;;
    *) return 0 ;;
  esac
}
compose() {
  echo "compose $*" >> "$STUB_CALLS"
  case "$1" in
    ps) echo gw1; return 0 ;;
    pause) [ "$stub_gateway_state" = running ] && return 1; return 0 ;;
    unpause) echo UNPAUSE >> "$STATUS"; return 0 ;;
    exec) shift 2; [ "$1" = postgres ] && shift
          if [ "$1" = pg_dump ]; then
            [ "${DRILL_SELFTEST_SCENARIO}" = capture-fail ] && { echo "pg_dump: error" >&2; return 1; }
            printf 'PGDMP-stub'; return 0
          fi
          return 0 ;;
    stop) echo STOP >> "$STATUS"   # crash-stopfail: the stop command fails and the gateway stays as it was
          [ "${DRILL_SELFTEST_SCENARIO}" = crash-stopfail ] && return 1; touch "$EVIDENCE/.stopped"; return 0 ;;
    down) echo DOWN >> "$STATUS"; touch "$EVIDENCE/.down"; [ "${DRILL_SELFTEST_SCENARIO}" = down-fail ] && return 1; return 0 ;;
    *) return 0 ;;
  esac
}
psql_db() {
  local sql=""; while [ $# -gt 0 ]; do [ "$1" = -c ] && sql="$2"; shift; done
  case "$sql" in
    *usage_events*) printf 'id,event_id,request_id\n1,E1,R1\n' ;;
    *provider_dispatches*) printf 'id,dispatch_id,request_id\n1,D1,R1\n' ;;
    *) printf 'tag,generation\n' ;;
  esac
}
wait_pg() { return 0; }

# The scenarios. Each is the shape of a real run's ending, run through the real EXIT trap.
drill_selftest_scenario() {
  local stage="$EVIDENCE/stage"; mkdir -p "$stage" "$EVIDENCE/clients"
  echo "lts-x-BASE-A-1,BASE,DRILL,A,0,1,200,(none),yes" > "$EVIDENCE/clients/lts-x-BASE-A-1.outcome"
  case "$1" in
    ok|cleanup-fail|down-fail)
      drill_capture_quiescent "$stage" "stub" || true
      drill_set_verdict PASS 0 "all checks held (self-test)"; exit 0 ;;
    capture-fail)                      # the capture is incomplete: preserve, ERROR 22, no down, no thaw
      drill_capture_quiescent "$stage" "stub" || true
      drill_set_verdict PASS 0 "all checks held (self-test)"; exit 0 ;;
    crash|crash-stopfail)              # an unhandled failure mid-run (set -e): no verdict recorded yet
      drill_capture_quiescent "$stage" "stub" || true
      false ;;
    terminated)                        # SIGTERM from outside
      drill_capture_quiescent "$stage" "stub" || true
      kill -TERM $$; sleep 5; echo "TERM did not end the process" >> "$STATUS"; exit 99 ;;
    retry-quiescent|retry-not-quiescent)   # --retry-capture against preserved stores (a real run has facts.txt)
      trap - EXIT; echo "started=stub" > "$EVIDENCE/facts.txt"
      [ "$1" = retry-not-quiescent ] && stub_gateway_state=running
      retry_capture_mode "$stage"; exit $? ;;
    *) echo "unknown self-test scenario $1" >&2; trap - EXIT; exit 64 ;;
  esac
}
