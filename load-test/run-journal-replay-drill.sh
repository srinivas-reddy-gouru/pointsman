#!/usr/bin/env bash
# LIVE DEFERRED-SETTLEMENT RECOVERY, JUDGED BY THE RECONCILER.
#
# run-journal-recovery.sh proves the journal's boundary one request at a time with ad-hoc queries. Captures from real
# runs almost always found the journals drained, so the reconciler's deferred-settlement categories were proven only by
# unit fixtures. This drill makes retained journal work on purpose, in bulk, and judges every stage with the shipped
# reconciler over captured evidence:
#
#   1 BASELINE   N_BASE requests settle normally.
#   2 DEFER      N_DEFER concurrent requests reach a slow provider; once the provider has received every one, PostgreSQL
#                is stopped, so every settlement (request row and serving dispatch) can only be journaled.
#   3 FAILURE POINT  the gateway is FROZEN (docker pause: no delivery, no replay), PostgreSQL is started, and the
#                database and the journal are captured together while nothing writes. The reconciler must explain every
#                served request as deferred - none missing, none duplicated.
#   4 RESTART    the replica is killed (SIGKILL) and restarted on its OWN journal volume; boot replay delivers.
#   5 LEFTOVER   copies of already-replayed records are put back beside their committed rows with the gateway frozen and
#                captured (the reconciler must call them already committed, not deferred and not duplicates), then the
#                gateway resumes and replays them: no duplicate row, files removed.
#   6 FINAL      every client request has exactly one row; every record captured at the failure point has a committed row
#                with the same identity, usage and cost; ledger cost == requests x the stub's price.
#
# Exit 0 only when every stage's check held. Evidence is retained per stage. The stack is a disposable compose project on
# loopback ports; it is torn down at the end, after capture.
set -Eeuo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
HERE="$ROOT/load-test"
PROJECT="${DRILL_PROJECT:-pointsman-journal-replay}"
GATEWAY_PORT="${DRILL_GATEWAY_PORT:-28084}"; POSTGRES_PORT="${DRILL_POSTGRES_PORT:-25437}"
REDIS_PORT="${DRILL_REDIS_PORT:-26383}"; WIREMOCK_PORT="${DRILL_WIREMOCK_PORT:-28091}"
N_BASE="${DRILL_BASE_REQUESTS:-20}"; N_DEFER="${DRILL_DEFERRED_REQUESTS:-20}"; N_LEFTOVER="${DRILL_LEFTOVER_RECORDS:-5}"
PROVIDER_DELAY_MS="${DRILL_PROVIDER_DELAY_MS:-20000}"
CALL_COST="0.000035"
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
ADMIN_USER=drilladmin; ADMIN_PASSWORD=drillpass123; AUTH_PEPPER=journal-replay-drill-pepper-not-a-secret
MARKER="replay-drill-$(date -u +%Y%m%dT%H%M%SZ)-$$"
RUN_ID="jrd$(date -u +%s)"

for command in docker curl jq sha256sum python3; do
  command -v "$command" >/dev/null || { echo "missing required command: $command" >&2; exit 2; }
done
mkdir -p "$EVIDENCE"; chmod 700 "$EVIDENCE"
STATUS="$EVIDENCE/status"; : > "$STATUS"
stamp() { date -u +%FT%TZ; }
step() { echo "$1 $(stamp)" | tee -a "$STATUS"; }
fail() { echo "TERMINAL FAIL $1 $(stamp)" | tee -a "$STATUS"; exit 1; }

compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" JOURNAL_REDIS_PORT="$REDIS_PORT" \
  JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" JOURNAL_WIREMOCK_DIR="$HERE/wiremock" \
  POINTSMAN_AUTH_PEPPER="$AUTH_PEPPER" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" "$@"
}
finished=0
cleanup() {
  compose unpause gateway >/dev/null 2>&1 || true
  compose logs --no-color gateway postgres > "$EVIDENCE/compose-logs-at-exit.txt" 2>&1 || true
  compose down --volumes --remove-orphans > "$EVIDENCE/cleanup.log" 2>&1 || true
  echo "cleanup: remaining containers $(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT" | wc -l)" >> "$EVIDENCE/facts.txt"
  [ "$finished" = 1 ] || grep -q '^TERMINAL ' "$STATUS" || echo "TERMINAL ERROR driver stopped before a verdict $(stamp)" >> "$STATUS"
}
trap cleanup EXIT

psql_db() { compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 "$@"; }
wait_ready() {
  for _ in $(seq 1 150); do
    curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && return 0
    sleep 2
  done
  return 1
}
wait_pg() { for _ in $(seq 1 60); do psql_db -c 'select 1' >/dev/null 2>&1 && return 0; sleep 1; done; return 1; }
post_admin() {
  curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' --data "$2" "http://127.0.0.1:$GATEWAY_PORT$1"
}
provider_count() {
  curl -fsS -H 'Content-Type: application/json' --data '{"method":"POST","urlPath":"/v1/chat/completions"}' \
    "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -er '.count'
}
journal_records() { find "$JOURNAL" -maxdepth 1 -type f \( -name '*.json' -o -name '*.intent' \) | wc -l | tr -d ' '; }

# One client request with its own X-Request-ID; the outcome row is the FaultScenario client-outcome format.
fire() {   # fire <phase> <n> <content>
  local id="lts-$RUN_ID-$1-A-$2" dir="$EVIDENCE/clients" started status code echoed
  started=$(date +%s%3N)
  status=$(curl -sS --max-time 60 -o "$dir/$id.body" -D "$dir/$id.headers" -w '%{http_code}' \
    -H "Authorization: Bearer $API_KEY" -H 'Content-Type: application/json' -H 'X-Cache-Control: no-cache' \
    -H "X-Request-ID: $id" \
    --data "$(jq -nc --arg c "$3" '{model:"gpt-load",temperature:0,messages:[{role:"user",content:$c}]}')" \
    "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" 2>/dev/null) || status=-1
  [ -z "$status" ] || [ "$status" = 000 ] && status=-1
  code=$(jq -r '.error.code // "(none)"' "$dir/$id.body" 2>/dev/null || echo "(unparsed)")
  echoed=$(grep -i '^x-request-id:' "$dir/$id.headers" 2>/dev/null | tr -d '\r' | awk '{print $2}')
  echo "$id,$1,DRILL,A,$started,$(( $(date +%s%3N) - started )),$status,${code:-"(none)"},$([ "$echoed" = "$id" ] && echo yes || echo no)" \
    > "$dir/$id.outcome"
}
write_client_outcomes() {   # write_client_outcomes <stage dir>
  { echo "client_request_id,phase,class,replica,started_at_ms,latency_ms,http_status,error_code,id_echoed"
    cat "$EVIDENCE"/clients/*.outcome; } > "$1/client-outcomes.csv"
}

# The database and journal captured while nothing can write: the gateway is frozen (or stopped) by the caller.
capture_quiescent() {   # capture_quiescent <stage dir> <why nothing writes>
  local d="$1/capture" failed=""
  mkdir -p "$d"
  { echo "capture began $(stamp)"; echo "  snapshot: quiescent - $2; database and journal read with no writer"; } > "$d/manifest.txt"
  for t in usage_events provider_dispatches budget_trust budget_counter_init; do
    psql_db -c "copy (select * from $t) to stdout with (format csv, header true)" > "$d/$t.csv" 2>> "$d/psql.err" \
      || failed="$failed $t-export;"
    head -1 "$d/$t.csv" | grep -Eq '^[a-z_][a-z0-9_]*(,[a-z_][a-z0-9_]*)*$' || failed="$failed $t-header;"
    echo "  $t: $(( $(wc -l < "$d/$t.csv") - 1 )) rows" >> "$d/manifest.txt"
  done
  compose exec -T postgres pg_dump -U postgres -d pointsman -Fc > "$d/pointsman.dump" 2> "$d/pg_dump.err" || failed="$failed pg_dump;"
  [ "$(head -c 5 "$d/pointsman.dump")" = PGDMP ] && (cd "$d" && sha256sum pointsman.dump > pointsman.dump.sha256) || failed="$failed dump;"
  mkdir -p "$d/journal-8080"
  cp -a "$JOURNAL"/. "$d/journal-8080/" 2>> "$d/journal-copy.err" || failed="$failed journal-copy;"
  echo "journal-8080: $(ls -A "$d/journal-8080" | wc -l) entries" > "$d/journal-8080.manifest"
  echo "  (one replica in this drill: journal-8081 does not exist, and the report says so)" >> "$d/manifest.txt"
  echo "capture ended $(stamp)" >> "$d/manifest.txt"
  if [ -n "$failed" ]; then echo "capture status: INCOMPLETE:$failed" >> "$d/manifest.txt"; return 1; fi
  echo "capture status: COMPLETE" >> "$d/manifest.txt"
}
reconcile_stage() {   # reconcile_stage <stage dir> -> sets RECON_RC
  cp "$EVIDENCE/facts.txt" "$1/facts.txt"
  RECON_RC=0
  RECONCILE_REQUIRE_RECEIPTS=0 RECONCILE_REQUIRE_CAPTURE=1 FIXTURE_JOURNAL_ENTRIES=0 RECONCILE_SINCE="" \
    "$HERE/reconcile.sh" "$1" > "$1/reconcile.log" 2>&1 || RECON_RC=$?
}
count_of() { awk -v c="$2" '$1==c && $2 ~ /^[0-9]+$/ {print $2; exit}' "$1/reconciliation.txt"; }

# ---------------------------------------------------------------------------------------------------------- setup
step SETUP
{ echo "started=$(stamp)"
  echo "source=$(cat "$ROOT/source-commit.txt" 2>/dev/null || git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
  echo "drill: base=$N_BASE deferred=$N_DEFER leftover=$N_LEFTOVER provider_delay=${PROVIDER_DELAY_MS}ms; journal max-entries 100 (compose)"
} > "$EVIDENCE/facts.txt"
compose down --volumes --remove-orphans > "$EVIDENCE/precleanup.log" 2>&1 || true
compose up --detach --build gateway wiremock > "$EVIDENCE/compose-up.log" 2>&1 || fail "stack did not start"
wait_ready || fail "gateway never ready"
GATEWAY_ID="$(compose ps -q gateway)"
JOURNAL="$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/data/usage"}}{{.Source}}{{end}}{{end}}' "$GATEWAY_ID")"
[ -n "$JOURNAL" ] || fail "usage journal not mounted"
echo "gateway image $(docker inspect -f '{{.Image}}' "$GATEWAY_ID"); journal $JOURNAL" >> "$EVIDENCE/facts.txt"
org_id="$(post_admin /admin/organizations "$(jq -nc --arg n "replay-drill-$MARKER" '{name:$n,max_budget:10000}')" | jq -er .id)"
key="$(post_admin "/admin/organizations/$org_id/keys" '{"label":"replay-drill","kind":"service","budget_usd":5000,"rate_limit_rpm":1000000,"rate_limit_tpm":1000000000}')"
API_KEY="$(jq -er .key <<<"$key")"; KEY_ID="$(jq -er .id <<<"$key")"
post_admin /admin/registry/models '{"provider_name":"openai","model_id":"gpt-load","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{},"enabled":true}' > "$EVIDENCE/registry-model.json"
curl -fsS -H 'Content-Type: application/json' "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings" --data "$(jq -nc --arg m "$MARKER" --argjson d "$PROVIDER_DELAY_MS" '
  {priority:1, request:{method:"POST",urlPath:"/v1/chat/completions",bodyPatterns:[{contains:$m}]},
   response:{status:200,headers:{"Content-Type":"application/json"},fixedDelayMilliseconds:$d,
     jsonBody:{id:"chatcmpl-replay-drill",object:"chat.completion",created:1700000000,model:"gpt-load",
       choices:[{index:0,message:{role:"assistant",content:"settled across an outage"},finish_reason:"stop"}],
       usage:{prompt_tokens:25,completion_tokens:50,total_tokens:75}}}}')" > "$EVIDENCE/mapping.json"
mkdir -p "$EVIDENCE/clients"
echo "key $KEY_ID" >> "$EVIDENCE/facts.txt"

# ------------------------------------------------------------------------------------------------------- 1 baseline
# A brand-new tenant's budget epoch is activated by its first requests; concurrent first requests race that activation
# and are refused 503 budget_recovering until it completes (documented; the first attempt of this drill saw 19 of 20
# refused). One request, retried until served, activates it before the concurrent baseline. Every attempt is retained.
step WARM
for n in $(seq 1 20); do
  fire WARM "$n" "warm $n"
  [ "$(cut -d, -f7 "$EVIDENCE/clients/lts-$RUN_ID-WARM-A-$n.outcome")" = 200 ] && break
  sleep 1
done
grep -q ',200,' "$EVIDENCE"/clients/*WARM*.outcome || fail "the tenant's budget never activated"
echo "warm-up: $(ls "$EVIDENCE"/clients/*WARM*.outcome | wc -l) attempt(s) to activate the tenant's budget" >> "$EVIDENCE/facts.txt"
step BASELINE
for n in $(seq 1 "$N_BASE"); do fire BASE "$n" "baseline $n" & done; wait
base_ok=$(cat "$EVIDENCE"/clients/*BASE*.outcome | awk -F, '$7==200' | wc -l)
[ "$base_ok" = "$N_BASE" ] || fail "baseline: $base_ok of $N_BASE answered 200"
for _ in $(seq 1 80); do [ "$(journal_records)" = 0 ] && break; sleep 0.25; done
[ "$(journal_records)" = 0 ] || fail "baseline did not drain from the journal"

# ---------------------------------------------------------------------------------------------------------- 2 defer
step DEFER
before=$(provider_count)
for n in $(seq 1 "$N_DEFER"); do fire DEFER "$n" "$MARKER deferred $n" & done
# The trigger is gateway-side: every send journals its dispatch intent BEFORE it leaves. The fixture's received count is
# not usable - this synchronous WireMock logs a request only when one of its ~20 threads picks it up, so earlier runs saw
# the count complete only after responses had started returning.
dispatch_intents() { find "$JOURNAL" -maxdepth 1 -type f -name '*.dispatch.intent' | wc -l | tr -d ' '; }
for _ in $(seq 1 150); do [ "$(dispatch_intents)" -ge "$N_DEFER" ] && break; sleep 0.1; done
sent=$(dispatch_intents)
[ "$sent" -ge "$N_DEFER" ] || fail "defer: only $sent of $N_DEFER sends journaled their dispatch intent"
compose stop --timeout 0 postgres > "$EVIDENCE/postgres-stop.log" 2>&1
received=$(( $(provider_count) - before ))
answered_before=$(find "$EVIDENCE/clients" -maxdepth 1 -name '*-DEFER-*.outcome' | wc -l | tr -d ' ')   # not ls: with pipefail an empty glob fails the run
echo "postgres stopped with $sent dispatch intents journaled, $received sends logged by the provider so far, and $answered_before deferred requests already answered $(stamp)" >> "$EVIDENCE/facts.txt"
# THE PREMISE. The first run of this drill polled the provider for longer than its delay, so 51 of 60 responses settled
# into a live database before the outage and only 9 were deferred. Every deferred request must still be in flight here.
[ "$answered_before" = 0 ] || fail "premise not established: $answered_before deferred requests were answered before the outage"
wait
defer_ok=$(cat "$EVIDENCE"/clients/*DEFER*.outcome | awk -F, '$7==200' | wc -l)
echo "deferred requests answered 200 during the outage: $defer_ok of $N_DEFER" >> "$EVIDENCE/facts.txt"
[ "$defer_ok" = "$N_DEFER" ] || fail "defer: $defer_ok of $N_DEFER clients were served during the database outage"
for _ in $(seq 1 40); do [ "$(journal_records)" -ge $(( 2 * N_DEFER )) ] && break; sleep 0.25; done

# --------------------------------------------------------------------------------------------------- 3 failure point
step FAILURE_POINT
compose pause gateway > "$EVIDENCE/pause.log" 2>&1 || fail "could not freeze the gateway"
compose start postgres > "$EVIDENCE/postgres-start.log" 2>&1; wait_pg || fail "postgres did not come back"
S3="$EVIDENCE/3-failure-point"; mkdir -p "$S3"
cp -a "$JOURNAL" "$S3/journal-snapshot-for-comparison"
capture_quiescent "$S3" "gateway frozen by docker pause, postgres restarted with no client" || fail "failure-point capture incomplete"
write_client_outcomes "$S3"; reconcile_stage "$S3"
deferred=$(count_of "$S3" client_settlement_deferred); pending=$(ls "$S3/capture/journal-8080" | grep -Ec '\.(json|intent)$')
echo "failure point: reconcile rc=$RECON_RC $(grep -m1 '^VERDICT' "$S3/reconciliation.txt"); client_settlement_deferred=$deferred; journal records=$pending" | tee -a "$EVIDENCE/facts.txt"
[ "$RECON_RC" = 0 ] || fail "failure point did not reconcile (rc=$RECON_RC)"
[ "$deferred" = "$N_DEFER" ] || fail "failure point: $deferred deferred client settlements, expected $N_DEFER"

# ------------------------------------------------------------------------------------------------- 4 restart replica
step RESTART
LEFT="$EVIDENCE/leftover-copies"; mkdir -p "$LEFT"
for f in $(ls "$JOURNAL" | grep -E '^[0-9a-f-]{36}\.json$' | head -n "$N_LEFTOVER"); do
  base="${f%.json}"; cp -a "$JOURNAL/$f" "$LEFT/"; cp -a "$JOURNAL/$base".*.dispatch.json "$LEFT/" 2>/dev/null || true
done
[ "$(ls "$LEFT" | grep -Ec '^[0-9a-f-]{36}\.json$')" = "$N_LEFTOVER" ] || fail "could not set aside $N_LEFTOVER records"
compose unpause gateway > /dev/null 2>&1
compose kill -s KILL gateway > "$EVIDENCE/gateway-kill.log" 2>&1
compose up --detach gateway > "$EVIDENCE/gateway-restart.log" 2>&1
wait_ready || fail "gateway did not restart"
[ "$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/data/usage"}}{{.Source}}{{end}}{{end}}' "$(compose ps -q gateway)")" = "$JOURNAL" ] \
  || fail "restarted replica is not on its own journal"
for _ in $(seq 1 240); do [ "$(journal_records)" = 0 ] && break; sleep 0.25; done
echo "after restart: journal records $(journal_records) $(stamp)" >> "$EVIDENCE/facts.txt"
[ "$(journal_records)" = 0 ] || fail "journal did not drain after the replica restarted"

# ------------------------------------------------------------------------------------------ 5 leftover beside commit
step LEFTOVER
compose pause gateway > /dev/null 2>&1 || fail "could not freeze the gateway for the leftover check"
# Files one by one, keeping THEIR owner and mode. `cp -a dir/. journal/` also stamps the source directory's owner and mode
# onto the journal directory; an earlier run of this drill left it root-owned, so the gateway (uid 999) could read the
# records but never delete them, and replay failed silently forever (found with a diagnostic build logging the failure).
journal_dir_before="$(stat -c '%u:%g %a' "$JOURNAL")"
cp -p "$LEFT"/*.json "$JOURNAL"/
journal_dir_after="$(stat -c '%u:%g %a' "$JOURNAL")"
echo "journal directory owner/mode before copy-back $journal_dir_before, after $journal_dir_after" >> "$EVIDENCE/facts.txt"
[ "$journal_dir_before" = "$journal_dir_after" ] || fail "copying the leftovers changed the journal directory's owner or mode"
S5="$EVIDENCE/5-leftover-beside-commit"; mkdir -p "$S5"
capture_quiescent "$S5" "gateway frozen by docker pause; replayed records copied back beside their committed rows" || fail "leftover capture incomplete"
write_client_outcomes "$S5"; reconcile_stage "$S5"
committed=$(count_of "$S5" journal_record_already_committed); deferred5=$(count_of "$S5" client_settlement_deferred)
dups5=$(count_of "$S5" duplicate_ledger_row_for_one_client_request)
echo "leftover: reconcile rc=$RECON_RC $(grep -m1 '^VERDICT' "$S5/reconciliation.txt"); already_committed=$committed deferred=$deferred5 duplicates=$dups5" | tee -a "$EVIDENCE/facts.txt"
[ "$RECON_RC" = 0 ] || fail "leftover state did not reconcile (rc=$RECON_RC)"
[ "${committed:-0}" -ge "$N_LEFTOVER" ] && [ "${deferred5:-0}" = 0 ] || fail "leftover records were not recognised as already committed"
journal_metrics() {   # journal_metrics <label>
  { echo "== $1 $(stamp)"
    curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/prometheus" 2>&1 | grep -E '^gateway_usage_journal' || echo "(prometheus unreadable)"
    ls -ln "$JOURNAL"; } >> "$S5/journal-metrics.txt"
}
ls -ln "$LEFT" > "$S5/leftover-copies-ownership.txt"
compose unpause gateway > /dev/null 2>&1
journal_metrics "resumed, leftovers in place"
for _ in $(seq 1 240); do [ "$(journal_records)" = 0 ] && break; sleep 0.25; done
journal_metrics "after up to 60 s of runtime replay"
runtime_left=$(journal_records)
echo "after runtime replay (60 s): journal records $runtime_left $(stamp)" >> "$EVIDENCE/facts.txt"
if [ "$runtime_left" != 0 ]; then
  compose logs --no-color --since 3m gateway > "$S5/gateway-log-runtime-replay.txt" 2>&1 || true
  # FINDING, recorded rather than waved through: the running replay did not clear records beside committed rows. The crash
  # window that produces them is resolved at boot, so the boot path is exercised next and must clear them without a duplicate.
  echo "FINDING: runtime replay left $runtime_left records beside committed rows for 60 s; see 5-leftover-beside-commit/journal-metrics.txt" >> "$EVIDENCE/facts.txt"
  compose kill -s KILL gateway > /dev/null 2>&1; compose up --detach gateway > "$S5/gateway-restart.log" 2>&1
  wait_ready || fail "gateway did not restart for the boot-replay leftover check"
  for _ in $(seq 1 240); do [ "$(journal_records)" = 0 ] && break; sleep 0.25; done
  journal_metrics "after boot replay"
  echo "after boot replay: journal records $(journal_records) $(stamp)" >> "$EVIDENCE/facts.txt"
fi
[ "$(journal_records)" = 0 ] || fail "leftover records were removed neither by runtime nor by boot replay"

# -------------------------------------------------------------------------------------------------------- 6 final
step FINAL
compose stop --timeout 30 gateway > "$EVIDENCE/gateway-final-stop.log" 2>&1
S6="$EVIDENCE/6-final"; mkdir -p "$S6"
capture_quiescent "$S6" "gateway stopped cleanly after replay" || fail "final capture incomplete"
write_client_outcomes "$S6"; reconcile_stage "$S6"
python3 - "$S3/journal-snapshot-for-comparison" "$S6/capture/usage_events.csv" "$S6/capture/provider_dispatches.csv" \
  "$S6/client-outcomes.csv" "$CALL_COST" > "$S6/replay-comparison.txt" <<'PY' || fail "replay comparison failed: $(tail -3 "$S6/replay-comparison.txt")"
import csv, json, os, sys
from decimal import Decimal
journal, ledger_csv, dispatch_csv, clients_csv, price = sys.argv[1:6]
ledger = list(csv.DictReader(open(ledger_csv))); dispatches = {d["dispatch_id"]: d for d in csv.DictReader(open(dispatch_csv))}
by_event = {r["event_id"]: r for r in ledger}
problems = []
records = [f for f in os.listdir(journal) if f.endswith(".json") and not f.endswith(".dispatch.json")]
for f in records:
    rec = json.load(open(os.path.join(journal, f)))
    row = by_event.get(rec["eventId"])
    if row is None: problems.append(f"journal record {f} has no committed row: DISCARDED"); continue
    for field, col in (("attemptId", "attempt_id"), ("clientRequestId", "client_request_id"), ("usageProvenance", "usage_provenance"), ("totalTokens", "total_tokens")):
        if str(rec.get(field)) != row[col]: problems.append(f"{f}: {field} journal={rec.get(field)} committed={row[col]}")
    if Decimal(str(rec["costUsd"])) != Decimal(row["cost_usd"]): problems.append(f"{f}: cost journal={rec['costUsd']} committed={row['cost_usd']}")
dispatch_records = [f for f in os.listdir(journal) if f.endswith(".dispatch.json")]
for f in dispatch_records:
    rec = json.load(open(os.path.join(journal, f))); d = dispatches.get(rec["dispatchId"])
    if d is None: problems.append(f"dispatch record {f} has no committed dispatch row: DISCARDED"); continue
    if d["outcome"] != rec["outcome"] or Decimal(d["cost_usd"] or "0") != Decimal(str(rec.get("costUsd") or 0)):
        problems.append(f"{f}: dispatch journal={rec['outcome']}/{rec.get('costUsd')} committed={d['outcome']}/{d['cost_usd']}")
clients = [c["client_request_id"] for c in csv.DictReader(open(clients_csv))]
per_client = {}
for r in ledger: per_client[r["client_request_id"]] = per_client.get(r["client_request_id"], 0) + 1
for c in clients:
    if per_client.get(c, 0) != 1: problems.append(f"client {c} has {per_client.get(c, 0)} ledger rows")
drill_rows = [r for r in ledger if r["client_request_id"] in set(clients)]
total = sum(Decimal(r["cost_usd"]) for r in drill_rows)
expected = Decimal(price) * len(clients)
print(f"journal request records at the failure point: {len(records)}; dispatch records: {len(dispatch_records)}")
print(f"client requests {len(clients)}; ledger rows for them {len(drill_rows)}; ledger cost {total} expected {expected}")
print(f"dispatch rows committed: {len(dispatches)} (outcomes {sorted(set(d['outcome'] for d in dispatches.values()))})")
if total != expected: problems.append(f"ledger cost {total} != {expected}")
print("problems:", len(problems)); [print("  ", p) for p in problems[:20]]
sys.exit(1 if problems else 0)
PY
dups=$(count_of "$S6" duplicate_ledger_row_for_one_client_request); dupset=$(count_of "$S6" duplicate_settlement)
echo "final: reconcile rc=$RECON_RC $(grep -m1 '^VERDICT' "$S6/reconciliation.txt"); duplicates=$dups duplicate_settlements=$dupset; $(grep -E '^client requests' "$S6/replay-comparison.txt")" | tee -a "$EVIDENCE/facts.txt"
[ "$RECON_RC" = 0 ] || fail "final state did not reconcile (rc=$RECON_RC)"
[ "${dups:-0}" = 0 ] && [ "${dupset:-0}" = 0 ] || fail "duplicate rows after replay"
finished=1
echo "TERMINAL PASS rc=0 deferred settlements replayed by identity with no duplicate and no discard $(stamp)" | tee -a "$STATUS"
