#!/usr/bin/env bash
# Proves the durable journal's hard boundary: a forced gateway stop after the provider received
# an attempt but before settlement must replay one explicit UNKNOWN row after restart.
set -Eeuo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PROJECT="${JOURNAL_PROJECT:-pointsman-journal-recovery}"
GATEWAY_PORT="${JOURNAL_GATEWAY_PORT:-28083}"
POSTGRES_PORT="${JOURNAL_POSTGRES_PORT:-25436}"
REDIS_PORT="${JOURNAL_REDIS_PORT:-26382}"
WIREMOCK_PORT="${JOURNAL_WIREMOCK_PORT:-28090}"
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
git -C "$ROOT" rev-parse HEAD >"$EVIDENCE_DIR/source-commit.txt"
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
  intent="$(find "$journal_dir" -maxdepth 1 -type f -name '*.intent' -print -quit)"
  received="$(curl -fsS -H 'Content-Type: application/json' --data '{"method":"POST","urlPath":"/v1/chat/completions"}' "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -er '.count')"
  if [ -n "$intent" ] && [ "$received" -ge 1 ]; then
    break
  fi
  sleep 0.1
done
test -n "${intent:-}" || { echo "journal intent never appeared" >&2; exit 1; }
test "${received:-0}" -ge 1 || { echo "provider never received the request" >&2; exit 1; }
cp "$intent" "$EVIDENCE_DIR/intent-before-stop.json"
sha256sum "$intent" >"$EVIDENCE_DIR/intent-before-stop.sha256"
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

unknown_query="select event_id, attempt_id, status, error_type, total_tokens, cost_usd, origin, usage_provenance from usage_events where api_key_id = '$key_id' order by created_at"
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
IFS='|' read -r event_id attempt_id status error_type total_tokens cost_usd origin provenance <<<"$rows"
test "$event_id" = "$attempt_id" || { echo "recovered event did not retain attempt identity" >&2; exit 1; }
test "$status" = 503 && test "$error_type" = accounting_interrupted && test "$total_tokens" = 0 \
  && test "$cost_usd" = 0.000000 && test "$origin" = UPSTREAM && test "$provenance" = UNKNOWN \
  || { echo "recovered row is not the expected explicit UNKNOWN outcome" >&2; exit 1; }

pending="$(find "$journal_dir" -maxdepth 1 -type f \( -name '*.intent' -o -name '*.json' \) | wc -l | tr -d ' ')"
printf '%s\n' "$pending" >"$EVIDENCE_DIR/journal-pending-after-replay.txt"
test "$pending" = 0 || { echo "journal did not drain after recovery" >&2; exit 1; }

printf 'PASS\n' >"$EVIDENCE_DIR/status"
printf '%s\n' "journal recovery PASS: one provider-received attempt became one durable UNKNOWN row" \
  | tee "$EVIDENCE_DIR/summary.txt"
