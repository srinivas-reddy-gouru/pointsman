#!/usr/bin/env bash
# Isolated stopped-write PostgreSQL backup/restore drill (production-readiness step 1).
#
# Seeds a disposable deployment, takes a consistent pg_dump with the gateway stopped, generates
# post-backup traffic (acknowledged rows plus one OBSERVED entry held in the journal), then
# restores the dump into fresh volumes twice:
#   A. Redis retained - the "database volume lost" case.
#   B. Redis lost (fresh volume) - the "database and Redis lost" case.
# Each scenario starts from its own copy of the journal taken at the failure point (runs 1 and 2
# predate this: their B reused the journal A had drained).
# Recovery loss is asserted, not only recorded (review of the 15 September soak): restore B's attested balances must
# equal the backup-time snapshot, and each cost counter's unrecovered spend (failure point minus snapshot) must equal
# what the ledger and journal say was spent after the backup on that counter's scope; restore A's organisation counter
# must lead the restored ledger by exactly the lost window. Three acceptance lines are recorded apart: safe refusal,
# manual reopening, complete spend recovery.
# Each scenario records its recovery time and its verdicts. Assertion failures do not stop the run;
# they are recorded in verdicts.tsv and the script exits 1 at the end. Infrastructure failures exit
# immediately.
set -Eeuo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/journal-records.sh"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PROJECT="${RESTORE_PROJECT:-pointsman-backup-restore}"
GATEWAY_PORT="${RESTORE_GATEWAY_PORT:-28183}"
WIREMOCK_PORT="${RESTORE_WIREMOCK_PORT:-28190}"
EVIDENCE_DIR="${RESTORE_EVIDENCE_DIR:-$ROOT/load-test/out/backup-restore-$(date -u +%Y%m%dT%H%M%SZ)}"
KEEP_STACK="${RESTORE_KEEP_STACK:-0}"
[[ "$KEEP_STACK" = 0 || "$KEEP_STACK" = 1 ]] || { echo "RESTORE_KEEP_STACK must be 0 or 1" >&2; exit 2; }
ADMIN_USER="${RESTORE_ADMIN_USER:-restoreadmin}"
ADMIN_PASSWORD="${RESTORE_ADMIN_PASSWORD:-restorepass123}"
AUTH_PEPPER="${RESTORE_AUTH_PEPPER:-backup-restore-pepper-not-a-secret}"
POST_BACKUP_REQUESTS="${RESTORE_POST_BACKUP_REQUESTS:-3}"
# Optional storage-volume profile. Zero preserves the original small functional drill.
SEED_ROWS="${RESTORE_SEED_ROWS:-0}"
SEED_BATCH_ROWS="${RESTORE_SEED_BATCH_ROWS:-100000}"
SEED_MARKER=pointsman-restore-storage-seed
for n in "$SEED_ROWS" "$SEED_BATCH_ROWS" "$POST_BACKUP_REQUESTS"; do
  [[ "$n" =~ ^(0|[1-9][0-9]*)$ ]] || { echo "row/request counts must be canonical nonnegative integers" >&2; exit 2; }
done
[ "$SEED_BATCH_ROWS" -gt 0 ] && [ "$POST_BACKUP_REQUESTS" -gt 0 ] \
  || { echo "batch and post-backup request counts must be positive" >&2; exit 2; }

MARKER="backup-restore-$(date -u +%Y%m%dT%H%M%SZ)-$$"
PG_VOLUME=postgres_data
REDIS_VOLUME=redis_data
# RESTORE_V1=true (v1 qualification gate 5): the v1 overlay (separate counter Redis, manifest + applier +
# transaction-first, deny/enforce, tokenizer, MiniLM) with the counter store on a swappable volume.
V1_OVERLAY=()
COUNTER_SERVICE=redis-stack
EXTRA_LOG_SERVICES=""
COUNTER_VOLUME=counter_data
MODEL_CAPABILITIES='{}'
if [ "${RESTORE_V1:-false}" = true ]; then
  V1_OVERLAY=(-f "$ROOT/docker/docker-compose.v1.yml" -f "$ROOT/load-test/backup-restore.v1.compose.yml")
  COUNTER_SERVICE=redis-counter
  EXTRA_LOG_SERVICES=redis-counter
  MODEL_CAPABILITIES='{"token_encoding":"cl100k_base"}'
fi

# RESTORE_ACCEPTANCE=true (Step 3, B5): the recovery ACCEPTANCE matrix R1-R10 on top of the v1 drill - independent
# fixture ground truth, every tag held then attested from it, held evidence archived, alerts at a local sink
# (load-test/recovery-acceptance.sh, STEP-03-RECOVERY-CONTRACT.md section 4). Off = the drill as it was.
ACCEPTANCE="${RESTORE_ACCEPTANCE:-false}"
[[ "$ACCEPTANCE" = true || "$ACCEPTANCE" = false ]] || { echo "RESTORE_ACCEPTANCE must be true or false" >&2; exit 2; }
if [ "$ACCEPTANCE" = true ] && [ "${RESTORE_V1:-false}" != true ]; then
  echo "RESTORE_ACCEPTANCE=true requires RESTORE_V1=true: it accepts the manifest, journal and applier recovery" >&2; exit 2
fi
ALERT_OVERLAY=()
REQUIRED_COMMANDS="docker curl jq sha256sum awk comm"
[ "$ACCEPTANCE" != true ] || REQUIRED_COMMANDS="$REQUIRED_COMMANDS python3"
for command in $REQUIRED_COMMANDS; do
  command -v "$command" >/dev/null || { echo "missing required command: $command" >&2; exit 2; }
done
# A reused project can contain somebody else's retained failure state. Never erase it
# as an implicit preflight cleanup, even if this drill normally owns that project name.
existing_containers="$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" || exit 2
existing_volumes="$(docker volume ls -q --filter "label=com.docker.compose.project=$PROJECT")" || exit 2
[ -z "$existing_containers" ] && [ -z "$existing_volumes" ] \
  || { echo "restore project is occupied; choose a fresh RESTORE_PROJECT" >&2; exit 2; }
if [ -d "$EVIDENCE_DIR" ] && [ -n "$(ls -A "$EVIDENCE_DIR")" ]; then
  echo "evidence directory must be absent or empty" >&2; exit 2
fi
mkdir -p "$EVIDENCE_DIR"
chmod 700 "$EVIDENCE_DIR"
# RESTORE_SUBNET (7 Oct 2026, as run-dependency-outage.sh's OUTAGE_SUBNET): an explicit project subnet when the host's
# predefined Docker address pools are exhausted. Unset = the original behaviour.
SUBNET_OVERLAY=()
if [ -n "${RESTORE_SUBNET:-}" ]; then
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$RESTORE_SUBNET" >"$EVIDENCE_DIR/subnet.compose.yml"
  SUBNET_OVERLAY=(-f "$EVIDENCE_DIR/subnet.compose.yml")
fi
: >"$EVIDENCE_DIR/verdicts.tsv"
failures=0
completed=0
if [ "$ACCEPTANCE" = true ]; then
  # shellcheck source=recovery-acceptance.sh
  source "$ROOT/load-test/recovery-acceptance.sh"
fi

compose() {
  RESTORE_PG_VOLUME="$PG_VOLUME" RESTORE_REDIS_VOLUME="$REDIS_VOLUME" RESTORE_COUNTER_VOLUME="$COUNTER_VOLUME" RESTORE_WIREMOCK_PORT="$WIREMOCK_PORT" \
  POINTSMAN_GATEWAY_HOST_PORTS="127.0.0.1:$GATEWAY_PORT" \
  POINTSMAN_AUTH_PEPPER="$AUTH_PEPPER" POINTSMAN_KEY_ENVIRONMENT=test \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  POINTSMAN_BUDGET_RECOVERY_RESTORE_ID="${DECLARED_RESTORE_ID:-}" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" \
    -f "$ROOT/load-test/backup-restore.compose.yml" "${V1_OVERLAY[@]}" "${ALERT_OVERLAY[@]}" "${SUBNET_OVERLAY[@]}" "$@"
}

cleanup() {
  local run_rc=$? cleanup_rc=0 remaining_containers remaining_volumes
  trap - EXIT
  set +e
  # the stub provider's request total, read before teardown: a host launcher's cumulative request allowance needs it
  provider_count >"$EVIDENCE_DIR/stub-requests-total" 2>/dev/null || rm -f "$EVIDENCE_DIR/stub-requests-total"
  compose ps -a >"$EVIDENCE_DIR/compose-ps-at-exit.txt" 2>&1 || cleanup_rc=15
  compose logs --no-color gateway postgres redis-stack ${EXTRA_LOG_SERVICES:-} >"$EVIDENCE_DIR/compose-logs-at-exit.txt" 2>&1 || cleanup_rc=15
  # Review 36: a failing run's owned fixture is evidence. Unless RESTORE_RETAIN_ON_FAILURE=0, a run that did not pass
  # stops its writers and keeps its containers and volumes (named in retained-volumes.txt) instead of removing them.
  if [ "$KEEP_STACK" != 1 ] && [ "${RESTORE_RETAIN_ON_FAILURE:-1}" = 1 ] && { [ "$run_rc" -ne 0 ] || [ "$completed" != 1 ] || [ "${failures:-0}" != 0 ]; }; then
    compose stop --timeout 30 >"$EVIDENCE_DIR/cleanup.log" 2>&1 || cleanup_rc=15
    docker volume ls -q --filter "label=com.docker.compose.project=$PROJECT" >"$EVIDENCE_DIR/retained-volumes.txt" 2>&1 || cleanup_rc=15
    [ -z "$(docker ps -q --filter "label=com.docker.compose.project=$PROJECT")" ] || cleanup_rc=15
    KEEP_STACK=retained-on-failure
  fi
  if [ "$KEEP_STACK" = 0 ]; then
    compose down --volumes --remove-orphans >"$EVIDENCE_DIR/cleanup.log" 2>&1 || cleanup_rc=15
    # Swapped-out source and scenario-A volumes are not in the current service config.
    docker volume ls -q --filter "label=com.docker.compose.project=$PROJECT" | xargs -r docker volume rm \
      >>"$EVIDENCE_DIR/cleanup.log" 2>&1 || cleanup_rc=15
    remaining_containers="$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" || cleanup_rc=15
    remaining_volumes="$(docker volume ls -q --filter "label=com.docker.compose.project=$PROJECT")" || cleanup_rc=15
    [ -z "$remaining_containers$remaining_volumes" ] || cleanup_rc=15
  fi
  [ "$completed" = 1 ] || { [ "$run_rc" -ne 0 ] || run_rc=2; }
  jq -n --argjson run_exit "$run_rc" --argjson cleanup_exit "$cleanup_rc" \
    --argjson completed "$completed" --arg stack_retained "$KEEP_STACK" \
    '{run_exit:$run_exit,cleanup_exit:$cleanup_exit,completed:$completed,stack_retained:$stack_retained}' \
    >"$EVIDENCE_DIR/terminal.json" || cleanup_rc=15
  [ "$cleanup_rc" = 0 ] || run_rc="$cleanup_rc"
  # Publish terminal status only after capture and verified cleanup, including on setup failure.
  if [ "$run_rc" = 0 ]; then printf 'PASS\n' >"$EVIDENCE_DIR/status"; else printf 'FAIL\n' >"$EVIDENCE_DIR/status"; fi
  echo "backup/restore terminal exit=$run_rc cleanup=$cleanup_rc; evidence in $EVIDENCE_DIR"
  exit "$run_rc"
}

now() { date +%s.%N; }
elapsed() { awk -v a="$1" -v b="$2" 'BEGIN { printf "%.3f", b - a }'; }

check() {
  local name="$1" expected="$2" actual="$3" verdict=PASS
  if [ "$expected" != "$actual" ]; then verdict=FAIL; failures=$((failures + 1)); fi
  printf '%s\t%s\texpected=%s\tactual=%s\n' "$verdict" "$name" "$expected" "$actual" | tee -a "$EVIDENCE_DIR/verdicts.tsv"
}

record() { printf 'INFO\t%s\t%s\n' "$1" "$2" | tee -a "$EVIDENCE_DIR/verdicts.tsv"; }

psql_q() { compose exec -T postgres psql -U pointsman -d pointsman -At -F '|' -v ON_ERROR_STOP=1 -c "$1"; }

wait_for_ready() {
  for _ in $(seq 1 180); do
    if curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"'; then
      return
    fi
    sleep 1
  done
  echo "gateway did not become ready" >&2
  return 1
}

# The image's init runs a socket-only temporary server; a TCP probe answers only for the real one.
wait_for_postgres() {
  for _ in $(seq 1 120); do
    compose exec -T postgres pg_isready -h 127.0.0.1 -U pointsman -d pointsman >/dev/null 2>&1 && return
    sleep 0.5
  done
  echo "postgres did not become ready" >&2
  return 1
}

post_admin() {
  curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' \
    --data "$2" "http://127.0.0.1:$GATEWAY_PORT$1"
}

# chat <api-key> <model> <label>: prints the HTTP status; the body lands in the evidence directory.
# Callers capture the status with $(...), a subshell, so the request id cannot be a shell counter.
chat() {
  local body request_id status
  request_id="$(date -u +%H%M%S%N)"
  body="$(jq -nc --arg model "$2" --arg content "$MARKER-$3-$request_id" \
    '{model:$model,temperature:0,max_tokens:50,messages:[{role:"user",content:$content}]}')"
  if ! stub_allowance_guard 1; then printf 'allowance-refused'; return 0; fi
  status="$(curl -sS --max-time 30 -o "$EVIDENCE_DIR/responses/$request_id-$3.json" -w '%{http_code}' \
    -H "Authorization: Bearer $1" -H 'Content-Type: application/json' -H 'X-Cache-Control: no-cache' \
    --data "$body" "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" || true)"
  [ "$ACCEPTANCE" != true ] || acc_log_chat "$1" "$3" "$status"   # the fixture log: the oracle's only input
  printf '%s' "$status"
}

# Review 50, B: when a host launcher hands the drill a stub-request allowance, every request is refused BEFORE dispatch
# if it could exceed it. Callers run inside $(...), so a refusal is recorded durably (allowance-refused) and the drill's
# final check fails on it; an unreadable stub count also refuses (uncertainty is not zero).
stub_allowance_guard() {
  [ -n "${RESTORE_STUB_REQUEST_ALLOWANCE:-}" ] || return 0
  local c n="${1:-1}"
  c="$(provider_count 2>/dev/null)" || c=""
  if [ -z "$c" ]; then
    echo "stub count unreadable before a send" >>"$EVIDENCE_DIR/allowance-refused"; return 1
  fi
  if [ $(( c + n )) -gt "$RESTORE_STUB_REQUEST_ALLOWANCE" ]; then
    echo "refused: $c sent, $n more would exceed the allowance $RESTORE_STUB_REQUEST_ALLOWANCE" >>"$EVIDENCE_DIR/allowance-refused"
    return 1
  fi
}

provider_count() {
  curl -fsS -H 'Content-Type: application/json' --data '{"method":"POST","urlPath":"/v1/chat/completions"}' \
    "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -er '.count'
}

journal_pending() { journal_scan "$JOURNAL_DIR" count --selector pending; }
# V52: a settled request leaves its request entry and its serving send's dispatch entry; count them apart.
journal_request_entries() { journal_scan "$JOURNAL_DIR" count --selector request; }
journal_dispatch_entries() { journal_scan "$JOURNAL_DIR" count --selector dispatch; }

wait_journal_drained() {
  for _ in $(seq 1 120); do
    test "$(journal_pending)" = 0 && return
    sleep 0.25
  done
  echo "journal did not drain" >&2
  return 1
}

# Sorted "sha256  filename" lines for every file in a journal directory.
journal_manifest() {
  journal_scan "$1" manifest
}

# Reset the (stopped) gateway's journal volume to the failure-point copy.
restore_journal() {
  find "$JOURNAL_DIR" -mindepth 1 -maxdepth 1 -exec rm -rf {} +
  cp -a "$JOURNAL_FAILURE_COPY"/. "$JOURNAL_DIR"/
}

# One line per table: name|rows|SHA-256 of sorted row-MD5 lines. Duplicate lines
# retain multiplicity. Streaming avoids string_agg's single database-sized SQL value;
# PostgreSQL may spill the digest sort to disk according to its work_mem setting.
# The digest is a restore-consistency check, not an adversarial integrity guarantee.
fingerprint() {
  local table rows digest row_file tables
  tables="$(psql_q "select tablename from pg_tables where schemaname='public' order by tablename")" || return 1
  [ -n "$tables" ] || { echo "no public tables to fingerprint" >&2; return 1; }
  row_file="$(mktemp "$EVIDENCE_DIR/fingerprint-rows.XXXXXX")"
  : >"$EVIDENCE_DIR/$1"
  for table in $tables; do
    [[ "$table" =~ ^[a-z_][a-z0-9_]*$ ]] \
      || { echo "unsupported table identifier in fingerprint: $table" >&2; rm -f "$row_file"; return 1; }
    # -q suppresses COPY status output; ON_ERROR_STOP and the explicit return prevent
    # a failed export from becoming the valid digest of an empty table.
    if ! compose exec -T postgres psql -U pointsman -d pointsman -qAt -v ON_ERROR_STOP=1 \
      -c "copy (select md5(x::text) from public.\"$table\" x order by md5(x::text)) to stdout" >"$row_file"; then
      rm -f "$row_file"; return 1
    fi
    rows="$(wc -l <"$row_file" | tr -d ' ')"
    digest="$(sha256sum <"$row_file" | cut -d' ' -f1)"
    printf '%s|%s|%s\n' "$table" "$rows" "$digest" >>"$EVIDENCE_DIR/$1"
  done
  rm -f "$row_file"
  LC_ALL=C sort -o "$EVIDENCE_DIR/$1" "$EVIDENCE_DIR/$1"
}

schema_version() { psql_q "select version from flyway_schema_history where success order by installed_rank desc limit 1"; }

# Every Redis key with its type and TTL, plus the value for strings. Run 1 scanned '*limitrule*' and
# recorded only the scope-level cost counter: credential-qualified budgets and the rolling request and
# token windows live under other names, so a pattern guessed from one key family hid the counters
# that actually refused the budget key. Capture everything; the requests carry no-cache, so the set
# stays small.
redis_counters() {
  compose exec -T "$COUNTER_SERVICE" sh -c '
    redis-cli --scan | sort | while read -r key; do
      type="$(redis-cli TYPE "$key")"
      ttl="$(redis-cli TTL "$key")"
      if [ "$type" = string ]; then value="$(redis-cli GET "$key")"; else value="-"; fi
      printf "%s\t%s\t%s\t%s\n" "$key" "$type" "$ttl" "$value"
    done' | tr -d '\r' >"$EVIDENCE_DIR/$1"
}

ledger_micros() {
  psql_q "select coalesce(round(sum(cost_usd) * 1000000), 0)::bigint from usage_events where api_key_id in ('$ACTIVE_KEY_ID', '$BUDGET_KEY_ID') and origin = 'UPSTREAM'"
}

# ---- D-2 diagnostics (7 Oct 2026; review 36) ----------------------------------------------------------------------
# RESTORE_DIAG=true captures the state needed to explain a failing recovery assertion at each named boundary, into
# diag/<nn>-<label>/: the COMPLETE counter keyspace (a full scan of the project's private counter store; every key
# with its type, PTTL and content - hashes, sets and sorted sets included, so reservation hashes and apply/dedupe
# markers are kept), every row of the manifest and ledger tables named in the migrations, and a byte copy of the
# journal with its manifest. Stores that are down at a boundary are recorded as down, never fabricated. Captures are
# taken one store after another: each file carries its own capture time, and meta.tsv records which services were
# running, so a cross-store set is never presented as one simultaneous snapshot. Off by default.
DIAG_SEQ=0
DIAG_TABLES="counter_reservation usage_charges usage_events provider_dispatches budget_trust budget_counter_init budget_fence_install budget_rollup recovery_inclusions"
diag_running() { local up; up="$(compose ps --status running --services 2>/dev/null)"; grep -qx "$1" <<<"$up"; }   # no pipe: grep -q + pipefail can SIGPIPE the producer
diag() {
  [ "${RESTORE_DIAG:-false}" = true ] || return 0
  # A capture never changes the drill: a failed read is RECORDED (its exit status in meta.tsv), not fatal.
  set +e
  DIAG_SEQ=$((DIAG_SEQ + 1))
  local d; d="$EVIDENCE_DIR/diag/$(printf '%02d' "$DIAG_SEQ")-$1"; mkdir -p "$d"
  { printf 'label\t%s\nstarted\t%s\n' "$1" "$(now)"; compose ps -a --format '{{.Service}} {{.State}}' 2>&1 | sed 's/^/service\t/'; } >"$d/meta.tsv"
  if diag_running "$COUNTER_SERVICE"; then
    compose exec -T "$COUNTER_SERVICE" sh -c '
      redis-cli --scan | sort | while read -r key; do
        type="$(redis-cli TYPE "$key")"; pttl="$(redis-cli PTTL "$key")"
        case "$type" in
          string) v="$(redis-cli GET "$key")" ;;
          hash) v="$(redis-cli HGETALL "$key" | tr "\n" "|")" ;;
          set) v="$(redis-cli SMEMBERS "$key" | sort | tr "\n" "|")" ;;
          zset) v="$(redis-cli ZRANGE "$key" 0 -1 WITHSCORES | tr "\n" "|")" ;;
          list) v="$(redis-cli LRANGE "$key" 0 -1 | tr "\n" "|")" ;;
          *) v="-" ;;
        esac
        printf "%s\t%s\t%s\t%s\n" "$key" "$type" "$pttl" "$v"
      done' | tr -d '\r' >"$d/counter-store.tsv" 2>"$d/counter-store.err"
    local rc="${PIPESTATUS[0]}"
    printf 'counter_store\tcaptured\t%s\t%s\n' "$(now)" "$rc" >>"$d/meta.tsv"
  else
    printf 'counter_store\tdown\t%s\n' "$(now)" >>"$d/meta.tsv"
  fi
  if diag_running postgres; then
    mkdir -p "$d/db"
    local t
    for t in $DIAG_TABLES; do
      local present; present="$(psql_q "select count(*) from information_schema.tables where table_schema = 'public' and table_name = '$t'")"
      if [ $? -ne 0 ]; then
        printf 'table\t%s\tread_failed\n' "$t" >>"$d/meta.tsv"
      elif [ "$present" = 1 ]; then
        compose exec -T postgres psql -U pointsman -d pointsman -v ON_ERROR_STOP=1 \
          -c "copy (select * from $t order by 1) to stdout with (format csv, header)" >"$d/db/$t.csv" 2>"$d/db/$t.err"
        printf 'table\t%s\t%s\n' "$t" "$?" >>"$d/meta.tsv"
      else
        printf 'absent\n' >"$d/db/$t.absent"
        printf 'table\t%s\tabsent\n' "$t" >>"$d/meta.tsv"
      fi
    done
    printf 'postgres\tcaptured\t%s\n' "$(now)" >>"$d/meta.tsv"
  else
    printf 'postgres\tdown\t%s\n' "$(now)" >>"$d/meta.tsv"
  fi
  if [ -n "${JOURNAL_DIR:-}" ] && [ -d "$JOURNAL_DIR" ]; then
    mkdir -p "$d/journal"; cp -a "$JOURNAL_DIR"/. "$d/journal"/
    journal_manifest "$d/journal" >"$d/journal.sha256"
    printf 'journal\tcaptured\t%s\n' "$(now)" >>"$d/meta.tsv"
  fi
  printf 'finished\t%s\n' "$(now)" >>"$d/meta.tsv"
  set -e
}

# restore_into <volume> <label>: fresh Postgres volume, restore the dump, fingerprint before any gateway boot.
restore_into() {
  compose stop --timeout 30 gateway >"$EVIDENCE_DIR/$2-gateway-stop.log" 2>&1
  PG_VOLUME="$1"
  compose up --detach --no-deps --force-recreate postgres >"$EVIDENCE_DIR/$2-postgres-up.log" 2>&1
  wait_for_postgres
  RESTORE_PG_READY_AT="$(now)"
  compose exec -T postgres pg_restore -U pointsman -d pointsman --no-owner --exit-on-error --single-transaction \
    <"$EVIDENCE_DIR/backup.dump" >"$EVIDENCE_DIR/$2-pg-restore.log" 2>&1
  RESTORE_DONE_AT="$(now)"
  fingerprint "$2-fingerprint.psv"
  check "$2.table_fingerprints_match_snapshot" "$(sha256sum <"$EVIDENCE_DIR/snapshot-fingerprint.psv" | cut -d' ' -f1)" \
    "$(sha256sum <"$EVIDENCE_DIR/$2-fingerprint.psv" | cut -d' ' -f1)"
  psql_q "select id || '|' || status from api_keys order by id" >"$EVIDENCE_DIR/$2-key-status.psv"
  check "$2.key_statuses_match_snapshot" "$(cat "$EVIDENCE_DIR/snapshot-key-status.psv" | sha256sum | cut -d' ' -f1)" \
    "$(sha256sum <"$EVIDENCE_DIR/$2-key-status.psv" | cut -d' ' -f1)"
}

# attest_from_snapshot <label>: reopen every fenced budget slot at the balances the backup-time Redis snapshot held.
# The evidence is the snapshot taken with the gateway stopped at backup; spend after the backup is the RPO window,
# recorded separately. A slot whose snapshot holds no cost counter is attested with none.
attest_from_snapshot() { attest_from_counters "$1" snapshot-redis-counters.tsv; }

# attest_from_counters <label> <counters.tsv>: reopen every fenced slot at the balances that capture holds.
attest_from_counters() {
  local label="$1" source="$2" tags tag generation balances status evidence attested=0 before after
  curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" "http://127.0.0.1:$GATEWAY_PORT/admin/budget/trust" \
    >"$EVIDENCE_DIR/$label-trust-before-attest.json"
  tags="$(jq -r '.[] | select(.state == "FENCED") | .tag' "$EVIDENCE_DIR/$label-trust-before-attest.json")"
  check "$label.fenced_budget_slots" 2 "$(printf '%s\n' "$tags" | grep -c . || true)"
  evidence="$source sha256 $(sha256sum <"$EVIDENCE_DIR/$source" | cut -d' ' -f1)"
  for tag in $tags; do
    generation="$(jq -er --arg tag "$tag" '.[] | select(.tag == $tag) | .generation' "$EVIDENCE_DIR/$label-trust-before-attest.json")"
    balances="$(awk -F '\t' -v prefix="{$tag}:limitrule:" 'index($1, prefix) == 1 && $2 == "string" { print $1 "\t" $4 }' \
      "$EVIDENCE_DIR/$source" | jq -Rn '[inputs | split("\t") | {(.[0]): (.[1] | tonumber)}] | add // {}')"
    # Step 3, B3 (P4): the gateway refuses a balance below what its own durable evidence proves (a held settlement,
    # say). A counter below that floor is raised to it, and the raise is recorded: the submitted balances are the input.
    curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" "http://127.0.0.1:$GATEWAY_PORT/admin/budget/trust/$tag/evidence" \
      >"$EVIDENCE_DIR/$label-evidence-$tag.json"
    record "$label.counters_raised_to_evidence_floor.$tag" "$(jq -c --argjson b "$balances" \
      '[.counters[] | select(($b[.counterKey] // null) != null and $b[.counterKey] < .attestationFloor)
        | {(.counterKey): {from: $b[.counterKey], to: .attestationFloor}}] | add // {}' "$EVIDENCE_DIR/$label-evidence-$tag.json")"
    balances="$(jq -c --argjson b "$balances" \
      '$b + ([.counters[] | select(($b[.counterKey] // null) != null and $b[.counterKey] < .attestationFloor)
        | {(.counterKey): .attestationFloor}] | add // {})' "$EVIDENCE_DIR/$label-evidence-$tag.json")"
    jq -r 'to_entries[] | "\(.key)\t\(.value)"' <<<"$balances" >>"$EVIDENCE_DIR/$label-attest-input.tsv"
    # Q05.09 (v1 qualification gate 5): a stale or wrong generation is refused WITHOUT MUTATION - the trust row and its
    # attested-balance rows are fingerprinted before and after - and the reviewed generation then succeeds exactly once
    # (the same submission again is refused and writes nothing).
    trust_state() { printf '%s|%s' "$(psql_q "select generation || '/' || state from budget_trust where tag = '$tag'")" \
      "$(psql_q "select count(*) from budget_counter_init where tag = '$tag'")"; }
    if [ "${RESTORE_V1:-false}" = true ] && [ "$attested" = 0 ]; then
      before="$(trust_state)"
      status="$(curl -sS -o "$EVIDENCE_DIR/$label-attest-wrong-generation-$tag.json" -w '%{http_code}' -u "$ADMIN_USER:$ADMIN_PASSWORD" \
        -H 'Content-Type: application/json' \
        --data "$(jq -nc --arg evidence "$evidence" --argjson generation "$((generation + 1))" --argjson balances "$balances" '{expected_generation:$generation,evidence_ref:$evidence,balances:$balances}')" \
        "http://127.0.0.1:$GATEWAY_PORT/admin/budget/trust/$tag/attest" || true)"
      check "$label.q0509.wrong_generation_refused" 409 "$status"
      check "$label.q0509.wrong_generation_mutated_nothing" "$before" "$(trust_state)"
    fi
    status="$(curl -sS -o "$EVIDENCE_DIR/$label-attest-$tag.json" -w '%{http_code}' -u "$ADMIN_USER:$ADMIN_PASSWORD" \
      -H 'Content-Type: application/json' \
      --data "$(jq -nc --arg evidence "$evidence" --argjson generation "$generation" --argjson balances "$balances" '{expected_generation:$generation,evidence_ref:$evidence,balances:$balances}')" \
      "http://127.0.0.1:$GATEWAY_PORT/admin/budget/trust/$tag/attest" || true)"
    check "$label.attest_$tag" 200 "$status"
    if [ "${RESTORE_V1:-false}" = true ] && [ "$attested" = 0 ]; then
      after="$(trust_state)"
      status="$(curl -sS -o "$EVIDENCE_DIR/$label-attest-replayed-$tag.json" -w '%{http_code}' -u "$ADMIN_USER:$ADMIN_PASSWORD" \
        -H 'Content-Type: application/json' \
        --data "$(jq -nc --arg evidence "$evidence" --argjson generation "$generation" --argjson balances "$balances" '{expected_generation:$generation,evidence_ref:$evidence,balances:$balances}')" \
        "http://127.0.0.1:$GATEWAY_PORT/admin/budget/trust/$tag/attest" || true)"
      check "$label.q0509.second_attestation_refused" 409 "$status"
      check "$label.q0509.second_attestation_mutated_nothing" "$after" "$(trust_state)"
    fi
    attested=$((attested + 1))
  done
  record "$label.budget_slots_attested" "$attested"
}

# cost_counters <counters.tsv>: sorted "key<TAB>micros" for every budget cost counter - a string named {tag}:limitrule:...
# (the rate windows are rl:tb: hashes). Exactly the set attest_from_snapshot attests.
cost_counters() {
  awk -F '\t' 'index($1, "{") == 1 && index($1, ":limitrule:") > 0 && $2 == "string" { print $1 "\t" $4 }' \
    "$EVIDENCE_DIR/$1" | sort
}

# counter_label <key>: the rule id's first block plus the credential's, readable in verdict names.
counter_label() {
  local rule credential
  rule="$(printf '%s' "$1" | sed -E 's/^.*:limitrule:([0-9a-f]{8}).*$/\1/')"
  credential="$(printf '%s' "$1" | sed -nE 's/^.*:credential=([0-9a-f]{8}).*$/\1/p')"
  printf '%s%s' "$rule" "${credential:+-credential-$credential}"
}

# attested_matches_snapshot <label>: what attestation persisted is exactly the backup-time evidence, counter for counter.
attested_matches_snapshot() {
  local label="$1"
  psql_q "select counter_key || E'\t' || initial_micros from budget_counter_init where basis = 'ATTESTED'" \
    | sort >"$EVIDENCE_DIR/$label-attested-balances.tsv"
  cost_counters snapshot-redis-counters.tsv >"$EVIDENCE_DIR/snapshot-cost-counters.tsv"
  # what attestation persisted is exactly what was submitted; the submission is the snapshot except where the evidence
  # floor raised a counter (recorded per tag as counters_raised_to_evidence_floor)
  sort "$EVIDENCE_DIR/$label-attest-input.tsv" >"$EVIDENCE_DIR/$label-attest-input.sorted.tsv"
  check "$label.recovery.attested_balances_equal_submitted" \
    "$(sha256sum <"$EVIDENCE_DIR/$label-attest-input.sorted.tsv" | cut -d' ' -f1)" \
    "$(sha256sum <"$EVIDENCE_DIR/$label-attested-balances.tsv" | cut -d' ' -f1)"
  record "$label.recovery.attested_differs_from_backup_snapshot_on" \
    "$(join -t "$(printf '\t')" "$EVIDENCE_DIR/snapshot-cost-counters.tsv" "$EVIDENCE_DIR/$label-attest-input.sorted.tsv" \
       | awk -F '\t' '$2 != $3' | wc -l | tr -d ' ') counters"
}

# verify_restored <label> [fenced]: boot the gateway on the restored database and check authorization. "fenced" is
# the Redis-lost case: every budgeted key refuses 503 budget_recovering until its slot is attested, and only then do
# the ordinary checks run.
verify_restored() {
  local label="$1" before after fenced_before
  if [ "$ACCEPTANCE" = true ] && [ "$label" = restore-b ]; then
    # review 49, F4: restore B is the SECOND failure of the same lineage - the journal volume is the one restore A left
    # (its archive included), the database is restored again from the same backup, from before A's attestations
    acc_lineage_journal_before_boot "$label"
  else
    restore_journal
    journal_manifest "$JOURNAL_DIR" >"$EVIDENCE_DIR/$label-journal-before-boot.sha256"
    check "$label.journal_before_boot_matches_failure_copy" \
      "$(sha256sum <"$EVIDENCE_DIR/journal-at-failure.sha256" | cut -d' ' -f1)" \
      "$(sha256sum <"$EVIDENCE_DIR/$label-journal-before-boot.sha256" | cut -d' ' -f1)"
    if [ "$ACCEPTANCE" = true ]; then
      check "acceptance.$label.journal_held_settlements_before_boot" 2 "$(journal_scan "$JOURNAL_DIR" count --selector request-settled)"
      record "$label.journal_entries_before_boot" "request=$(journal_request_entries) dispatch=$(journal_dispatch_entries)"
    else
      check "$label.journal_request_entries_before_boot" 1 "$(journal_request_entries)"
      check "$label.journal_dispatch_entries_before_boot" 1 "$(journal_dispatch_entries)"
    fi
  fi
  if [ "${RESTORE_V1:-false}" = true ] && [ "$label" = restore-a ]; then
    # Q05.08: a truncated journal record (the first half of the held record, under a fresh name) must be set aside
    # intact and named, and must not stop the rest of the journal.
    TRUNCATED_NAME="$(cat /proc/sys/kernel/random/uuid).json"
    held_record="$(journal_scan "$JOURNAL_DIR" paths --name "$HELD_EVENT_ID.json" | sed -n '1p')"
    head -c "$(( $(wc -c <"$held_record") / 2 ))" "$held_record" >"$JOURNAL_DIR/$TRUNCATED_NAME"
    chown --reference="$held_record" "$JOURNAL_DIR/$TRUNCATED_NAME"
    TRUNCATED_SHA="$(sha256sum <"$JOURNAL_DIR/$TRUNCATED_NAME" | cut -d' ' -f1)"
    record "$label.q0508.planted_truncated_record" "$TRUNCATED_NAME"
  fi
  # The supported restore procedure (docs/operating-notes.md, batch 45): every gateway started after a database restore
  # declares it, so a tenant first budgeted after the backup can never start again at zero. The boundary must exist
  # before traffic; tags it holds are recorded (both drill tenants spent before the backup, so none is expected).
  DECLARED_RESTORE_ID="drill-$MARKER-$label"
  ACC_SCENARIO_STARTED="$(date -u +%s)"   # alerts fired from this boot on count (the acceptance mode's sink checks)
  compose up --detach --no-deps gateway >"$EVIDENCE_DIR/$label-gateway-up.log" 2>&1
  wait_for_ready
  GATEWAY_READY_AT="$(now)"
  check "$label.recovery_boundary_declared_before_traffic" 1 "$(psql_q "select count(*) from budget_recovery_boundary \
    where source = 'DECLARED_RESTORE' and source_ref = '$DECLARED_RESTORE_ID' and closed_at is null")"
  if [ "$ACCEPTANCE" = true ]; then
    acc_reopen "$label" "$([ "${2:-}" = fenced ] && echo lost || echo retained)"
    return
  fi
  if [ "${2:-}" != fenced ]; then
    # Step 3, B2: a declared restore now holds every tag that was TRUSTED in the restored database (FENCED
    # declared_restore): a retained counter is not proof of a complete balance. This legacy scenario reopens them at the
    # retained counters' own values - what it used to serve from without attesting - so its arithmetic below is
    # unchanged. The acceptance mode attests from independent ground truth instead.
    redis_counters "$label-retained-counters.tsv"
    attest_from_counters "$label" "$label-retained-counters.tsv"
  fi
  if [ "${2:-}" = fenced ]; then
    # The re-grant check (run 7 failed it 51/52): with Redis lost, no budgeted key may be admitted against a counter
    # that reads as zero.
    SAFE_REFUSAL_F0="$failures"
    fenced_before="$(provider_count)"
    check "$label.active_key_refused_while_fenced" 503 "$(chat "$ACTIVE_KEY" gpt-restore "$label-fenced-active")"
    check "$label.refusal_code_is_budget_recovering" 1 \
      "$(grep -l '"budget_recovering"' "$EVIDENCE_DIR"/responses/*-"$label"-fenced-active.json 2>/dev/null | wc -l | tr -d ' ')"
    check "$label.tenant_b_refused_while_fenced" 503 "$(chat "$TENANT_B_KEY" gpt-restore-other "$label-fenced-tenant-b")"
    check "$label.budget_key_refused_while_fenced" 503 "$(chat "$BUDGET_KEY" gpt-restore "$label-fenced-budget")"
    check "$label.provider_calls_while_fenced" 0 "$(( $(provider_count) - fenced_before ))"
    SAFE_REFUSAL_FAILURES=$((failures - SAFE_REFUSAL_F0))
    REOPEN_F0="$failures"
    attest_from_snapshot "$label"
    attested_matches_snapshot "$label"
  fi
  before="$(provider_count)"
  FIRST_STATUS="$(chat "$ACTIVE_KEY" gpt-restore "$label-first")"
  FIRST_COMPLETION_AT="$(now)"
  check "$label.active_key_serves" 200 "$FIRST_STATUS"
  check "$label.schema_version" "$SNAPSHOT_SCHEMA" "$(schema_version)"
  check "$label.revoked_key_refused" "$SNAPSHOT_REVOKED_STATUS" "$(chat "$REVOKED_KEY" gpt-restore "$label-revoked")"
  check "$label.model_restriction_refused" "$SNAPSHOT_RESTRICTED_STATUS" "$(chat "$ACTIVE_KEY" gpt-restore-other "$label-restricted")"
  check "$label.second_tenant_serves" 200 "$(chat "$TENANT_B_KEY" gpt-restore-other "$label-tenant-b")"
  after="$(provider_count)"
  check "$label.provider_calls_for_two_admitted_requests" 2 "$((after - before))"
  check "$label.budget_key_still_exhausted" "$SNAPSHOT_BUDGET_STATUS" "$(chat "$BUDGET_KEY" gpt-restore "$label-budget")"
  record "$label.tags_held_by_recovery_boundary" "$(psql_q "select count(*) from budget_trust where state = 'RECOVERING'")"
  if [ "${2:-}" = fenced ]; then
    REOPEN_FAILURES=$((failures - REOPEN_F0))
  fi
}

trap cleanup EXIT
mkdir -p "$EVIDENCE_DIR/responses"
printf 'RUNNING\n' >"$EVIDENCE_DIR/status"
git -C "$ROOT" rev-parse HEAD >"$EVIDENCE_DIR/source-commit.txt" 2>/dev/null \
  || cp "$ROOT/../source-commit.txt" "$EVIDENCE_DIR/source-commit.txt" 2>/dev/null || true
compose config >"$EVIDENCE_DIR/effective-compose.yml"

# ---- 1. Seed -----------------------------------------------------------------------------------
# Build the gateway from THIS tree. `compose up` reuses an existing image of the project's name, and on the test host that
# image was from 14 September (schema 52, no budget fence): run 7 restored against it, admitted budgeted traffic after
# Redis loss and read as a fence regression. The second stale-image run on that host, so the drill refuses rather than
# trusting the cache: it builds, records what it built, and checks the schema the gateway reports.
compose build gateway >"$EVIDENCE_DIR/compose-build.log" 2>&1 || { echo "gateway image build failed" >&2; exit 1; }
docker image inspect --format '{{.Id}} created {{.Created}}' "$PROJECT-gateway" >"$EVIDENCE_DIR/gateway-image.txt" 2>&1 || true
record seed.gateway_image "$(cat "$EVIDENCE_DIR/gateway-image.txt")"
EXPECTED_SCHEMA="$(find "$ROOT/gateway/src/main/resources/db/migration" -name 'V*__*.sql' -printf '%f\n' \
  | sed -E 's/^V([0-9]+)__.*$/\1/' | sort -n | tail -1)"
compose up --detach gateway wiremock >"$EVIDENCE_DIR/compose-up.log" 2>&1
wait_for_ready
if [ "$(schema_version)" != "$EXPECTED_SCHEMA" ]; then
  echo "the gateway migrated to schema $(schema_version), but this tree's newest migration is V$EXPECTED_SCHEMA: stale image" >&2
  exit 1
fi
record seed.schema_version_is_this_tree "$EXPECTED_SCHEMA"
for container_id in $(compose ps -q); do
  docker inspect --format '{{.Name}} {{.Image}}' "$container_id"
done >"$EVIDENCE_DIR/service-image-identities.txt"
psql_q "select version()" >"$EVIDENCE_DIR/postgres-version.txt"
JOURNAL_DIR="$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/data/usage"}}{{.Source}}{{end}}{{end}}' "$(compose ps -q gateway)")"
test -n "$JOURNAL_DIR" || { echo "usage journal is not mounted" >&2; exit 1; }

curl -fsS -H 'Content-Type: application/json' "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings" --data '
  {"priority":5,"request":{"method":"POST","urlPath":"/v1/chat/completions"},
   "response":{"status":200,"headers":{"Content-Type":"application/json"},
     "jsonBody":{"id":"chatcmpl-restore","object":"chat.completion","created":1700000000,"model":"gpt-restore",
       "choices":[{"index":0,"message":{"role":"assistant","content":"restore drill"},"finish_reason":"stop"}],
       "usage":{"prompt_tokens":25,"completion_tokens":50,"total_tokens":75}}}}' >/dev/null

for model in gpt-restore gpt-restore-other; do
  post_admin /admin/registry/models "$(jq -nc --arg id "$model" \
    --argjson caps "$MODEL_CAPABILITIES" '{provider_name:"openai",model_id:$id,input_per1k:0.0002,output_per1k:0.0006,context_window:128000,capabilities:$caps,enabled:true}')" \
    >"$EVIDENCE_DIR/seed-model-$model.json"
done

org_a="$(post_admin /admin/organizations "$(jq -nc --arg n "restore-a-$MARKER" '{name:$n,max_budget:10}')")"
ORG_A_ID="$(jq -er '.id' <<<"$org_a")"
org_b="$(post_admin /admin/organizations "$(jq -nc --arg n "restore-b-$MARKER" '{name:$n,max_budget:10}')")"
ORG_B_ID="$(jq -er '.id' <<<"$org_b")"

issue() {
  post_admin "/admin/organizations/$1/keys" "$(jq -nc --arg label "$2" --arg model "$3" --argjson budget "$4" \
    '{label:$label,kind:"service",allowed_models:[$model],budget_usd:$budget,rate_limit_rpm:100000,rate_limit_tpm:100000000}')"
}
active="$(issue "$ORG_A_ID" restore-active gpt-restore 5)"
ACTIVE_KEY="$(jq -er '.key' <<<"$active")"; ACTIVE_KEY_ID="$(jq -er '.id' <<<"$active")"
revoked="$(issue "$ORG_A_ID" restore-revoked gpt-restore 5)"
REVOKED_KEY="$(jq -er '.key' <<<"$revoked")"; REVOKED_KEY_ID="$(jq -er '.id' <<<"$revoked")"
budget="$(issue "$ORG_A_ID" restore-budget gpt-restore 0.00009)"
BUDGET_KEY="$(jq -er '.key' <<<"$budget")"; BUDGET_KEY_ID="$(jq -er '.id' <<<"$budget")"
tenant_b="$(issue "$ORG_B_ID" restore-tenant-b gpt-restore-other 5)"
TENANT_B_KEY="$(jq -er '.key' <<<"$tenant_b")"
TENANT_B_KEY_ID="$(jq -er '.id' <<<"$tenant_b")"
[ "$ACCEPTANCE" != true ] || acc_seed_keys
curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -X DELETE "http://127.0.0.1:$GATEWAY_PORT/admin/keys/$REVOKED_KEY_ID" \
  -o "$EVIDENCE_DIR/seed-revoke.json" -w '%{http_code}\n' >"$EVIDENCE_DIR/seed-revoke-status.txt"
curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -X PUT -H 'Content-Type: application/json' \
  --data '{"unknown_model":"reject","on_denied":"reject"}' \
  "http://127.0.0.1:$GATEWAY_PORT/admin/keys/$ACTIVE_KEY_ID/policy" >"$EVIDENCE_DIR/seed-key-policy.json"

for i in 1 2 3 4 5; do check "seed.active_request_$i" 200 "$(chat "$ACTIVE_KEY" gpt-restore seed-active)"; done
for i in 1 2; do check "seed.tenant_b_request_$i" 200 "$(chat "$TENANT_B_KEY" gpt-restore-other seed-tenant-b)"; done
budget_admitted=0
SNAPSHOT_BUDGET_STATUS=""
for _ in $(seq 1 8); do
  status="$(chat "$BUDGET_KEY" gpt-restore seed-budget)"
  if [ "$status" = 200 ]; then budget_admitted=$((budget_admitted + 1)); else SNAPSHOT_BUDGET_STATUS="$status"; break; fi
done
record seed.budget_key_admitted_before_refusal "$budget_admitted"
check seed.budget_key_refused 402 "$SNAPSHOT_BUDGET_STATUS"
SNAPSHOT_REVOKED_STATUS="$(chat "$REVOKED_KEY" gpt-restore seed-revoked)"
check seed.revoked_key_refused 401 "$SNAPSHOT_REVOKED_STATUS"
SNAPSHOT_RESTRICTED_STATUS="$(chat "$ACTIVE_KEY" gpt-restore-other seed-restricted)"
record seed.restricted_model_status "$SNAPSHOT_RESTRICTED_STATUS"
test "$SNAPSHOT_RESTRICTED_STATUS" != 200 || check seed.restricted_model_refused non-200 200
wait_journal_drained
if [ "$ACCEPTANCE" = true ]; then acc_seed_traffic; wait_journal_drained; acc_seed_calibration; fi

# ---- 2. Stopped-write consistent backup ---------------------------------------------------------
compose stop --timeout 30 gateway >"$EVIDENCE_DIR/backup-gateway-stop.log" 2>&1
check backup.journal_pending_at_backup 0 "$(journal_pending)"
# v1 (gate 5): with the manifest on, a stopped gateway leaves owed counter corrections it had not yet applied OWED in
# the database, and the Redis snapshot taken now does not contain them - the consistent backup pair is the database
# (with its OWED rows) plus this snapshot. They are recorded by identity: the recovery arithmetic below needs them.
: >"$EVIDENCE_DIR/backup-owed.tsv"
if [ "${RESTORE_V1:-false}" = true ]; then
  psql_q "select counter_reservation_id || chr(9) || counter_key || chr(9) || apply_delta_micros from counter_reservation
          where apply_state in ('OWED', 'APPLYING', 'PRESERVED') order by 1" >"$EVIDENCE_DIR/backup-owed.tsv"
  record backup.owed_corrections_pending "$(grep -c . "$EVIDENCE_DIR/backup-owed.tsv" || true)"
fi
# Synthetic historical storage rows, explicitly marked and outside the current billing
# month. They never enter the live org-A budget-loss arithmetic or stand in for provider
# traffic. Generate them with the gateway stopped so the failure window stays unchanged.
record seed.storage_rows_requested "$SEED_ROWS"
if [ "$SEED_ROWS" -gt 0 ]; then
  SEED_STARTED_AT="$(now)"
  for ((start=1; start<=SEED_ROWS; start+=SEED_BATCH_ROWS)); do
    end=$((start + SEED_BATCH_ROWS - 1)); [ "$end" -le "$SEED_ROWS" ] || end="$SEED_ROWS"
    psql_q "insert into usage_events (org_id, api_key_id, model, provider, prompt_tokens,
      completion_tokens, total_tokens, cost_usd, cache_hit, created_at, origin, usage_provenance, trace_id)
      select '$ORG_B_ID'::uuid, '$TENANT_B_KEY_ID'::uuid, 'gpt-restore-other', 'openai',
      25, 50, 75, 0.000035, false,
      date_trunc('month', now()) - ((n % 2592000) + 1) * interval '1 second',
      'UPSTREAM', 'OBSERVED', '$SEED_MARKER' from generate_series($start, $end) n" \
      >>"$EVIDENCE_DIR/storage-seed.log"
  done
  check seed.storage_rows_exact "$SEED_ROWS" "$(psql_q "select count(*) from usage_events where trace_id='$SEED_MARKER'")"
  check seed.storage_rows_in_current_month 0 "$(psql_q "select count(*) from usage_events where trace_id='$SEED_MARKER' and created_at >= date_trunc('month', now())")"
  record seed.storage_seconds "$(elapsed "$SEED_STARTED_AT" "$(now)")"
  psql_q "select pg_database_size(current_database()),pg_total_relation_size('usage_events')" \
    >"$EVIDENCE_DIR/storage-size-bytes.psv"
  psql_q "select count(*),min(created_at),max(created_at),min(id),max(id) from usage_events where trace_id='$SEED_MARKER'" \
    >"$EVIDENCE_DIR/storage-seed-manifest.psv"
fi
fingerprint snapshot-fingerprint.psv
psql_q "select id || '|' || status from api_keys order by id" >"$EVIDENCE_DIR/snapshot-key-status.psv"
SNAPSHOT_SCHEMA="$(schema_version)"
SNAPSHOT_LEDGER_MICROS="$(ledger_micros)"
redis_counters snapshot-redis-counters.tsv
diag backup-snapshot
# Organisation A's tag: the tag of the active key's cost counter. The post-backup traffic runs on that key only.
ORG_A_TAG="$(cost_counters snapshot-redis-counters.tsv \
  | awk -F '\t' -v credential="credential=$ACTIVE_KEY_ID:" 'index($1, credential) > 0 { key = $1; sub(/^\{/, "", key); sub(/\}.*$/, "", key); print key; exit }')"
test -n "$ORG_A_TAG" || { echo "no cost counter for the active key in the backup-time snapshot" >&2; exit 1; }
record backup.org_a_tag "$ORG_A_TAG"
BACKUP_STARTED_AT="$(now)"
BACKUP_EPOCH="$(date -u +%s)"
compose exec -T postgres pg_dump -U pointsman -d pointsman -Fc >"$EVIDENCE_DIR/backup.dump"
BACKUP_DONE_AT="$(now)"
(cd "$EVIDENCE_DIR" && sha256sum backup.dump >backup.dump.sha256)
compose exec -T postgres pg_restore --list <"$EVIDENCE_DIR/backup.dump" >"$EVIDENCE_DIR/backup-toc.txt"
if [ "${RESTORE_V1:-false}" = true ]; then
  # Q05.08 (v1 qualification gate 5): a copy is verified before use, and a damaged one fails clearly without touching
  # the original or leaving a half-restored database. The custom format's table of contents sits at the front, so a
  # truncated copy can still list; the checksum is the check, and a restore of it into a scratch database must fail
  # inside one transaction and leave no table behind.
  head -c "$(( $(wc -c <"$EVIDENCE_DIR/backup.dump") / 2 ))" "$EVIDENCE_DIR/backup.dump" >"$EVIDENCE_DIR/backup-truncated.dump"
  check backup.q0508.checksum_accepts_the_backup yes \
    "$( (cd "$EVIDENCE_DIR" && sha256sum -c backup.dump.sha256 >/dev/null 2>&1) && echo yes || echo no)"
  check backup.q0508.checksum_refuses_the_truncated_copy no \
    "$( [ "$(sha256sum <"$EVIDENCE_DIR/backup-truncated.dump" | cut -d' ' -f1)" = "$(cut -d' ' -f1 "$EVIDENCE_DIR/backup.dump.sha256")" ] && echo yes || echo no)"
  compose exec -T postgres psql -U pointsman -d pointsman -c 'create database restore_verify' >/dev/null
  set +e
  compose exec -T postgres pg_restore -U pointsman -d restore_verify --no-owner --exit-on-error --single-transaction \
    <"$EVIDENCE_DIR/backup-truncated.dump" >"$EVIDENCE_DIR/backup-truncated-restore.log" 2>&1
  truncated_rc=$?
  set -e
  record backup.q0508.truncated_restore_exit "$truncated_rc"
  check backup.q0508.truncated_restore_fails yes "$([ "$truncated_rc" != 0 ] && echo yes || echo no)"
  check backup.q0508.truncated_restore_left_no_table 0 \
    "$(compose exec -T postgres psql -U pointsman -d restore_verify -At -c "select count(*) from pg_tables where schemaname = 'public'")"
  compose exec -T postgres psql -U pointsman -d pointsman -c 'drop database restore_verify' >/dev/null
  check backup.q0508.original_unchanged yes \
    "$( (cd "$EVIDENCE_DIR" && sha256sum -c backup.dump.sha256 >/dev/null 2>&1) && echo yes || echo no)"
fi
# Secrets are preserved SEPARATELY from the dump. This drill's pepper is a disposable test value.
printf 'POINTSMAN_AUTH_PEPPER=%s\nPOINTSMAN_KEY_ENVIRONMENT=test\n' "$AUTH_PEPPER" >"$EVIDENCE_DIR/secrets-kept-apart.env"
chmod 600 "$EVIDENCE_DIR/secrets-kept-apart.env"
record backup.seconds "$(elapsed "$BACKUP_STARTED_AT" "$BACKUP_DONE_AT")"
record backup.bytes "$(wc -c <"$EVIDENCE_DIR/backup.dump" | tr -d ' ')"
record backup.schema_version "$SNAPSHOT_SCHEMA"

# ---- 3. Post-backup window: acknowledged rows, then one OBSERVED entry held by the journal -------
compose start gateway >"$EVIDENCE_DIR/post-backup-gateway-start.log" 2>&1
wait_for_ready
for i in $(seq 1 "$POST_BACKUP_REQUESTS"); do check "window.acknowledged_request_$i" 200 "$(chat "$ACTIVE_KEY" gpt-restore window)"; done
[ "$ACCEPTANCE" != true ] || acc_window_traffic
wait_journal_drained
sleep 1
psql_q "select event_id from usage_events where created_at > to_timestamp($BACKUP_EPOCH) order by 1" >"$EVIDENCE_DIR/window-acknowledged-event-ids.txt"
check window.acknowledged_rows_after_backup "$((POST_BACKUP_REQUESTS + ${ACC_WINDOW_EXTRA:-0}))" "$(sed '/^$/d' "$EVIDENCE_DIR/window-acknowledged-event-ids.txt" | wc -l | tr -d ' ')"
WINDOW_LOST_MICROS="$(psql_q "select coalesce(round(sum(cost_usd) * 1000000), 0)::bigint from usage_events where created_at > to_timestamp($BACKUP_EPOCH)")"
diag window-drained

if [ "$ACCEPTANCE" = true ]; then
  acc_held_window   # two held settlements (+/- delta) and one request still at the provider
else
held_marker="$MARKER-held"
curl -fsS -H 'Content-Type: application/json' "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings" --data "$(jq -nc --arg m "$held_marker" '
  {priority:1,request:{method:"POST",urlPath:"/v1/chat/completions",
     bodyPatterns:[{matchesJsonPath:("$[?(@.messages[0].content == \"" + $m + "\")]")}]},
   response:{status:200,headers:{"Content-Type":"application/json"},fixedDelayMilliseconds:10000,
     jsonBody:{id:"chatcmpl-held",object:"chat.completion",created:1700000000,model:"gpt-restore",
       choices:[{index:0,message:{role:"assistant",content:"held"},finish_reason:"stop"}],
       usage:{prompt_tokens:25,completion_tokens:50,total_tokens:75}}}}')" >/dev/null
received_before="$(provider_count)"
curl -sS --max-time 45 -o "$EVIDENCE_DIR/responses/held.json" -w '%{http_code}' \
  -H "Authorization: Bearer $ACTIVE_KEY" -H 'Content-Type: application/json' -H 'X-Cache-Control: no-cache' \
  --data "$(jq -nc --arg m "$held_marker" '{model:"gpt-restore",temperature:0,max_tokens:50,messages:[{role:"user",content:$m}]}')" \
  "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" >"$EVIDENCE_DIR/held-status.txt" 2>"$EVIDENCE_DIR/held.stderr" &
held_pid=$!
for _ in $(seq 1 200); do test "$(provider_count)" -gt "$received_before" && break; sleep 0.1; done
test "$(provider_count)" -gt "$received_before" || { echo "held request never reached the provider" >&2; exit 1; }
compose stop --timeout 0 postgres >"$EVIDENCE_DIR/held-postgres-stop.log" 2>&1
wait "$held_pid" || true
check window.held_request_client_status 200 "$(cat "$EVIDENCE_DIR/held-status.txt")"
held_file=""
for _ in $(seq 1 80); do
  # V52: select the request entry by suffix; the send's .dispatch.json sits beside it.
  held_file="$(journal_scan "$JOURNAL_DIR" paths --selector request-settled | sed -n '1p')"
  test -n "$held_file" && break
  sleep 0.1
done
test -n "$held_file" || { echo "held OBSERVED entry was not journaled" >&2; exit 1; }
cp "$held_file" "$EVIDENCE_DIR/held-journal-entry.json"
# The held request's own journaled cost: spent after the backup, recovered by the ledger through the journal, and not in
# any backup-time counter.
HELD_COST_MICROS="$(jq -er '(.costUsd | tonumber) * 1000000 + 0.5 | floor' "$EVIDENCE_DIR/held-journal-entry.json")"
record window.held_cost_micros "$HELD_COST_MICROS"
# D-2 (diagnosed 8 Oct 2026, cqd2-restore-20261008T183543Z): what the held request left ON EACH COUNTER. Under
# transaction-first settlement (legacyAdjustment DEFERRED) the Redis adjustment is not run inline - the settlement
# transaction records it OWED and the applier runs it later - so a settlement that never committed (PostgreSQL stopped
# under it) leaves the counter at the RESERVED amount; the owed difference (actual - reserved) lives only in the held
# journal record. With an inline adjustment (APPLIED and the legacy outcomes) the counter holds the actual cost. The
# original oracle assumed the actual cost on every counter and passed only when the estimate equalled it.
held_counter_micros() {   # held_counter_micros <counter key>: micros the held request left there, or a reason it is unknown
  # Review 42: ONE state policy, shared with restore-diag.py. DEFERRED - the reservation, only when the source database's
  # counter_reservation row (failure-held-reservations.psv: same id and key, same amount, ADMITTED, unsettled) agrees;
  # APPLIED - the actual cost; any other state (UNKNOWN, FENCED, NOT_APPLIED, NONE, absent) or a duplicate entry does
  # not establish what the counter holds.
  local entry n state rid reserved row
  n="$(jq -r --arg k "$1" '[.settlement.counters[]? | select(.counterKey == $k)] | length' "$EVIDENCE_DIR/held-journal-entry.json")"
  [ "$n" = 1 ] || { echo "entries:$n"; return; }
  entry="$(jq -r --arg k "$1" '.settlement.counters[] | select(.counterKey == $k)
                             | [(.legacyAdjustment // "absent"), .counterReservationId, (.reservedMicros | tostring)] | join("|")' \
           "$EVIDENCE_DIR/held-journal-entry.json")"
  IFS='|' read -r state rid reserved <<<"$entry"
  case "$state" in
    APPLIED) echo "$HELD_COST_MICROS" ;;
    DEFERRED)
      row="$(awk -F '|' -v id="$rid" '$1 == id' "$EVIDENCE_DIR/failure-held-reservations.psv" 2>/dev/null)"
      if [ -z "$row" ]; then echo "no-source-row"
      elif [ "$row" = "$rid|$1|$reserved|ADMITTED|" ]; then echo "$reserved"
      else echo "contradicted"; fi ;;
    *) echo "unsupported:$state" ;;
  esac
}
HELD_EVENT_ID="$(jq -er '.eventId' "$held_file")"
check window.held_entry_provenance OBSERVED "$(jq -er '.usageProvenance' "$held_file")"
# V52: the held request names its serving send; that send's settled dispatch entry is held beside it.
HELD_DISPATCH_ID="$(jq -er '.attemptId' "$held_file")"
check window.held_dispatch_entry_present yes \
  "$([ "$(journal_scan "$JOURNAL_DIR" count --name "$HELD_EVENT_ID.$HELD_DISPATCH_ID.dispatch.json")" = 1 ] && echo yes || echo no)"
fi

# D-2 (review 38): the analyzer's EXPECTED population is the drill's own known facts, never inferred from the charges
# it finds - the organisation and active key, the acknowledged window requests, the held request and its journalled cost.
if [ "${RESTORE_DIAG:-false}" = true ]; then
  mkdir -p "$EVIDENCE_DIR/diag"
  jq -n --arg tag "$ORG_A_TAG" --arg key "$ACTIVE_KEY_ID" --arg held "$HELD_EVENT_ID" --argjson held_cost "$HELD_COST_MICROS" \
    --argjson backup_epoch "$BACKUP_EPOCH" --rawfile window "$EVIDENCE_DIR/window-acknowledged-event-ids.txt" \
    '{org_tag:$tag, active_key_id:$key, held_event_id:$held, held_cost_micros:$held_cost, backup_epoch:$backup_epoch,
      window_event_ids:($window | split("\n") | map(select(length > 0)))}' >"$EVIDENCE_DIR/diag/scope.json"
fi
diag held-journaled
# The failure point: gateway stops with the held entry still on its journal volume.
if [ "$ACCEPTANCE" = true ]; then
  # a crash, not a drain: a graceful stop could cancel and settle the in-flight request, which R6 needs unresolved
  compose kill gateway >"$EVIDENCE_DIR/failure-gateway-stop.log" 2>&1
else
  compose stop --timeout 30 gateway >"$EVIDENCE_DIR/failure-gateway-stop.log" 2>&1
fi
FAILURE_AT="$(now)"
if [ "$ACCEPTANCE" = true ]; then
  check failure.journal_held_settlements 2 "$(journal_scan "$JOURNAL_DIR" count --selector request-settled)"
  record failure.journal_entries "request=$(journal_request_entries) dispatch=$(journal_dispatch_entries)"
else
  check failure.journal_request_entries 1 "$(journal_request_entries)"
  check failure.journal_dispatch_entries 1 "$(journal_dispatch_entries)"
fi
# Independent copy of the failure-point journal: a replay deletes delivered files, so each restore
# scenario must start from this copy rather than from whatever an earlier scenario left behind.
JOURNAL_FAILURE_COPY="$EVIDENCE_DIR/journal-at-failure"
mkdir -p "$JOURNAL_FAILURE_COPY"
cp -a "$JOURNAL_DIR"/. "$JOURNAL_FAILURE_COPY"/
journal_manifest "$JOURNAL_FAILURE_COPY" >"$EVIDENCE_DIR/journal-at-failure.sha256"
check failure.journal_copy_matches_volume "$(journal_manifest "$JOURNAL_DIR" | sha256sum | cut -d' ' -f1)" \
  "$(sha256sum <"$EVIDENCE_DIR/journal-at-failure.sha256" | cut -d' ' -f1)"
redis_counters failure-redis-counters.tsv
diag failure-point
compose up --detach --no-deps postgres >"$EVIDENCE_DIR/failure-source-postgres-read.log" 2>&1
wait_for_postgres
psql_q "select event_id from usage_events order by 1" >"$EVIDENCE_DIR/source-event-ids.txt"
# review 42: the held request's reservations as the SOURCE database holds them, read before it is torn down
psql_q "select counter_reservation_id, counter_key, reserved_micros, state, coalesce(settled_micros::text, '')
        from counter_reservation where request_id = '$HELD_EVENT_ID' order by 1" >"$EVIDENCE_DIR/failure-held-reservations.psv"
[ "$ACCEPTANCE" != true ] || acc_failure_capture   # the in-flight reservation, then the ground truth is fixed
diag failure-source-db
if [ -s "$EVIDENCE_DIR/backup-owed.tsv" ]; then
  # The arithmetic's premise, checked rather than assumed: every correction owed at backup was applied by the failure.
  ids="$(cut -f1 "$EVIDENCE_DIR/backup-owed.tsv" | sed "s/.*/'&'/" | paste -sd, -)"
  check failure.backup_owed_corrections_applied "$(grep -c . "$EVIDENCE_DIR/backup-owed.tsv")" \
    "$(psql_q "select count(*) from counter_reservation where counter_reservation_id in ($ids) and apply_state = 'APPLIED'")"
fi
compose stop --timeout 30 postgres >>"$EVIDENCE_DIR/failure-source-postgres-read.log" 2>&1

# ---- 4A. Restore with Redis and the journal retained ---------------------------------------------
RESTORE_A_STARTED_AT="$(now)"
restore_into postgres_restored_a restore-a
verify_restored restore-a
if [ "$ACCEPTANCE" = true ]; then
  acc_after_restore restore-a
else
for _ in $(seq 1 120); do test "$(journal_pending)" = 0 && break; sleep 0.25; done
if [ "${RESTORE_V1:-false}" = true ]; then
  # v1: the restored database predates the held request's PREPARE rows, so its settled record is the only evidence of
  # those counters and is held, never acknowledged (EVIDENCE_HELD, slice S3 review) - while its usage and dispatch rows
  # are delivered (checked below). Exactly that one record may remain.
  check restore-a.q0508.truncated_record_set_aside_intact "$TRUNCATED_SHA" \
    "$(journal_scan "$JOURNAL_DIR" paths --selector quarantine --name "$TRUNCATED_NAME*.unreadable" | xargs -r sha256sum | cut -d' ' -f1)"
  check restore-a.q0508.truncated_record_named_in_log yes \
    "$(compose logs --no-color gateway >"$EVIDENCE_DIR/restore-a-gateway-log-for-quarantine-check.txt" 2>/dev/null; \
       grep -qF "$TRUNCATED_NAME could not be parsed and was preserved in quarantine" \
         "$EVIDENCE_DIR/restore-a-gateway-log-for-quarantine-check.txt" && echo yes || echo no)"
  check restore-a.journal_holds_only_the_held_record "$HELD_EVENT_ID.json" \
    "$(journal_scan "$JOURNAL_DIR" names | sort | paste -sd' ' -)"
else
  check restore-a.journal_drained_into_restored_db 0 "$(journal_pending)"
fi
check restore-a.held_entry_rows "1" "$(psql_q "select count(*) from usage_events where event_id = '$HELD_EVENT_ID'")"
check restore-a.held_dispatch_rows_observed "1" \
  "$(psql_q "select count(*) from provider_dispatches where dispatch_id = '$HELD_DISPATCH_ID' and request_id = '$HELD_EVENT_ID' and outcome = 'OBSERVED'")"
psql_q "select event_id from usage_events order by 1" >"$EVIDENCE_DIR/restore-a-event-ids.txt"
comm -23 "$EVIDENCE_DIR/source-event-ids.txt" "$EVIDENCE_DIR/restore-a-event-ids.txt" >"$EVIDENCE_DIR/restore-a-lost-event-ids.txt"
check restore-a.lost_rows_are_exactly_the_acknowledged_window \
  "$(sha256sum <"$EVIDENCE_DIR/window-acknowledged-event-ids.txt" | cut -d' ' -f1)" \
  "$(sha256sum <"$EVIDENCE_DIR/restore-a-lost-event-ids.txt" | cut -d' ' -f1)"
redis_counters restore-a-redis-counters.tsv
record restore-a.lost_window_cost_micros "$WINDOW_LOST_MICROS"
RESTORE_A_LEDGER_MICROS="$(ledger_micros)"
record restore-a.ledger_micros_for_org_a_keys "$RESTORE_A_LEDGER_MICROS"
# Redis kept, ledger restored from the backup: the organisation counter still holds the lost window's spend, so it leads
# the ledger for the organisation's keys by exactly that window (held entry and restore traffic are in both).
cost_counters restore-a-redis-counters.tsv \
  | awk -F '\t' -v tag="{$ORG_A_TAG}:limitrule:" 'index($1, tag) == 1 && index($1, ":credential=") == 0 { print $2 }' \
  >"$EVIDENCE_DIR/restore-a-org-a-counter.txt"
ORG_A_CAP_KEY="$(cost_counters restore-a-redis-counters.tsv \
  | awk -F '\t' -v tag="{$ORG_A_TAG}:limitrule:" 'index($1, tag) == 1 && index($1, ":credential=") == 0 { print $1 }' | head -1)"
check restore-a.recovery.org_a_counters_found 1 "$(sed '/^$/d' "$EVIDENCE_DIR/restore-a-org-a-counter.txt" | wc -l | tr -d ' ')"
HELD_ON_ORG_CAP="$(held_counter_micros "$ORG_A_CAP_KEY")"
record restore-a.recovery.held_request_on_org_cap_micros "$HELD_ON_ORG_CAP"
check restore-a.recovery.held_request_state_established yes "$([[ "$HELD_ON_ORG_CAP" =~ ^[0-9]+$ ]] && echo yes || echo no)"
# the ledger holds the held request's ACTUAL cost (delivered from the journal); the counter holds what it left there
if [[ "$HELD_ON_ORG_CAP" =~ ^[0-9]+$ ]]; then
  check restore-a.recovery.org_counter_leads_restored_ledger_by_lost_window_micros \
    "$((WINDOW_LOST_MICROS + HELD_ON_ORG_CAP - HELD_COST_MICROS))" \
    "$(( $(head -1 "$EVIDENCE_DIR/restore-a-org-a-counter.txt") - RESTORE_A_LEDGER_MICROS ))"
fi
diag restore-a-end
fi
record restore-a.rto_seconds "$(elapsed "$RESTORE_A_STARTED_AT" "$FIRST_COMPLETION_AT")"
record restore-a.postgres_ready_seconds "$(elapsed "$RESTORE_A_STARTED_AT" "$RESTORE_PG_READY_AT")"
record restore-a.pg_restore_seconds "$(elapsed "$RESTORE_PG_READY_AT" "$RESTORE_DONE_AT")"
record restore-a.gateway_boot_seconds "$(elapsed "$RESTORE_DONE_AT" "$GATEWAY_READY_AT")"
record restore-a.rpo_seconds_backup_to_failure "$(elapsed "$BACKUP_DONE_AT" "$FAILURE_AT")"

# ---- 4B. Restore with Redis lost ----------------------------------------------------------------
if [ "$ACCEPTANCE" = true ]; then
  acc_failure2_capture   # the second failure of the lineage: a crash, its truth fixed, then the counter store is lost
else
  compose stop --timeout 30 gateway >"$EVIDENCE_DIR/restore-b-gateway-stop.log" 2>&1
fi
RESTORE_B_STARTED_AT="$(now)"
REDIS_VOLUME=redis_fresh
COUNTER_VOLUME=counter_fresh
compose up --detach --no-deps --force-recreate "$COUNTER_SERVICE" >"$EVIDENCE_DIR/restore-b-redis-up.log" 2>&1
for _ in $(seq 1 60); do compose exec -T "$COUNTER_SERVICE" redis-cli ping 2>/dev/null | grep -q PONG && break; sleep 0.5; done
restore_into postgres_restored_b restore-b
verify_restored restore-b fenced
if [ "$ACCEPTANCE" = true ]; then
  acc_after_restore restore-b
  acc_summary
else
psql_q "select event_id from usage_events order by 1" >"$EVIDENCE_DIR/restore-b-event-ids.txt"
comm -23 "$EVIDENCE_DIR/source-event-ids.txt" "$EVIDENCE_DIR/restore-b-event-ids.txt" >"$EVIDENCE_DIR/restore-b-lost-event-ids.txt"
check restore-b.lost_rows_are_exactly_the_acknowledged_window \
  "$(sha256sum <"$EVIDENCE_DIR/window-acknowledged-event-ids.txt" | cut -d' ' -f1)" \
  "$(sha256sum <"$EVIDENCE_DIR/restore-b-lost-event-ids.txt" | cut -d' ' -f1)"
for _ in $(seq 1 120); do test "$(journal_pending)" = 0 && break; sleep 0.25; done
if [ "${RESTORE_V1:-false}" = true ]; then
  # v1: the restored database predates the held request's PREPARE rows, so its settled record is the only evidence of
  # those counters and is held, never acknowledged (EVIDENCE_HELD, slice S3 review) - while its usage and dispatch rows
  # are delivered (checked below). Exactly that one record may remain.
  check restore-b.journal_holds_only_the_held_record "$HELD_EVENT_ID.json" \
    "$(journal_scan "$JOURNAL_DIR" names | sort | paste -sd' ' -)"
else
  check restore-b.journal_drained_into_restored_db 0 "$(journal_pending)"
fi
check restore-b.held_entry_rows 1 "$(psql_q "select count(*) from usage_events where event_id = '$HELD_EVENT_ID'")"
check restore-b.held_dispatch_rows_observed 1 \
  "$(psql_q "select count(*) from provider_dispatches where dispatch_id = '$HELD_DISPATCH_ID' and request_id = '$HELD_EVENT_ID' and outcome = 'OBSERVED'")"
redis_counters restore-b-redis-counters.tsv
# Recovery loss, per cost counter: spend the counter held at the failure point beyond the backup-time balance that was
# attested. On organisation A's cap and the active key's cap it must be exactly the post-backup spend the ledger and the
# journal record (the acknowledged window plus the held request); on every other counter, zero.
unrecovered_total=0
unrecovered_counters=0
while IFS=$'\t' read -r key snapshot_micros; do
  failure_micros="$(awk -F '\t' -v k="$key" '$1 == k && $2 == "string" { print $4 }' "$EVIDENCE_DIR/failure-redis-counters.tsv")"
  # Corrections owed at backup belong to requests before it; applied in the window, they are not post-backup spend.
  owed_micros="$(awk -F '\t' -v k="$key" '$2 == k { s += $3 } END { print s + 0 }' "$EVIDENCE_DIR/backup-owed.tsv")"
  [ "$owed_micros" = 0 ] || record "restore-b.recovery.owed_at_backup_micros.$(counter_label "$key")" "$owed_micros"
  lost=$(( ${failure_micros:-0} - snapshot_micros - owed_micros ))
  expected=0
  if [ "${key#"{$ORG_A_TAG}:"}" != "$key" ]; then
    if [ "${key#*:credential=}" = "$key" ] || [ "${key#*:credential=$ACTIVE_KEY_ID:}" != "$key" ]; then
      held_here="$(held_counter_micros "$key")"
      label="$(counter_label "$key")"
      check "restore-b.recovery.held_request_state_established.$label" yes "$([[ "$held_here" =~ ^[0-9]+$ ]] && echo yes || echo no)"
      if [[ "$held_here" =~ ^[0-9]+$ ]]; then
        # review 42: kept apart - a counter that matches its expectation is not recovered spend
        record "restore-b.recovery.accounting.$label" "acknowledged=$WINDOW_LOST_MICROS held_reservation_on_counter=$held_here held_actual=$HELD_COST_MICROS post_backup_actual=$((WINDOW_LOST_MICROS + HELD_COST_MICROS)) deferred_adjustment_not_applied=$((HELD_COST_MICROS - held_here))"
        expected=$((WINDOW_LOST_MICROS + held_here))
      else
        expected="unknown:$held_here"
      fi
    fi
  fi
  check "restore-b.recovery.unrecovered_spend_micros.$(counter_label "$key")" "$expected" "$lost"
  unrecovered_total=$((unrecovered_total + lost))
  if [ "$lost" != 0 ]; then unrecovered_counters=$((unrecovered_counters + 1)); fi
done <"$EVIDENCE_DIR/snapshot-cost-counters.tsv"
record restore-b.recovery.unrecovered_spend_micros_total "$unrecovered_total"
diag restore-b-end
if [ -s "$EVIDENCE_DIR/backup-owed.tsv" ]; then
  # The restored database holds the backup's OWED rows again; on a lost counter store the applier cannot apply them and
  # PRESERVES them (manual attestation does not include old owed operations - operating notes, step 6). They must be
  # exactly the rows owed at backup, each for a reason the loss explains.
  for _ in $(seq 1 60); do
    [ "$(psql_q "select count(*) from counter_reservation where apply_state = 'OWED'")" = 0 ] && break; sleep 1
  done
  check restore-b.recovery.preserved_are_exactly_the_backup_owed \
    "$(cut -f1 "$EVIDENCE_DIR/backup-owed.tsv" | sort | sha256sum | cut -d' ' -f1)" \
    "$(psql_q "select counter_reservation_id from counter_reservation where apply_state = 'PRESERVED' order by 1" | sort | sha256sum | cut -d' ' -f1)"
  check restore-b.recovery.preserved_reasons_explained 0 \
    "$(psql_q "select count(*) from counter_reservation where apply_state = 'PRESERVED'
               and coalesce(apply_status, '') not in ('epoch_missing', 'run_id_mismatch', 'preserved_no_inclusion')")"
fi
if [ "${SAFE_REFUSAL_FAILURES:-1}" = 0 ]; then
  record acceptance.safe_refusal "passed: every budgeted key refused 503 budget_recovering, no provider call"
else
  record acceptance.safe_refusal "FAILED: ${SAFE_REFUSAL_FAILURES:-unknown} refusal checks failed"
fi
if [ "${REOPEN_FAILURES:-1}" = 0 ]; then
  record acceptance.manual_reopening "passed: attested balances equal the backup snapshot and are enforced"
else
  record acceptance.manual_reopening "FAILED: ${REOPEN_FAILURES:-unknown} reopening checks failed"
fi
if [ "$unrecovered_total" = 0 ]; then
  record acceptance.complete_spend_recovery "established: no spend outside the attested balances"
else
  record acceptance.complete_spend_recovery "not established: $unrecovered_total micros of counter increase on $unrecovered_counters counters after the backup are not in the attested balances; actual post-backup usage per scoped counter is acknowledged $WINDOW_LOST_MICROS + held $HELD_COST_MICROS, and any deferred adjustment of the held request is preserved in its journal record, not applied (see restore-b.recovery.accounting.*)"
fi
fi
record restore-b.rto_seconds "$(elapsed "$RESTORE_B_STARTED_AT" "$FIRST_COMPLETION_AT")"
record restore-b.pg_restore_seconds "$(elapsed "$RESTORE_PG_READY_AT" "$RESTORE_DONE_AT")"
record restore-b.gateway_boot_seconds "$(elapsed "$RESTORE_DONE_AT" "$GATEWAY_READY_AT")"

jq -n --arg marker "$MARKER" --arg commit "$(cat "$EVIDENCE_DIR/source-commit.txt" 2>/dev/null)" \
  --argjson failures "$failures" --rawfile verdicts "$EVIDENCE_DIR/verdicts.tsv" \
  '{run:$marker, source_commit:$commit, failed_checks:$failures,
    verdicts:($verdicts | split("\n") | map(select(length > 0) | split("\t")))}' >"$EVIDENCE_DIR/summary.json"
completed=1
echo "backup/restore assertions finished: $failures failed checks; verifying cleanup"
test "$failures" = 0
