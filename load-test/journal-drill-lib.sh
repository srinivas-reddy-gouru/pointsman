# THE JOURNAL DRILL'S EVIDENCE CONTRACT, sourced by run-journal-replay-drill.sh and by gate-selftest.sh (with stubs).
#
# The same rules the load drivers follow through evidence-capture.sh: capture completeness decides whether the stores
# may be destroyed; teardown is verified, never assumed; exactly ONE terminal line is published, LAST, after capture and
# verified cleanup - or after explicit preservation, with a nonzero verdict. The drill's first version deleted its
# volumes in an EXIT trap after a capture failure, suppressed cleanup errors, and printed PASS before cleanup ran.
#
# Requires from the caller: compose(), psql_db(), stamp(), $EVIDENCE, $STATUS, $PROJECT, $JOURNAL; the verdict
# variables verdict_word/verdict_rc/verdict_reason (set with drill_set_verdict); and evidence-capture.sh for
# teardown_allowed and apply_evidence_verdict, which this library reuses rather than restating.

capture_problem="${capture_problem:-}"
reconcile_problem="${reconcile_problem:-}"
verdict_word="${verdict_word:-}"; verdict_rc="${verdict_rc:-}"; verdict_reason="${verdict_reason:-}"
drill_finished=0

drill_set_verdict() { if [ -z "$verdict_word" ]; then verdict_word="$1"; verdict_rc="$2"; verdict_reason="$3"; fi; }

# The database and journal captured while nothing can write: the gateway is frozen or stopped BY THE CALLER. Every
# export, the dump, and the journal copy are checked; a failure marks the capture INCOMPLETE and sets capture_problem,
# which forbids teardown. DRILL_BREAK_CAPTURE=<stage name> is a test hook: it exports one table under a name that does
# not exist, so a real run shows what an incomplete capture does to the verdict and the stores.
drill_capture_quiescent() {   # drill_capture_quiescent <stage dir> <why nothing writes>
  local d="$1/capture" failed="" t table stage
  stage="$(basename "$1")"
  mkdir -p "$d"
  { echo "capture began $(stamp)"; echo "  snapshot: quiescent - $2; database and journal read with no writer"; } > "$d/manifest.txt"
  for t in usage_events provider_dispatches budget_trust budget_counter_init; do
    table="$t"
    [ "${DRILL_BREAK_CAPTURE:-}" = "$stage" ] && [ "$t" = usage_events ] && table="usage_events_does_not_exist"
    if ! psql_db -c "copy (select * from $table) to stdout with (format csv, header true)" > "$d/$t.csv" 2>> "$d/psql.err"; then
      failed="$failed $t-export;"
    fi
    head -1 "$d/$t.csv" 2>/dev/null | grep -Eq '^[a-z_][a-z0-9_]*(,[a-z_][a-z0-9_]*)*$' || failed="$failed $t-header;"
    echo "  $t: $(( $(wc -l < "$d/$t.csv" 2>/dev/null || echo 1) - 1 )) rows" >> "$d/manifest.txt"
  done
  # The manifest tables, when the drill runs with the manifest (DRILL_MANIFEST=true): without them the reconciler records
  # manifest_absent and checks no reservation row at all (v1 qualification gate 2, 25 September 2026: the flags-on drill
  # judged its manifest only through the owed-operations wait and the counter-to-ledger agreement).
  if [ "${DRILL_MANIFEST:-false}" = true ]; then
    for t in counter_reservation usage_charges; do
      if ! psql_db -c "copy (select * from $t) to stdout with (format csv, header true)" > "$d/$t.csv" 2>> "$d/psql.err"; then
        failed="$failed $t-export;"
      fi
      head -1 "$d/$t.csv" 2>/dev/null | grep -Eq '^[a-z_][a-z0-9_]*(,[a-z_][a-z0-9_]*)*$' || failed="$failed $t-header;"
      echo "  $t: $(( $(wc -l < "$d/$t.csv" 2>/dev/null || echo 1) - 1 )) rows" >> "$d/manifest.txt"
    done
  fi
  if ! compose exec -T postgres pg_dump -U postgres -d pointsman -Fc > "$d/pointsman.dump" 2> "$d/pg_dump.err"; then
    failed="$failed pg_dump;"
  fi
  if [ "$(head -c 5 "$d/pointsman.dump" 2>/dev/null)" = PGDMP ]; then
    (cd "$d" && sha256sum pointsman.dump > pointsman.dump.sha256) || failed="$failed pg_dump-checksum;"
  else
    failed="$failed pg_dump-not-a-dump;"
  fi
  mkdir -p "$d/journal-8080"
  if ! cp -a "$JOURNAL"/. "$d/journal-8080/" 2>> "$d/journal-copy.err"; then failed="$failed journal-copy;"; fi
  echo "journal-8080: $(ls -A "$d/journal-8080" | wc -l) entries" > "$d/journal-8080.manifest"
  echo "  (one replica in this drill: journal-8081 does not exist, and the report says so)" >> "$d/manifest.txt"
  echo "capture ended $(stamp)" >> "$d/manifest.txt"
  if [ -n "$failed" ]; then
    echo "capture status: INCOMPLETE:$failed" >> "$d/manifest.txt"
    capture_problem="evidence retention incomplete at $stage:$failed"
    echo "EVIDENCE RETENTION INCOMPLETE at $stage:$failed" >> "$EVIDENCE/facts.txt"
    echo "evidence retention incomplete at $stage:$failed $(stamp)" >> "$STATUS"
    return 1
  fi
  echo "capture status: COMPLETE" >> "$d/manifest.txt"
}

# Teardown, VERIFIED: the project's containers and volumes must be gone afterwards, and a failure is a cleanup problem
# the verdict reports (ERROR 15), never a suppressed line. Prints the problem, empty when clean.
drill_teardown() {
  local problem="" remaining volumes
  compose unpause gateway > /dev/null 2>&1 || true   # a frozen container cannot be stopped; unpausing one that is not frozen is harmless
  compose logs --no-color gateway postgres > "$EVIDENCE/compose-logs-at-exit.txt" 2>&1 || problem="$problem logs-not-retained;"
  if ! compose down --volumes --remove-orphans > "$EVIDENCE/cleanup.log" 2>&1; then problem="$problem compose-down-failed;"; fi
  remaining="$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT" | wc -l | tr -d ' ')"
  [ "$remaining" = 0 ] || problem="$problem containers-remain=$remaining;"
  volumes="$(docker volume ls -q --filter "label=com.docker.compose.project=$PROJECT" | wc -l | tr -d ' ')"
  [ "$volumes" = 0 ] || problem="$problem volumes-remain=$volumes;"
  echo "cleanup verified: ${problem:-yes}" >> "$EVIDENCE/facts.txt"
  printf '%s' "$problem"
}

# Preservation: the only complete evidence sources are the stores, so they are kept AS THEY ARE and the retry is
# written down. The gateway is NOT thawed: a paused replica holds records that boot replay or the delivery loop would
# settle the moment it ran, and the retry must capture the state the failure left, not a later one. (The first version
# unpaused here, so a retry could find the journal drained and the database changed.)
drill_preserve() {
  local state
  state="$(docker inspect --format '{{.State.Status}}{{if .State.Paused}} (paused){{end}}' "$(compose ps -aq gateway 2>/dev/null | head -1)" 2>/dev/null || echo unknown)"
  compose logs --no-color gateway postgres > "$EVIDENCE/compose-logs-at-exit.txt" 2>&1 || true
  {
    echo "STORES PRESERVED: evidence retention was incomplete ($capture_problem); compose down was NOT run."
    echo "  The gateway container is left $state - not thawed - so the journal and database stay as the failure left them."
    echo "  The database and journal volumes of project $PROJECT are the only complete evidence source. Retry the capture with:"
    echo "    EVIDENCE=$EVIDENCE DRILL_PROJECT=$PROJECT $HERE/run-journal-replay-drill.sh --retry-capture <stage dir>"
    echo "  and only then discard the stores deliberately with:  docker compose -p $PROJECT down --volumes --remove-orphans"
  } >> "$EVIDENCE/facts.txt"
  echo "stores preserved for evidence recovery (project $PROJECT; gateway left $state) $(stamp)" >> "$STATUS"
}

# A failed drill with complete evidence: stop (never down) and keep containers and volumes for diagnosis. "Stopped" is
# VERIFIED, never assumed (review 57 F1: the first version suppressed a failed `compose stop` and wrote "stopped"
# regardless): the stop's exit is kept, and every container the project owns is inspected afterwards - a failed stop, a
# container still running/paused/restarting, a listing or inspection that failed or answered nothing, or a project with
# no container left is a cleanup problem. Prints the problem (empty when verified), exactly as drill_teardown does, so
# drill_finish reports it through the same ERROR 15 contract with the drill's own verdict kept as context. The fixture
# is never torn down as a fallback: whatever state it is in is the evidence.
drill_retain_failed() {
  local problem="" rc ids id state running="" unknown="" volumes
  compose unpause gateway > /dev/null 2>&1 || true   # a frozen container cannot be stopped; unpausing one that is not frozen is harmless
  compose logs --no-color gateway postgres > "$EVIDENCE/compose-logs-at-exit.txt" 2>&1 || problem="$problem logs-not-retained;"
  compose stop -t 30 > "$EVIDENCE/cleanup.log" 2>&1; rc=$?
  echo "compose stop exit $rc" >> "$EVIDENCE/cleanup.log"
  [ "$rc" = 0 ] || problem="$problem stop-failed(rc=$rc);"
  if ids="$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT" 2>> "$EVIDENCE/cleanup.log")"; then
    [ -n "$ids" ] || problem="$problem no-containers-retained;"
    for id in $ids; do
      state="$(docker inspect --format '{{.State.Status}}' "$id" 2>> "$EVIDENCE/cleanup.log")" || state=""
      echo "container $id state ${state:-UNKNOWN}" >> "$EVIDENCE/cleanup.log"
      case "$state" in
        exited|created|dead) ;;
        '') unknown="${unknown:+$unknown,}$id" ;;
        *) running="${running:+$running,}$id" ;;
      esac
    done
  else
    problem="$problem state-unknown(list-failed);"
  fi
  [ -z "$running" ] || problem="$problem running-after-stop=$running;"
  [ -z "$unknown" ] || problem="$problem state-unknown=$unknown;"
  volumes="$(docker volume ls -q --filter "label=com.docker.compose.project=$PROJECT" 2>/dev/null | wc -l | tr -d ' ')"
  if [ -z "$problem" ]; then
    echo "FAILED FIXTURE RETAINED: verdict $verdict_word; project $PROJECT verified stopped ($(echo $ids | wc -w | tr -d ' ') containers, $volumes volumes kept; remove only after sealing: docker compose -p $PROJECT down --volumes)" >> "$EVIDENCE/facts.txt"
    echo "failed fixture retained (project $PROJECT stopped) $(stamp)" >> "$STATUS"
  else
    echo "FAILED FIXTURE RETENTION NOT VERIFIED: verdict $verdict_word; project $PROJECT:$problem containers and volumes ($volumes) left as found, NOT torn down" >> "$EVIDENCE/facts.txt"
    echo "failed fixture NOT verified stopped (project $PROJECT:$problem) $(stamp)" >> "$STATUS"
  fi
  printf '%s' "$problem"
}

# THE ONE TERMINAL LINE, published last. Evidence outranks the drill's own verdict: an incomplete capture is ERROR 22
# with the stores preserved; a cleanup that could not be verified is ERROR 15; otherwise the drill's verdict stands.
# The PROCESS EXIT must agree with it: install this as  trap 'drill_finish; exit "$verdict_rc"' EXIT  - an EXIT trap
# that only prints leaves the shell's own status (0 from the script's final `exit 0`) contradicting an ERROR line.
drill_finish() {
  [ "$drill_finished" = 1 ] && return
  drill_finished=1
  [ -n "$verdict_word" ] || drill_set_verdict ERROR 1 "driver stopped before a verdict"
  local problem=""
  # Review 56 (batch 55, b55c2): a drill whose capture was complete but whose verdict was NOT a pass used to run compose
  # down, so the failed fixture was lost and only its archive survived. A failed fixture is now STOPPED AND RETAINED
  # (containers and volumes), as every host permit requires; only a PASS removes its stack. DRILL_TEARDOWN_ON_FAIL=1 is
  # the explicit, recorded override for a fixture the caller has already sealed and decided to discard.
  if teardown_allowed && { [ "$verdict_word" = PASS ] || [ "${DRILL_TEARDOWN_ON_FAIL:-0}" = 1 ]; }; then
    problem="$(drill_teardown)"
  elif teardown_allowed; then
    problem="$(drill_retain_failed)"
  else
    drill_preserve
  fi
  apply_evidence_verdict
  if [ -n "$problem" ] && [ "$verdict_rc" != 22 ]; then
    verdict_reason="cleanup failed:$problem (drill verdict was: $verdict_word rc=$verdict_rc $verdict_reason)"
    verdict_word=ERROR; verdict_rc=15
  fi
  echo "TERMINAL $verdict_word rc=$verdict_rc $verdict_reason $(stamp)" | tee -a "$STATUS"
}
