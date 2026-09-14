#!/usr/bin/env bash
# Proves the durable journal's hard boundary: a forced gateway stop after the provider received
# a send but before settlement must replay one explicit 503 request row (event_id = request_id) and
# one UNKNOWN provider_dispatches row for that send after restart (V52). It also
# proves observed replay through a post-dispatch database outage and bounded 503 admission while
# PostgreSQL is down before an uncached virtual key can be resolved.
set -Eeuo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PROJECT="${JOURNAL_PROJECT:-pointsman-journal-recovery}"
GATEWAY_PORT="${JOURNAL_GATEWAY_PORT:-28083}"
POSTGRES_PORT="${JOURNAL_POSTGRES_PORT:-25436}"
REDIS_PORT="${JOURNAL_REDIS_PORT:-26382}"
WIREMOCK_PORT="${JOURNAL_WIREMOCK_PORT:-28090}"
DATABASE_ADMISSION_MAX_SECONDS="${JOURNAL_DATABASE_ADMISSION_MAX_SECONDS:-4}"
EVIDENCE_DIR="${JOURNAL_EVIDENCE_DIR:-$ROOT/load-test/out/journal-recovery-$(date -u +%Y%m%dT%H%M%SZ)}"
ADMIN_USER="${JOURNAL_ADMIN_USER:-journaladmin}"
ADMIN_PASSWORD="${JOURNAL_ADMIN_PASSWORD:-journalpass123}"
AUTH_PEPPER="${JOURNAL_AUTH_PEPPER:-journal-recovery-pepper-not-a-secret}"
MARKER="journal-recovery-$(date -u +%Y%m%dT%H%M%SZ)-$$"

for command in docker curl jq sha256sum; do
  command -v "$command" >/dev/null || { echo "missing required command: $command" >&2; exit 2; }
done

mkdir -p "$EVIDENCE_DIR"

compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" \
  JOURNAL_REDIS_PORT="$REDIS_PORT" JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" \
  JOURNAL_WIREMOCK_DIR="$ROOT/load-test/wiremock" \
  POINTSMAN_AUTH_PEPPER="$AUTH_PEPPER" POINTSMAN_KEY_ENVIRONMENT=test \
  POSTGRES_PASSWORD=postgres POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" \
  POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" \
    -f "$ROOT/load-test/journal-recovery.compose.yml" "$@"
}

cleanup() {
  compose ps >"$EVIDENCE_DIR/compose-ps-at-exit.txt" 2>&1 || true
  compose logs gateway postgres >"$EVIDENCE_DIR/compose-logs-at-exit.txt" 2>&1 || true
  compose down --volumes --remove-orphans >"$EVIDENCE_DIR/cleanup.log" 2>&1 || true
}
trap cleanup EXIT

wait_for_ready() {
  for attempt in $(seq 1 150); do
    if curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" | grep -q '"status":"UP"'; then
      return
    fi
    sleep 2
  done
  echo "gateway did not become ready" >&2
  return 1
}

post_admin() {
  local path="$1" body="$2"
  curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' \
    --data "$body" "http://127.0.0.1:$GATEWAY_PORT$path"
}

printf 'RUNNING\n' >"$EVIDENCE_DIR/status"
{ git -C "$ROOT" rev-parse HEAD 2>/dev/null || cat "$ROOT/../source-commit.txt" 2>/dev/null; } >"$EVIDENCE_DIR/source-commit.txt" || true
sha256sum "$ROOT/gateway/src/main/resources/application.yml" >"$EVIDENCE_DIR/application-yml.sha256"
compose config >"$EVIDENCE_DIR/effective-compose.yml"
cleanup
compose up --detach --build gateway wiremock >"$EVIDENCE_DIR/compose-up.log" 2>&1
wait_for_ready

org="$(post_admin /admin/organizations "$(jq -nc --arg name "journal-recovery-$MARKER" '{name:$name,max_budget:10000}')")"
org_id="$(jq -er '.id' <<<"$org")"
key="$(post_admin "/admin/organizations/$org_id/keys" '{"label":"journal-recovery","kind":"service","budget_usd":5000,"rate_limit_rpm":1000000,"rate_limit_tpm":1000000000}')"
api_key="$(jq -er '.key' <<<"$key")"
key_id="$(jq -er '.id' <<<"$key")"
post_admin /admin/registry/models '{"provider_name":"openai","model_id":"gpt-load","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{},"enabled":true}' >"$EVIDENCE_DIR/registry-model.json"

mapping="$(jq -nc --arg marker "$MARKER" '
  {priority:1,
   request:{method:"POST",urlPath:"/v1/chat/completions",
            bodyPatterns:[{matchesJsonPath:("$[?(@.messages[0].content == " + "\"" + $marker + "\"" + ")]")}]},
   response:{status:200,headers:{"Content-Type":"application/json"},fixedDelayMilliseconds:15000,
             jsonBody:{id:"chatcmpl-journal-recovery",object:"chat.completion",created:1700000000,
                       model:"gpt-load",choices:[{index:0,message:{role:"assistant",content:"settled after the crash window"},finish_reason:"stop"}],
                       usage:{prompt_tokens:25,completion_tokens:50,total_tokens:75}}}}')"
mapping_response="$(curl -fsS -H 'Content-Type: application/json' --data "$mapping" "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings")"
mapping_id="$(jq -er '.id' <<<"$mapping_response")"
printf '%s\n' "$mapping_id" >"$EVIDENCE_DIR/wiremock-mapping-id.txt"

request_body="$(jq -nc --arg marker "$MARKER" '{model:"gpt-load",temperature:0,messages:[{role:"user",content:$marker}]}')"
curl -sS --max-time 30 --output "$EVIDENCE_DIR/client-response.json" --write-out '%{http_code}\n' \
  -H "Authorization: Bearer $api_key" -H 'Content-Type: application/json' -H 'X-Cache-Control: no-cache' \
  --data "$request_body" "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" \
  >"$EVIDENCE_DIR/client-status.txt" 2>"$EVIDENCE_DIR/client.stderr" &
client_pid=$!

gateway_id="$(compose ps -q gateway)"
journal_dir="$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/data/usage"}}{{.Source}}{{end}}{{end}}' "$gateway_id")"
test -n "$journal_dir" || { echo "usage journal is not mounted" >&2; exit 1; }
printf '%s\n' "$journal_dir" >"$EVIDENCE_DIR/journal-host-path.txt"

for attempt in $(seq 1 200); do
  # V52: the request intent (<request_id>.intent) and the send's dispatch intent are separate files.
  intent="$(find "$journal_dir" -maxdepth 1 -type f -name '*.intent' ! -name '*.dispatch.intent' -print -quit)"
  dispatch_intent="$(find "$journal_dir" -maxdepth 1 -type f -name '*.dispatch.intent' -print -quit)"
  received="$(curl -fsS -H 'Content-Type: application/json' --data '{"method":"POST","urlPath":"/v1/chat/completions"}' "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -er '.count')"
  if [ -n "$intent" ] && [ -n "$dispatch_intent" ] && [ "$received" -ge 1 ]; then
    break
  fi
  sleep 0.1
done
test -n "${intent:-}" || { echo "journal request intent never appeared" >&2; exit 1; }
test -n "${dispatch_intent:-}" || { echo "journal dispatch intent never appeared" >&2; exit 1; }
test "${received:-0}" -ge 1 || { echo "provider never received the request" >&2; exit 1; }
cp "$intent" "$EVIDENCE_DIR/intent-before-stop.json"
sha256sum "$intent" >"$EVIDENCE_DIR/intent-before-stop.sha256"
cp "$dispatch_intent" "$EVIDENCE_DIR/dispatch-intent-before-stop.json"
sha256sum "$dispatch_intent" >"$EVIDENCE_DIR/dispatch-intent-before-stop.sha256"
intent_request_id="$(jq -er '.requestId' "$intent")"
test "$(jq -er '.requestId' "$dispatch_intent")" = "$intent_request_id" \
  || { echo "dispatch intent does not name the request intent's request" >&2; exit 1; }
printf '%s\n' "$received" >"$EVIDENCE_DIR/provider-received-before-stop.txt"

# SIGKILL after fsync is intentional. Compose records an explicit stop, so restart: unless-stopped
# cannot turn this into a racing automatic restart before the recovery checks below.
compose stop --timeout 0 gateway >"$EVIDENCE_DIR/forced-stop.log" 2>&1
docker inspect "$gateway_id" >"$EVIDENCE_DIR/gateway-after-stop.json"
set +e
wait "$client_pid"
client_rc=$?
set -e
printf '%s\n' "$client_rc" >"$EVIDENCE_DIR/client-exit-code"
test "$client_rc" -ne 0 || { echo "client unexpectedly received a response before the forced stop" >&2; exit 1; }

compose up --detach gateway >"$EVIDENCE_DIR/compose-restart.log" 2>&1
wait_for_ready

unknown_query="select event_id, request_id, coalesce(attempt_id::text, ''), status, error_type, total_tokens, cost_usd, origin, usage_provenance from usage_events where api_key_id = '$key_id' order by created_at"
for attempt in $(seq 1 120); do
  rows="$(compose exec -T postgres psql -U postgres -d pointsman -At -F '|' -c "$unknown_query")"
  if [ "$(printf '%s\n' "$rows" | sed '/^$/d' | wc -l | tr -d ' ')" = 1 ]; then
    break
  fi
  sleep 0.25
done
printf '%s\n' "$rows" >"$EVIDENCE_DIR/recovered-rows.psv"
row_count="$(printf '%s\n' "$rows" | sed '/^$/d' | wc -l | tr -d ' ')"
test "$row_count" = 1 || { echo "expected exactly one recovered row, found $row_count" >&2; exit 1; }
IFS='|' read -r event_id request_id attempt_id status error_type total_tokens cost_usd origin provenance <<<"$rows"
test "$event_id" = "$request_id" && test "$request_id" = "$intent_request_id" \
  || { echo "recovered request row did not retain its request identity" >&2; exit 1; }
test -z "$attempt_id" || { echo "an interrupted request names no serving send, found $attempt_id" >&2; exit 1; }
test "$status" = 503 && test "$error_type" = accounting_interrupted && test "$total_tokens" = 0 \
  && test "$cost_usd" = 0.000000 && test "$origin" = UPSTREAM && test "$provenance" = UNKNOWN \
  || { echo "recovered row is not the expected explicit UNKNOWN outcome" >&2; exit 1; }

# The send itself: exactly one dispatch row, UNKNOWN (it may have been billed), usage null - never zero.
dispatch_query="select dispatch_id, request_id, outcome, coalesce(prompt_tokens::text, 'null'), coalesce(cost_usd::text, 'null') from provider_dispatches where api_key_id = '$key_id'"
for attempt in $(seq 1 120); do
  dispatch_rows="$(compose exec -T postgres psql -U postgres -d pointsman -At -F '|' -c "$dispatch_query")"
  [ "$(printf '%s\n' "$dispatch_rows" | sed '/^$/d' | wc -l | tr -d ' ')" = 1 ] && break
  sleep 0.25
done
printf '%s\n' "$dispatch_rows" >"$EVIDENCE_DIR/recovered-dispatch-rows.psv"
test "$(printf '%s\n' "$dispatch_rows" | sed '/^$/d' | wc -l | tr -d ' ')" = 1 \
  || { echo "expected exactly one recovered dispatch row" >&2; exit 1; }
IFS='|' read -r dispatch_id dispatch_request_id dispatch_outcome dispatch_prompt dispatch_cost <<<"$dispatch_rows"
test "$dispatch_id" = "$(jq -er '.dispatchId' "$EVIDENCE_DIR/dispatch-intent-before-stop.json")" \
  && test "$dispatch_request_id" = "$request_id" && test "$dispatch_outcome" = UNKNOWN \
  && test "$dispatch_prompt" = null && test "$dispatch_cost" = null \
  || { echo "recovered dispatch row is not the interrupted send as UNKNOWN with unknown usage" >&2; exit 1; }

pending="$(find "$journal_dir" -maxdepth 1 -type f \( -name '*.intent' -o -name '*.json' \) | wc -l | tr -d ' ')"
printf '%s\n' "$pending" >"$EVIDENCE_DIR/journal-pending-after-replay.txt"
test "$pending" = 0 || { echo "journal did not drain after recovery" >&2; exit 1; }

# A successful provider response while Postgres is unavailable must remain an OBSERVED journal
# record until the database returns. Use a second key so this assertion cannot hide behind the
# UNKNOWN record from the forced-stop phase.
db_org="$(post_admin /admin/organizations "$(jq -nc --arg name "journal-db-outage-$MARKER" '{name:$name,max_budget:10000}')")"
db_org_id="$(jq -er '.id' <<<"$db_org")"
db_key="$(post_admin "/admin/organizations/$db_org_id/keys" '{"label":"journal-db-outage","kind":"service","budget_usd":5000,"rate_limit_rpm":1000000,"rate_limit_tpm":1000000000}')"
db_api_key="$(jq -er '.key' <<<"$db_key")"
db_key_id="$(jq -er '.id' <<<"$db_key")"

db_marker="$MARKER-db-outage"
db_mapping="$(jq -nc --arg marker "$db_marker" '
  {priority:1,
   request:{method:"POST",urlPath:"/v1/chat/completions",
            bodyPatterns:[{matchesJsonPath:("$[?(@.messages[0].content == " + "\"" + $marker + "\"" + ")]" )}]},
   response:{status:200,headers:{"Content-Type":"application/json"},fixedDelayMilliseconds:15000,
             jsonBody:{id:"chatcmpl-journal-db-outage",object:"chat.completion",created:1700000000,
                       model:"gpt-load",choices:[{index:0,message:{role:"assistant",content:"observed across database outage"},finish_reason:"stop"}],
                       usage:{prompt_tokens:25,completion_tokens:50,total_tokens:75}}}}')"
db_mapping_response="$(curl -fsS -H 'Content-Type: application/json' --data "$db_mapping" "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings")"
jq -er '.id' <<<"$db_mapping_response" >"$EVIDENCE_DIR/db-outage-wiremock-mapping-id.txt"

db_request_body="$(jq -nc --arg marker "$db_marker" '{model:"gpt-load",temperature:0,messages:[{role:"user",content:$marker}]}')"
curl -sS --max-time 45 --output "$EVIDENCE_DIR/db-outage-client-response.json" --write-out '%{http_code}\n' \
  -H "Authorization: Bearer $db_api_key" -H 'Content-Type: application/json' -H 'X-Cache-Control: no-cache' \
  --data "$db_request_body" "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" \
  >"$EVIDENCE_DIR/db-outage-client-status.txt" 2>"$EVIDENCE_DIR/db-outage-client.stderr" &
db_client_pid=$!

for attempt in $(seq 1 200); do
  received="$(curl -fsS -H 'Content-Type: application/json' --data '{"method":"POST","urlPath":"/v1/chat/completions"}' "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -er '.count')"
  test "$received" -ge 2 && break
  sleep 0.1
done
test "${received:-0}" -ge 2 || { echo "database-outage request never reached the provider" >&2; exit 1; }

compose stop --timeout 0 postgres >"$EVIDENCE_DIR/postgres-forced-stop.log" 2>&1
postgres_id="$(compose ps -aq postgres)"
docker inspect "$postgres_id" >"$EVIDENCE_DIR/postgres-after-stop.json"
for attempt in $(seq 1 40); do
  test "$(docker inspect --format '{{.State.Status}}' "$postgres_id")" = exited && break
  sleep 0.1
done
test "$(docker inspect --format '{{.State.Status}}' "$postgres_id")" = exited \
  || { echo "Postgres did not stop after provider dispatch" >&2; exit 1; }

set +e
wait "$db_client_pid"
db_client_rc=$?
set -e
printf '%s\n' "$db_client_rc" >"$EVIDENCE_DIR/db-outage-client-exit-code"
db_status="$(tr -d '\n' <"$EVIDENCE_DIR/db-outage-client-status.txt")"
test "$db_client_rc" = 0 && test "$db_status" = 200 \
  || { echo "provider success did not reach the client during database outage: exit=$db_client_rc status=$db_status" >&2; exit 1; }

for attempt in $(seq 1 80); do
  observed_journal="$(find "$journal_dir" -maxdepth 1 -type f -name '*.json' ! -name '*.dispatch.json' -print -quit)"
  test -n "$observed_journal" && break
  sleep 0.1
done
test -n "${observed_journal:-}" || { echo "observed journal entry was not retained during database outage" >&2; exit 1; }
cp "$observed_journal" "$EVIDENCE_DIR/observed-before-db-recovery.json"
sha256sum "$observed_journal" >"$EVIDENCE_DIR/observed-before-db-recovery.sha256"
observed_event_id="$(jq -er '.eventId' "$observed_journal")"
observed_attempt_id="$(jq -er '.attemptId' "$observed_journal")"
test "$observed_event_id" = "$(jq -er '.requestId' "$observed_journal")" \
  || { echo "observed journal entry is not journaled under its request identity" >&2; exit 1; }
test -n "$observed_attempt_id" && test "$observed_attempt_id" != "$observed_event_id" \
  || { echo "observed journal entry does not name its serving send" >&2; exit 1; }
test "$(jq -er '.usageProvenance' "$observed_journal")" = OBSERVED \
  || { echo "successful response was not retained as OBSERVED" >&2; exit 1; }

compose up --detach postgres >"$EVIDENCE_DIR/postgres-restart.log" 2>&1
wait_for_ready

observed_query="select event_id, attempt_id, status, error_type, prompt_tokens, completion_tokens, total_tokens, cost_usd, origin, usage_provenance from usage_events where api_key_id = '$db_key_id' order by created_at"
for attempt in $(seq 1 120); do
  observed_rows="$(compose exec -T postgres psql -U postgres -d pointsman -At -F '|' -c "$observed_query")"
  if [ "$(printf '%s\n' "$observed_rows" | sed '/^$/d' | wc -l | tr -d ' ')" = 1 ]; then
    break
  fi
  sleep 0.25
done
printf '%s\n' "$observed_rows" >"$EVIDENCE_DIR/observed-recovered-rows.psv"
observed_row_count="$(printf '%s\n' "$observed_rows" | sed '/^$/d' | wc -l | tr -d ' ')"
test "$observed_row_count" = 1 || { echo "expected exactly one observed replay row, found $observed_row_count" >&2; exit 1; }
IFS='|' read -r event_id attempt_id status error_type prompt_tokens completion_tokens total_tokens cost_usd origin provenance <<<"$observed_rows"
test "$event_id" = "$observed_event_id" && test "$attempt_id" = "$observed_attempt_id" \
  && test "$status" = 200 && test -z "$error_type" && test "$prompt_tokens" = 25 \
  && test "$completion_tokens" = 50 && test "$total_tokens" = 75 && test "$cost_usd" = 0.000035 \
  && test "$origin" = UPSTREAM && test "$provenance" = OBSERVED \
  || { echo "database-outage replay row did not preserve the observed provider outcome" >&2; exit 1; }

# The serving send replays too: one dispatch row, the one the request row names, OBSERVED with the same usage.
observed_dispatch_query="select dispatch_id, request_id, outcome, prompt_tokens, completion_tokens, cost_usd from provider_dispatches where api_key_id = '$db_key_id'"
for attempt in $(seq 1 120); do
  observed_dispatch_rows="$(compose exec -T postgres psql -U postgres -d pointsman -At -F '|' -c "$observed_dispatch_query")"
  [ "$(printf '%s\n' "$observed_dispatch_rows" | sed '/^$/d' | wc -l | tr -d ' ')" = 1 ] && break
  sleep 0.25
done
printf '%s\n' "$observed_dispatch_rows" >"$EVIDENCE_DIR/observed-dispatch-rows.psv"
test "$(printf '%s\n' "$observed_dispatch_rows" | sed '/^$/d' | wc -l | tr -d ' ')" = 1 \
  || { echo "expected exactly one observed dispatch row" >&2; exit 1; }
IFS='|' read -r dispatch_id dispatch_request_id dispatch_outcome dispatch_prompt dispatch_completion dispatch_cost <<<"$observed_dispatch_rows"
test "$dispatch_id" = "$observed_attempt_id" && test "$dispatch_request_id" = "$observed_event_id" \
  && test "$dispatch_outcome" = OBSERVED && test "$dispatch_prompt" = 25 && test "$dispatch_completion" = 50 \
  && test "$dispatch_cost" = 0.000035 \
  || { echo "observed dispatch row does not match the request row's serving send" >&2; exit 1; }

pending="$(find "$journal_dir" -maxdepth 1 -type f \( -name '*.intent' -o -name '*.json' \) | wc -l | tr -d ' ')"
printf '%s\n' "$pending" >"$EVIDENCE_DIR/journal-pending-after-db-replay.txt"
test "$pending" = 0 || { echo "journal did not drain after database recovery" >&2; exit 1; }

# A Postgres outage before admission is not recoverable by the usage journal: the gateway must
# authenticate first. A never-used key forces L1/L2 misses; it must return the auth filter's 503
# within the configured Hikari connection budget and must never reach the provider.
admission_org="$(post_admin /admin/organizations "$(jq -nc --arg name "journal-admission-outage-$MARKER" '{name:$name,max_budget:10000}')")"
admission_org_id="$(jq -er '.id' <<<"$admission_org")"
admission_key="$(post_admin "/admin/organizations/$admission_org_id/keys" '{"label":"journal-admission-outage","kind":"service","budget_usd":5000,"rate_limit_rpm":1000000,"rate_limit_tpm":1000000000}')"
admission_api_key="$(jq -er '.key' <<<"$admission_key")"
admission_marker="$MARKER-admission-outage"
admission_request_body="$(jq -nc --arg marker "$admission_marker" '{model:"gpt-load",temperature:0,messages:[{role:"user",content:$marker}]}')"

compose stop --timeout 0 postgres >"$EVIDENCE_DIR/postgres-admission-stop.log" 2>&1
admission_postgres_id="$(compose ps -aq postgres)"
docker inspect "$admission_postgres_id" >"$EVIDENCE_DIR/postgres-admission-after-stop.json"
for attempt in $(seq 1 40); do
  test "$(docker inspect --format '{{.State.Status}}' "$admission_postgres_id")" = exited && break
  sleep 0.1
done
test "$(docker inspect --format '{{.State.Status}}' "$admission_postgres_id")" = exited \
  || { echo "Postgres did not stop before admission" >&2; exit 1; }

set +e
curl -sS --max-time "$DATABASE_ADMISSION_MAX_SECONDS" \
  --output "$EVIDENCE_DIR/database-admission-response.json" --write-out '%{http_code} %{time_total}\n' \
  -H "Authorization: Bearer $admission_api_key" -H 'Content-Type: application/json' -H 'X-Cache-Control: no-cache' \
  --data "$admission_request_body" "http://127.0.0.1:$GATEWAY_PORT/v1/chat/completions" \
  >"$EVIDENCE_DIR/database-admission-status-and-seconds.txt" 2>"$EVIDENCE_DIR/database-admission-client.stderr"
admission_client_rc=$?
set -e
printf '%s\n' "$admission_client_rc" >"$EVIDENCE_DIR/database-admission-client-exit-code"
read -r admission_status admission_seconds <"$EVIDENCE_DIR/database-admission-status-and-seconds.txt"
test "$admission_client_rc" = 0 && test "$admission_status" = 503 \
  || { echo "database-down admission was not a completed 503: exit=$admission_client_rc status=$admission_status" >&2; exit 1; }
awk -v seconds="$admission_seconds" -v maximum="$DATABASE_ADMISSION_MAX_SECONDS" \
  'BEGIN { exit !(seconds > 0 && seconds <= maximum) }' \
  || { echo "database-down admission exceeded ${DATABASE_ADMISSION_MAX_SECONDS}s: $admission_seconds" >&2; exit 1; }
jq -e '.error.type == "service_unavailable"' "$EVIDENCE_DIR/database-admission-response.json" >/dev/null \
  || { echo "database-down admission did not return service_unavailable" >&2; exit 1; }
provider_after_admission="$(curl -fsS -H 'Content-Type: application/json' --data '{"method":"POST","urlPath":"/v1/chat/completions"}' "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -er '.count')"
printf '%s\n' "$provider_after_admission" >"$EVIDENCE_DIR/provider-received-after-database-admission.txt"
test "$provider_after_admission" = 2 \
  || { echo "database-down admission reached the provider unexpectedly: count=$provider_after_admission" >&2; exit 1; }

compose up --detach postgres >"$EVIDENCE_DIR/postgres-admission-restart.log" 2>&1
wait_for_ready

printf 'PASS\n' >"$EVIDENCE_DIR/status"
printf '%s\n' "journal recovery PASS: forced stop produced UNKNOWN, database outage replayed OBSERVED, and database-down admission returned bounded 503" \
  | tee "$EVIDENCE_DIR/summary.txt"
