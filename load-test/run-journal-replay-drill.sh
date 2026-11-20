#!/usr/bin/env bash
# LIVE DEFERRED-SETTLEMENT RECOVERY, JUDGED BY THE RECONCILER.
#
# run-journal-recovery.sh proves the journal's boundary one request at a time with ad-hoc queries. Captures from real
# runs almost always found the journals drained, so the reconciler's deferred-settlement categories were proven only by
# unit fixtures. This drill makes retained journal work on purpose, in bulk, and judges every stage with the shipped
# reconciler over captured evidence:
#
#   1 BASELINE   N_BASE requests settle normally.
#   2 DEFER      N_DEFER concurrent requests are sent to a slow provider; once every send has journaled its dispatch
#                intent (the gateway's own durable record that the send left; the provider's request count lags on a
#                synchronous fixture), PostgreSQL is stopped before any response, so every settlement (request row and
#                serving dispatch) can only be journaled.
#   3 FAILURE POINT  the gateway is FROZEN (docker pause: no delivery, no replay), PostgreSQL is started, and the
#                database and the journal are captured together while nothing writes. The reconciler must explain every
#                served request as deferred - none missing, none duplicated.
#   4 RESTART    THE CRASH BOUNDARY, deterministic: PostgreSQL is stopped again while the gateway is still frozen, the
#                gateway is thawed and SIGKILLed, its death is verified, the pending records are counted and the database
#                is checked to still lack them - only then is the replica restarted on its OWN journal volume, and boot
#                replay delivers.
#   5 LEFTOVER   copies of already-replayed records are put back beside their committed rows with the gateway frozen and
#                captured (the reconciler must call them already committed, not deferred and not duplicates), then the
#                gateway resumes and replays them: no duplicate row, files removed.
#   6 FINAL      every client request has exactly one row; every record captured at the failure point has a committed row
#                with the same identity, usage and cost; ledger cost == requests x the stub's price.
#
# Exit 0 only when every stage's check held. Evidence is retained per stage. The stack is a disposable compose project on
# loopback ports, torn down at the end AFTER capture and only when every capture was complete; an incomplete capture
# preserves the stores (TERMINAL ERROR rc=22) for `--retry-capture <stage dir>`. One terminal line, published last,
# after verified cleanup (journal-drill-lib.sh). DRILL_BREAK_CAPTURE=<stage> is a test hook that breaks that stage's export.
set -Eeuo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/journal-records.sh"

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
# A failed check records the drill's verdict and leaves; the EXIT trap publishes it AFTER capture and verified cleanup.
fail() { echo "check failed: $1 $(stamp)" | tee -a "$STATUS"; drill_set_verdict FAIL 1 "$1"; exit 1; }

# DRILL_V1=true (v1 qualification Q02.08/09, 25 September 2026): the v1 release profile's overlay on top - its separate
# counter store (redis-counter: AOF, noeviction, ACL) and every pinned v1 setting - so the crash boundary is judged on
# the profile that ships, not on the shared-Redis stack. Requires DRILL_MANIFEST=true (the overlay turns it on anyway).
V1_OVERLAY=()
COUNTER_SERVICE=redis-stack
if [ "${DRILL_V1:-false}" = true ]; then
  [ "${DRILL_MANIFEST:-false}" = true ] || { echo "DRILL_V1=true requires DRILL_MANIFEST=true" >&2; exit 2; }
  V1_OVERLAY=(-f "$ROOT/docker/docker-compose.v1.yml")
  COUNTER_SERVICE=redis-counter
fi
# DRILL_SUBNET (7 Oct 2026, as run-dependency-outage.sh's OUTAGE_SUBNET): an explicit subnet for the project network on a
# host whose predefined Docker address pools are exhausted by retained projects. Unset = the original behaviour.
SUBNET_OVERLAY=()
if [ -n "${DRILL_SUBNET:-}" ]; then
  SUBNET_FILE="$(mktemp /tmp/journal-drill-subnet.XXXXXX.yml)"
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$DRILL_SUBNET" >"$SUBNET_FILE"
  SUBNET_OVERLAY=(-f "$SUBNET_FILE")
fi
compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" JOURNAL_REDIS_PORT="$REDIS_PORT" \
  JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" JOURNAL_WIREMOCK_DIR="$HERE/wiremock" \
  POINTSMAN_AUTH_PEPPER="$AUTH_PEPPER" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" "${V1_OVERLAY[@]}" "${SUBNET_OVERLAY[@]}" "$@"
}
# shellcheck disable=SC1091
. "$HERE/evidence-capture.sh"
# shellcheck disable=SC1091
. "$HERE/journal-drill-lib.sh"

psql_db() { compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 "$@"; }
# The process exit agrees with the terminal line; a TERM/INT becomes an exit so the trap still publishes and preserves.
trap 'drill_finish; exit "$verdict_rc"' EXIT
trap 'exit 130' INT TERM

wait_ready() {
  for _ in $(seq 1 150); do
    curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && return 0
    sleep 2
  done
  return 1
}
wait_pg() { for _ in $(seq 1 60); do psql_db -c 'select 1' >/dev/null 2>&1 && return 0; sleep 1; done; return 1; }

# --retry-capture <stage dir>: against PRESERVED stores, capture that stage again (the previous capture is moved
# aside) with the gateway QUIESCENT - paused, or not running - and PostgreSQL running. A gateway that is running and
# could not be paused is not quiescent, and a capture of a moving state is not the failure point: refused, exit 22.
# Never tears down; exit 0 = complete, 22 = still incomplete or not quiescent.
gateway_quiescent() {   # prints the gateway's state; returns 0 when nothing in it can write
  local id state paused
  id="$(compose ps -aq gateway 2>/dev/null | head -1)"; [ -n "$id" ] || { echo "no-container"; return 1; }
  state="$(docker inspect --format '{{.State.Status}}' "$id" 2>/dev/null || echo unknown)"
  paused="$(docker inspect --format '{{.State.Paused}}' "$id" 2>/dev/null || echo unknown)"
  echo "$state paused=$paused"
  [ "$paused" = true ] && return 0
  [ "$state" = exited ] || [ "$state" = created ] || [ "$state" = dead ]
}
retry_capture_mode() {   # retry_capture_mode <stage dir>
  local STAGE_DIR="$1" state
  [ "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT" | wc -l | tr -d ' ')" != 0 ] \
    || { echo "retry-capture: no containers for project $PROJECT - the evidence source is gone"; return 22; }
  compose start postgres > /dev/null 2>&1; wait_pg || { echo "retry-capture: postgres did not start"; return 22; }
  compose pause gateway > /dev/null 2>&1 || true   # harmless when already paused or stopped; verified next, never assumed
  if ! state="$(gateway_quiescent)"; then
    echo "retry-capture: the gateway is NOT quiescent ($state) - a capture now would not be the failure point; refused"
    return 22
  fi
  echo "retry-capture: gateway $state; postgres running"
  JOURNAL="$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/data/usage"}}{{.Source}}{{end}}{{end}}' "$(compose ps -aq gateway | head -1)")"
  [ -d "$STAGE_DIR/capture" ] && mv "$STAGE_DIR/capture" "$STAGE_DIR/capture-failed-$(date -u +%Y%m%dT%H%M%SZ)"
  { echo "client_request_id,phase,class,replica,started_at_ms,latency_ms,http_status,error_code,id_echoed"
    cat "$EVIDENCE"/clients/*.outcome; } > "$STAGE_DIR/client-outcomes.csv"   # the client's evidence, retained since the run
  cp "$EVIDENCE/facts.txt" "$STAGE_DIR/facts.txt"
  capture_problem=""
  if drill_capture_quiescent "$STAGE_DIR" "retry against preserved stores, gateway $state"; then
    echo "retry-capture: capture COMPLETE for $STAGE_DIR; reconcile it, then discard the stores deliberately"; return 0
  fi
  echo "retry-capture: STILL INCOMPLETE - $capture_problem"; return 22
}
if [ "${1:-}" = --retry-capture ]; then
  trap - EXIT
  retry_capture_mode "${2:?stage directory}"; exit $?
fi
post_admin() {
  curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' --data "$2" "http://127.0.0.1:$GATEWAY_PORT$1"
}
provider_count() {
  curl -fsS -H 'Content-Type: application/json' --data '{"method":"POST","urlPath":"/v1/chat/completions"}' \
    "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -er '.count'
}
journal_records() { journal_scan "$JOURNAL" count --selector pending; }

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

reconcile_stage() {   # reconcile_stage <stage dir> -> sets RECON_RC
  cp "$EVIDENCE/facts.txt" "$1/facts.txt"
  RECON_RC=0
  RECONCILE_REQUIRE_RECEIPTS=0 RECONCILE_REQUIRE_CAPTURE=1 FIXTURE_JOURNAL_ENTRIES=0 RECONCILE_SINCE="" \
    "$HERE/reconcile.sh" "$1" > "$1/reconcile.log" 2>&1 || RECON_RC=$?
}
count_of() { awk -v c="$2" '$1==c && $2 ~ /^[0-9]+$/ {print $2; exit}' "$1/reconciliation.txt"; }

# SELF-TEST HOOK (gate-selftest.sh): with DRILL_SELFTEST_SCENARIO set, docker/compose/psql are stubs and a short
# scripted scenario runs through THIS process's traps, so the exit code, the terminal line and preservation are the
# wrapper's own, not a helper's variables. Never set in a real run.
if [ -n "${DRILL_SELFTEST_SCENARIO:-}" ]; then
  # shellcheck disable=SC1091
  . "$HERE/journal-drill-selftest-stubs.sh"
  drill_selftest_scenario "$DRILL_SELFTEST_SCENARIO"
  exit 0
fi

# ---------------------------------------------------------------------------------------------------------- setup
step SETUP
{ echo "started=$(stamp)"
  echo "source=$(cat "$ROOT/source-commit.txt" 2>/dev/null || git -C "$ROOT" rev-parse HEAD 2>/dev/null || echo unknown)"
  echo "drill: base=$N_BASE deferred=$N_DEFER leftover=$N_LEFTOVER provider_delay=${PROVIDER_DELAY_MS}ms; journal max-entries 100 (compose)"
  echo "profile: manifest=${DRILL_MANIFEST:-false} v1_overlay=${DRILL_V1:-false} counter_service=$COUNTER_SERVICE"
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
# The v1 profile counts prompts with the tokenizer, which admits only a model row declaring its encoding.
MODEL_CAPABILITIES='{}'; [ "${DRILL_V1:-false}" = true ] && MODEL_CAPABILITIES='{"token_encoding":"cl100k_base"}'
post_admin /admin/registry/models "{\"provider_name\":\"openai\",\"model_id\":\"gpt-load\",\"input_per1k\":0.0002,\"output_per1k\":0.0006,\"context_window\":128000,\"capabilities\":$MODEL_CAPABILITIES,\"enabled\":true}" > "$EVIDENCE/registry-model.json"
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
dispatch_intents() { journal_scan "$JOURNAL" count --selector dispatch-intent; }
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
write_client_outcomes "$S3"
drill_capture_quiescent "$S3" "gateway frozen by docker pause, postgres restarted with no client" || fail "failure-point capture incomplete"
reconcile_stage "$S3"
deferred=$(count_of "$S3" client_settlement_deferred); pending=$(journal_scan "$S3/capture/journal-8080" count)
echo "failure point: reconcile rc=$RECON_RC $(grep -m1 '^VERDICT' "$S3/reconciliation.txt"); client_settlement_deferred=$deferred; journal records=$pending" | tee -a "$EVIDENCE/facts.txt"
[ "$RECON_RC" = 0 ] || fail "failure point did not reconcile (rc=$RECON_RC)"
[ "$deferred" = "$N_DEFER" ] || fail "failure point: $deferred deferred client settlements, expected $N_DEFER"

# ------------------------------------------------------------------------------------------------- 4 restart replica
step RESTART
LEFT="$EVIDENCE/leftover-copies"; mkdir -p "$LEFT"
journal_scan "$JOURNAL" paths --selector request-settled > "$EVIDENCE/leftover-source-paths.txt"
while IFS= read -r f; do
  base="$(basename "${f%.json}")"; cp -a "$f" "$LEFT/"
  journal_scan "$JOURNAL" paths --selector dispatch --name "$base.*.dispatch.json" > "$EVIDENCE/leftover-dispatch-paths.txt"
  while IFS= read -r dispatch; do cp -a "$dispatch" "$LEFT/"; done < "$EVIDENCE/leftover-dispatch-paths.txt"
done < <(head -n "$N_LEFTOVER" "$EVIDENCE/leftover-source-paths.txt")
[ "$(ls "$LEFT" | grep -Ec '^[0-9a-f-]{36}\.json$')" = "$N_LEFTOVER" ] || fail "could not set aside $N_LEFTOVER records"
# THE CRASH BOUNDARY. The old process is frozen with PostgreSQL up (the capture needed it). Thawing it now would let it
# replay before it dies, and the drill would then prove nothing about boot replay. So PostgreSQL is stopped first, the
# process is thawed and killed, its death is verified, and the journal and database are checked to be exactly as the
# failure point left them, before the replacement starts.
compose stop --timeout 0 postgres > "$EVIDENCE/postgres-stop-for-crash.log" 2>&1
started_before="$(docker inspect --format '{{.State.StartedAt}}' "$GATEWAY_ID")"
compose unpause gateway > /dev/null 2>&1
compose kill -s KILL gateway > "$EVIDENCE/gateway-kill.log" 2>&1
old_state=""
for _ in $(seq 1 100); do
  old_state="$(docker inspect --format '{{.State.Status}}' "$GATEWAY_ID" 2>/dev/null || echo gone)"
  [ "$old_state" = exited ] || [ "$old_state" = gone ] && break
  sleep 0.1
done
[ "$old_state" = exited ] || [ "$old_state" = gone ] || fail "crash boundary: the old gateway is still $old_state after SIGKILL"
echo "old gateway process $GATEWAY_ID: $old_state, exit code $(docker inspect --format '{{.State.ExitCode}}' "$GATEWAY_ID" 2>/dev/null || echo n/a), started $started_before $(stamp)" >> "$EVIDENCE/facts.txt"
pending_at_boundary="$(journal_records)"
[ "$pending_at_boundary" = "$(( 2 * N_DEFER ))" ] \
  || fail "crash boundary: expected $(( 2 * N_DEFER )) pending records on the journal volume, found $pending_at_boundary"
compose start postgres > "$EVIDENCE/postgres-start-for-restart.log" 2>&1; wait_pg || fail "postgres did not come back for the restart"
missing_before="$(psql_db -c "select count(*) from usage_events where client_request_id like 'lts-$RUN_ID-DEFER-%'")"
[ "$missing_before" = 0 ] || fail "crash boundary: $missing_before deferred settlements reached the database before the replacement started"
echo "crash boundary verified: $pending_at_boundary pending records on the volume, 0 deferred settlements in the database $(stamp)" >> "$EVIDENCE/facts.txt"
compose up --detach gateway > "$EVIDENCE/gateway-restart.log" 2>&1
wait_ready || fail "gateway did not restart"
[ "$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/data/usage"}}{{.Source}}{{end}}{{end}}' "$(compose ps -q gateway)")" = "$JOURNAL" ] \
  || fail "restarted replica is not on its own journal"
[ "$(docker inspect --format '{{.State.StartedAt}}' "$(compose ps -q gateway)")" != "$started_before" ] \
  || fail "the replica did not start anew"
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
write_client_outcomes "$S5"
drill_capture_quiescent "$S5" "gateway frozen by docker pause; replayed records copied back beside their committed rows" || fail "leftover capture incomplete"
reconcile_stage "$S5"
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

# Slice S6 (DRILL_MANIFEST=true): after the boot replay the applier must drain every OWED operation the replayed
# settlements wrote, bounded; a crash between the settlement transaction and the apply is exactly what this proves.
if [ "${DRILL_MANIFEST:-false}" = true ]; then
  owed=-1
  for _ in $(seq 1 120); do
    owed="$(psql_db -c "select count(*) from counter_reservation where apply_state in ('OWED', 'APPLYING')" 2>/dev/null | tr -d ' ')"
    [ "$owed" = 0 ] && break
    sleep 1
  done
  echo "after boot replay: owed operations remaining $owed $(stamp)" >> "$EVIDENCE/facts.txt"
  [ "$owed" = 0 ] || fail "the applier did not drain the replayed settlements' owed operations (remaining: $owed)"
fi

# -------------------------------------------------------------------------------------------------------- 6 final
step FINAL
compose stop --timeout 30 gateway > "$EVIDENCE/gateway-final-stop.log" 2>&1
S6="$EVIDENCE/6-final"; mkdir -p "$S6"
write_client_outcomes "$S6"
drill_capture_quiescent "$S6" "gateway stopped cleanly after replay" || fail "final capture incomplete"
reconcile_stage "$S6"
python3 - "$S3/journal-snapshot-for-comparison" "$S6/capture/usage_events.csv" "$S6/capture/provider_dispatches.csv" \
  "$S6/client-outcomes.csv" "$CALL_COST" > "$S6/replay-comparison.txt" <<'PY' || fail "replay comparison failed: $(tail -3 "$S6/replay-comparison.txt")"
import csv, json, os, sys
from decimal import Decimal
journal, ledger_csv, dispatch_csv, clients_csv, price = sys.argv[1:6]
ledger = list(csv.DictReader(open(ledger_csv))); dispatches = {d["dispatch_id"]: d for d in csv.DictReader(open(dispatch_csv))}
by_event = {r["event_id"]: r for r in ledger}
problems = []
files = [str(p.relative_to(journal)) for p in __import__("pathlib").Path(journal).rglob("*") if p.is_file()]
records = [f for f in files if f.endswith(".json") and not f.endswith(".dispatch.json")]
for f in records:
    rec = json.load(open(os.path.join(journal, f)))
    row = by_event.get(rec["eventId"])
    if row is None: problems.append(f"journal record {f} has no committed row: DISCARDED"); continue
    for field, col in (("attemptId", "attempt_id"), ("clientRequestId", "client_request_id"), ("usageProvenance", "usage_provenance"), ("totalTokens", "total_tokens")):
        if str(rec.get(field)) != row[col]: problems.append(f"{f}: {field} journal={rec.get(field)} committed={row[col]}")
    if Decimal(str(rec["costUsd"])) != Decimal(row["cost_usd"]): problems.append(f"{f}: cost journal={rec['costUsd']} committed={row['cost_usd']}")
dispatch_records = [f for f in files if f.endswith(".dispatch.json")]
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
# Slice S6: the counters the applier adjusted equal the ledger. Every cost counter in this single-tenant stack (the
# organisation's and the key's) counted every request, so each must hold the ledger's total cost in micros - the
# store-agreement check of the soak, applied to a stack whose adjustments ran AFTER their settlement transactions.
if [ "${DRILL_MANIFEST:-false}" = true ]; then
  ledger_micros="$(psql_db -c "select coalesce(round(sum(cost_usd) * 1000000), 0)::bigint from usage_events" | tr -d ' ')"
  # Cost counters only: '{tag}:limitrule:...'. The token buckets of the same rules are hashes named 'rl:tb:{tag}:limitrule:...'
  # and match the wider pattern while their window lasts (attempt 3 of the v1 crash drill read them with GET: WRONGTYPE).
  counters="$(compose exec -T "$COUNTER_SERVICE" redis-cli --scan --pattern '{*}:limitrule:*' 2>/dev/null | tr -d '\r' | grep -v ':applied:' | grep -v ':rsv:' || true)"
  [ -n "$counters" ] || fail "no cost counter found in the counter store"
  mismatch=""
  for k in $counters; do
    v="$(compose exec -T "$COUNTER_SERVICE" redis-cli GET "$k" | tr -d '\r')"
    echo "counter $k = $v (ledger $ledger_micros)" >> "$S6/store-agreement.txt"
    [ "$v" = "$ledger_micros" ] || mismatch="$mismatch $k=$v"
  done
  owed_final="$(count_of "$S6" manifest_owed_remaining)"; preserved_final="$(count_of "$S6" manifest_preserved_operation)"
  echo "final store agreement: ledger $ledger_micros micros; counters $(echo "$counters" | wc -l | tr -d ' '); mismatches:${mismatch:- none}; owed remaining ${owed_final:-?}; preserved ${preserved_final:-?}" | tee -a "$EVIDENCE/facts.txt"
  [ -z "$mismatch" ] || fail "a cost counter disagrees with the ledger after the applier drained:$mismatch"
fi
[ "${dups:-0}" = 0 ] && [ "${dupset:-0}" = 0 ] || fail "duplicate rows after replay"
# The verdict is recorded here and PUBLISHED by the EXIT trap, after capture and verified cleanup.
drill_set_verdict PASS 0 "deferred settlements replayed by identity with no duplicate and no discard"
exit 0
