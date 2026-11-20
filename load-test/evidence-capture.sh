# EVIDENCE CAPTURE AND ITS GATE - sourced by run-fault.sh, run-soak.sh and retry-capture.sh. Defines functions only.
#
# Requires from the caller: compose(), stamp(), EVIDENCE, STATUS, PROJECT.
# Profile knobs:
#   CAPTURE_RECEIPTS      required | off   provider receipts are mandatory evidence (the fault profile, fixture v3)
#   CAPTURE_JOURNALS      required | off   per-replica journal directories must be copied (JOURNAL=on)
#   CAPTURE_GATEWAY_PORTS space-separated journal identities (default "8080 8081"); required mode records them
#   CAPTURE_COUNTER_KEYS  required | off   the dedicated counter Redis exists (STORES_OVERRIDE != none)
#
# WHY ONE LIBRARY. The two drivers had grown two copies of this, and they had already diverged: the soak's never
# took a shared snapshot at all. Evidence rules that differ by accident between profiles are how one profile's
# qualification quietly means less than the other's.
#
# THE GATE (review of 16 September). capture_evidence used to write its failures into a text file and carry on:
# finish() still reconciled, still tore the stores down, and a failed dump, a snapshot that fell back to
# independently timed exports, or a journal copy whose errors went to /dev/null could all end with the only
# complete evidence source destroyed. Now a mandatory capture failure sets capture_problem, which
#   - refuses teardown (teardown_allowed), preserving the tmpfs database and journals for retry-capture.sh, and
#   - forces the verdict to ERROR 22 (apply_evidence_verdict), whatever the traffic did.

capture_problem=""
reconcile_problem=""

# Dedicated counter store: keys use {hash-tag}:limitrule:... and rl:..., not pointsman*.
# This is an inventory, not an atomic snapshot or a dump of counter values. SCAN
# may repeat keys and live TTL expiry may change the inventory while it is read.
capture_counter_keys() {
  docker exec "$PROJECT-redis-counter-1" redis-cli --scan > "$1/counter-keys.txt" 2> "$1/counter-keys.err"
}

# A first line that is a real CSV header naming $2. psql without -q prints BEGIN / SET ahead of COPY output, and
# a reader handed that file takes "BEGIN" as its header - which is precisely what the snapshot exporter produced.
csv_header_ok() {   # csv_header_ok <file> <a column the header must name>
  local first
  first="$(head -n 1 "$1" 2>/dev/null | tr -d '\r')"
  case "$first" in BEGIN|SET|COMMIT|ROLLBACK|COPY*|"") return 1 ;; esac
  case ",$first," in *",$2,"*) return 0 ;; esac
  return 1
}

# A generic header check for tables whose first column is not pinned: identifiers only, no command tag.
csv_looks_like_header() {   # csv_looks_like_header <file>
  local first
  first="$(head -n 1 "$1" 2>/dev/null | tr -d '\r')"
  case "$first" in BEGIN|SET|COMMIT|ROLLBACK|COPY*|"") return 1 ;; esac
  printf '%s\n' "$first" | grep -Eq '^[a-z_][a-z0-9_]*(,[a-z_][a-z0-9_]*)*$'
}

# One table as CSV. -q suppresses command status lines, ON_ERROR_STOP makes a failed statement fail the command.
psql_csv() {   # psql_csv <snapshot id or ""> <table>
  if [ -n "$1" ]; then
    compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 \
      -c "begin isolation level repeatable read; set transaction snapshot '$1'; copy (select * from $2) to stdout with (format csv, header true)"
  else
    compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 \
      -c "copy (select * from $2) to stdout with (format csv, header true)"
  fi
}

# Independently testable journal capture. The declaration is part of the retained input contract.
capture_journals() {
  local d="$1" failed="" port jd
  journal_problem=""   # the detail, for the caller's verdict: which replica's journal, and why
  # Per-replica journals: CONTENTS, because filenames cannot establish settlement. Copy errors are evidence of an
  # incomplete capture and are kept, not sent to /dev/null.
  local ports="${CAPTURE_GATEWAY_PORTS-8080 8081}" seen=" " valid_ports=1
  [ -n "$ports" ] || valid_ports=0
  for port in $ports; do
    if ! [[ "$port" =~ ^[1-9][0-9]{0,4}$ ]] || [ "$port" -gt 65535 ]; then
      valid_ports=0
    fi
    case "$seen" in *" $port "*) valid_ports=0 ;; esac
    seen="$seen$port "
  done
  if [ "$valid_ports" != 1 ] || [ "$seen" = " " ]; then
    failed="$failed journal-replica-declaration;"
    ports=""  # malformed identities must never become filesystem paths
  elif [ "${CAPTURE_JOURNALS:-required}" = required ]; then
    echo "  required journal replicas: $ports" >> "$d/manifest.txt"
    printf '%s\n' $ports > "$d/journal-replicas.txt" || failed="$failed journal-replica-declaration-write;"
  fi
  for port in $ports; do
    jd="out/journal-$port"
    if [ -d "$jd" ]; then
      { echo "journal-$port: $(ls -A "$jd" | wc -l) entries"; ls -la "$jd"; } > "$d/journal-$port.manifest" 2>&1
      cp -a "$jd" "$d/journal-$port" 2>> "$d/journal-copy.err" || failed="$failed journal-$port-copy;"
    elif [ "${CAPTURE_JOURNALS:-required}" = required ]; then
      echo "journal-$port: ABSENT" > "$d/journal-$port.manifest"
      failed="$failed journal-$port-absent;"
    fi
  done

  if [ -n "$failed" ]; then
    echo "journal capture INCOMPLETE:$failed" >> "$d/manifest.txt"
    journal_problem="$failed"
    return 1
  fi
}

capture_evidence() {
  local d="$EVIDENCE/capture" failed="" snap="" holder_pid="" t col port jd
  capture_problem=""
  mkdir -p "$d"
  echo "capture began $(stamp)" > "$d/manifest.txt"

  # ONE SNAPSHOT ACROSS EVERY EXPORT. The joined tables exported in independently timed transactions disagree
  # about anything that settled between the copies - phantom unmatched rows, thousands wide at 200 rps. A holder
  # transaction exports a snapshot id (written container-side with \g, because redirected stdout is
  # block-buffered and the id would sit unflushed while this loop timed out); every COPY and the dump use it.
  compose exec -T postgres rm -f /tmp/pointsman-snap.txt > /dev/null 2>&1
  # The holder's own log is kept apart from psql.err: releasing it below cancels its pg_sleep on purpose, and that
  # expected "canceling statement due to user request" must not sit in the file that holds real export errors.
  compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 >> "$d/snapshot-holder.log" 2>&1 <<'HOLDER' &
begin isolation level repeatable read;
select pg_export_snapshot() \g /tmp/pointsman-snap.txt
select pg_sleep(900);
HOLDER
  holder_pid=$!
  for _ in $(seq 1 60); do
    snap="$(compose exec -T postgres cat /tmp/pointsman-snap.txt 2>/dev/null | tr -d '\r\n ')"
    [ -n "$snap" ] && break
    sleep 0.5
  done
  if [ -n "$snap" ]; then
    echo "  snapshot: $snap (one instant shared by pg_dump and every CSV)" >> "$d/manifest.txt"
  else
    echo "  snapshot: NOT EXPORTED - the CSVs below are independently timed and may disagree across the join" \
      >> "$d/manifest.txt"
    failed="$failed snapshot;"
  fi

  for t in usage_events provider_dispatches budget_trust budget_counter_init; do
    if ! psql_csv "$snap" "$t" > "$d/$t.csv" 2>> "$d/psql.err"; then
      failed="$failed $t-export;"
    fi
    case "$t" in
      usage_events)        col=event_id ;;
      provider_dispatches) col=dispatch_id ;;
      *)                   col="" ;;
    esac
    if [ -n "$col" ]; then
      csv_header_ok "$d/$t.csv" "$col" || failed="$failed $t-header;"
    else
      csv_looks_like_header "$d/$t.csv" || failed="$failed $t-header;"
    fi
    echo "  $t: $(( $(wc -l < "$d/$t.csv" 2>/dev/null || echo 1) - 1 )) rows" >> "$d/manifest.txt"
  done

  # THE MANIFEST TABLES (slice S2, present only when the gateways ran with the manifest flag): the post-drain rows the
  # identity-level coverage check (manifest-coverage-check.py) reads, in the same snapshot. Seed rows are the benchmark's
  # filler (instance_id 'seed'), not gateway evidence, and are excluded. Absence is recorded, never counted as zero.
  for t in counter_reservation usage_charges; do
    if [ "$(compose exec -T postgres psql -U postgres -d pointsman -qAt -c "select to_regclass('public.$t') is not null" 2>/dev/null | tr -d '[:space:]')" = t ]; then
      case "$t" in
        counter_reservation) sel="counter_reservation where instance_id <> 'seed'" ;;
        usage_charges)       sel="usage_charges c where exists (select 1 from counter_reservation r where r.counter_reservation_id = c.counter_reservation_id and r.instance_id <> 'seed')" ;;
      esac
      if ! psql_csv "$snap" "$sel" > "$d/$t.csv" 2>> "$d/psql.err"; then failed="$failed $t-export;"; fi
      csv_header_ok "$d/$t.csv" counter_reservation_id || failed="$failed $t-header;"
      echo "  $t: $(( $(wc -l < "$d/$t.csv" 2>/dev/null || echo 1) - 1 )) rows (manifest table present; seed rows excluded)" >> "$d/manifest.txt"
    else
      echo "  $t: ABSENT - the gateways ran without the manifest flag (not a count of zero)" >> "$d/manifest.txt"
    fi
  done

  # CAPTURE CONTRACT v2 (28 Sep 2026, bounded-journal follow-up 2): the CONFIGURATION a reservation-completeness check
  # derives each request's EXPECTED reservation set from - the limit rules, the scope tree and each key's home - in the
  # same snapshot, so an expectation never comes from the reservation rows it checks. Non-secret columns only: no key
  # hash, no provider credential. (The client side of v2 is the trailing gateway_request_id outcome column.)
  echo "  capture contract: v2 (client gateway_request_id; configuration tables below)" >> "$d/manifest.txt"
  for spec in "limit_rules|limit_rules" \
              "scopes|(select id, parent_id, kind, path, status from scopes) s" \
              "api_keys|(select id, org_id, scope_id, status, kind, label from api_keys) k"; do
    t="${spec%%|*}"; sel="${spec#*|}"
    if ! psql_csv "$snap" "$sel" > "$d/$t.csv" 2>> "$d/psql.err"; then failed="$failed $t-export;"; fi
    csv_header_ok "$d/$t.csv" id || failed="$failed $t-header;"
    echo "  $t: $(( $(wc -l < "$d/$t.csv" 2>/dev/null || echo 1) - 1 )) rows (configuration evidence)" >> "$d/manifest.txt"
  done

  # The dump shares the snapshot, so it must run before the holder is released: the snapshot dies with it.
  if ! compose exec -T postgres pg_dump -U postgres -d pointsman -Fc ${snap:+--snapshot="$snap"} \
       > "$d/pointsman.dump" 2> "$d/pg_dump.err"; then
    failed="$failed pg_dump;"
  fi
  if [ "$(head -c 5 "$d/pointsman.dump" 2>/dev/null)" != PGDMP ]; then
    failed="$failed pg_dump-not-a-dump;"
  else
    (cd "$d" && sha256sum pointsman.dump > pointsman.dump.sha256) || failed="$failed pg_dump-checksum;"
  fi
  [ -n "$holder_pid" ] && kill "$holder_pid" 2> /dev/null
  wait "$holder_pid" 2> /dev/null
  compose exec -T postgres psql -U postgres -d pointsman -qAt -c \
    "select pg_cancel_backend(pid) from pg_stat_activity where query like '%pg_sleep(900)%' and pid <> pg_backend_pid()" \
    > /dev/null 2>&1

  capture_journals "$d" || failed="$failed journals:${journal_problem}"

  if [ "${CAPTURE_COUNTER_KEYS:-required}" = required ]; then
    capture_counter_keys "$d" || failed="$failed counter-keys;"
  else
    echo "  counter keys: NOT CAPTURED (no separate counter Redis in this profile)" >> "$d/manifest.txt"
  fi

  if [ "${CAPTURE_RECEIPTS:-required}" = required ]; then
    if ! curl -fsS -m 60 "http://localhost:8089/__admin/requests?limit=200000" > "$d/provider-receipts.json" \
         2> "$d/provider-receipts.err"; then
      failed="$failed provider-receipts;"
    elif grep -Eq '"requestJournalDisabled" *: *true' "$d/provider-receipts.json" \
         || ! grep -q '"requests"' "$d/provider-receipts.json"; then
      failed="$failed provider-receipts-journal-disabled;"
    fi
    # The admin API pages: a journal holding more entries than the request's limit returns a silently partial list.
    # A BOUNDED journal's truncation is the reconciler's to judge against its cap; this catches the capture itself
    # dropping entries the fixture still holds, which no cap can reveal. meta.total closes the response.
    receipts_total="$(grep -o '"total" *: *[0-9]*' "$d/provider-receipts.json" 2>/dev/null | tail -1 | grep -o '[0-9]*$')"
    receipts_returned="$(grep -o '"loggedDate" *:' "$d/provider-receipts.json" 2>/dev/null | wc -l)"
    if [ -z "$receipts_total" ] || [ "$receipts_returned" -lt "$receipts_total" ]; then
      failed="$failed provider-receipts-partial;"
    fi
    echo "  provider receipts: $receipts_returned entries of ${receipts_total:-UNKNOWN} the fixture reports" >> "$d/manifest.txt"
  else
    echo "  provider receipts: NOT CAPTURED BY THIS PROFILE - a declared limit, not a count of zero" >> "$d/manifest.txt"
  fi

  echo "capture ended $(stamp)" >> "$d/manifest.txt"
  if [ -n "$failed" ]; then
    capture_problem="evidence retention incomplete:$failed"
    echo "capture status: INCOMPLETE:$failed" >> "$d/manifest.txt"
    echo "EVIDENCE RETENTION INCOMPLETE:$failed" >> "$EVIDENCE/facts.txt"
    echo "evidence retention incomplete:$failed $(stamp)" >> "$STATUS"
  else
    echo "capture status: COMPLETE" >> "$d/manifest.txt"
    echo "evidence captured before teardown: $(du -sh "$d" 2>/dev/null | cut -f1)" >> "$EVIDENCE/facts.txt"
  fi
  chmod -R go-rwx "$d" 2> /dev/null   # diagnostic artefacts stay access-restricted
}

# Reconciliation over the retained evidence, scoped to the run. Receipts follow the capture profile.
reconcile_evidence() {
  local rc=0 since="" require_receipts=0
  reconcile_problem=""
  [ "${CAPTURE_RECEIPTS:-required}" = required ] && require_receipts=1
  # psql renders 2026-09-16 14:03:46.221189+00 and the comparison is lexicographic, so the ISO 'T' must go:
  # ' ' sorts before 'T', and an unconverted start would scope away the run's own same-day traffic. This is only
  # the fallback when no seed manifest supplies an id boundary.
  since="$(sed -n 's/^started=\(.*\)Z$/\1/p' "$EVIDENCE/facts.txt" 2>/dev/null | head -1 | tr 'T' ' ')"
  RECONCILE_REQUIRE_RECEIPTS=$require_receipts RECONCILE_REQUIRE_CAPTURE=1 \
    FIXTURE_JOURNAL_ENTRIES="${FIXTURE_JOURNAL_ENTRIES:-150000}" RECONCILE_SINCE="$since" \
    ./reconcile.sh "$EVIDENCE" > "$EVIDENCE/reconcile.log" 2>&1 || rc=$?
  echo "reconciliation time scope, used only when no seed manifest exists: ${since:-UNSCOPED (no started= line found)}; the scope actually applied is the SCOPE line of reconciliation.txt" >> "$EVIDENCE/facts.txt"
  echo "reconciliation rc=$rc" >> "$EVIDENCE/facts.txt"
  case "$rc" in
    0)  ;;
    30) reconcile_problem="reconciliation found rule violations or unexplained gaps (see reconciliation.txt);" ;;
    31) reconcile_problem="reconciliation ran on incomplete inputs (see reconciliation.txt);" ;;
    *)  reconcile_problem="the reconciler did not reach a verdict, rc=$rc (see reconcile.log);" ;;
  esac
}

# Teardown destroys the tmpfs database. It is allowed only once the evidence is known to be complete.
teardown_allowed() { [ -z "$capture_problem" ]; }

preserve_stores() {
  {
    echo "STORES PRESERVED: evidence retention was incomplete ($capture_problem); compose down was NOT run."
    echo "  The database and journals are still the only complete evidence source. Retry the capture with:"
    echo "    EVIDENCE=$EVIDENCE PROJECT=$PROJECT ./retry-capture.sh"
    echo "  and only then discard them deliberately with:  docker compose -p $PROJECT down"
  } >> "$EVIDENCE/facts.txt"
  echo "stores preserved for evidence recovery (project $PROJECT) $(stamp)" >> "$STATUS"
}

# Evidence outranks traffic: a run whose evidence was not retained has no accounting to stand on (ERROR 22), and
# a run whose accounting does not reconcile has not qualified however clean its traffic was (FAIL 21).
apply_evidence_verdict() {
  local was="$verdict_word rc=$verdict_rc $verdict_reason"
  if [ -n "$capture_problem" ]; then
    verdict_word=ERROR; verdict_rc=22
    verdict_reason="$capture_problem stores preserved for recovery (traffic verdict was: $was)"
  elif [ -n "$reconcile_problem" ]; then
    verdict_word=FAIL; verdict_rc=21
    verdict_reason="$reconcile_problem (traffic verdict was: $was)"
  fi
}
