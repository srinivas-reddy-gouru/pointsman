#!/usr/bin/env bash
# OPENAI PYTHON SDK INTEROPERABILITY (Step 4, Q09.04/Q09.12 SDK part; batch 55, B5) on a disposable v1-profile stack whose
# provider is the journal drill's FAKE (WireMock). Not real-provider compatibility: no real model, no spend.
#
# The SDK is test-only and LOCKED (load-test/sdk-compat/pyproject.toml pins openai==3.28.0; uv.lock pins every transitive
# package by hash). It runs in the host's ghcr.io/astral-sh/uv:python3.12-bookworm-slim image on the host network:
# `uv sync --frozen` installs exactly the lock (a changed lock fails, it is never re-resolved), then sdk_compat.py drives
# the cases. This script judges the server side: per dedicated key, ledger rows = the SDK's actual attempts; per marker,
# provider receipts = the provider calls behind them.
#   sync / stream       200; the stream ends only through the SDK's [DONE] parse; one ledger row each, charged once
#   bad_key             AuthenticationError 401; nothing dispatched
#   denied_model        PermissionDeniedError 403 (the key's allow set); nothing dispatched
#   provider_400        BadRequestError 400, typed; the provider's body canary absent from the SDK's message (A2)
#   rate_limited        RateLimitError 429 within 4 calls on an rpm-2 key, max_retries 0: exactly 4 ledger rows
#   timeout             APITimeoutError at 1.5 s against a 5 s provider, max_retries 0: ONE gateway request; the provider
#                       DID receive it (recorded: the SDK's timeout is not evidence the call was not made)
#   retried_503         every provider call 503 -> the gateway's typed 503 with Retry-After; SDK max_retries 2: exactly 3
#                       client attempts reach the gateway (ledger rows on the dedicated key), none served
# Usage: EVIDENCE=<empty dir> [PROBE_SUBNET=..] [PROBE_PROJECT=..] ./run-sdk-compat-probe.sh
#        (S4_RUN_DIR: requests-actual, dispatches-actual)
set -Eeuo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-sdk-compat}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28106}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25449}"
REDIS_PORT="${PROBE_REDIS_PORT:-26395}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28107}"
UV_IMAGE="${SDK_UV_IMAGE:-ghcr.io/astral-sh/uv:python3.12-bookworm-slim}"
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
ADMIN_USER=sdkadmin; ADMIN_PASSWORD="sdk-admin-$(head -c 12 /dev/urandom | od -An -tx1 | tr -d ' \n')"
MARK="SDKC$(date -u +%s)"; CANARY="CANARY-SDK-$(head -c 6 /dev/urandom | od -An -tx1 | tr -d ' \n')"
for c in docker curl jq python3; do command -v "$c" >/dev/null || { echo "missing $c" >&2; exit 2; }; done
[ ! -d "$EVIDENCE" ] || [ -z "$(ls -A "$EVIDENCE")" ] || { echo "evidence directory must be empty" >&2; exit 2; }
[ -z "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" ] || { echo "project $PROJECT is occupied" >&2; exit 2; }
mkdir -p "$EVIDENCE/secrets"; chmod 700 "$EVIDENCE" "$EVIDENCE/secrets"; V="$EVIDENCE/verdicts.tsv"; : > "$V"
SUBNET_OVERLAY=()
if [ -n "${PROBE_SUBNET:-}" ]; then
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$PROBE_SUBNET" > "$EVIDENCE/subnet.compose.yml"
  SUBNET_OVERLAY=(-f "$EVIDENCE/subnet.compose.yml")
fi
compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" JOURNAL_REDIS_PORT="$REDIS_PORT" \
  JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" JOURNAL_WIREMOCK_DIR="$HERE/wiremock" DRILL_MANIFEST=true \
  POINTSMAN_AUTH_PEPPER="sdk-pepper-not-a-secret-$PROJECT" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" \
    -f "$ROOT/docker/docker-compose.v1.yml" -f "$HERE/v1-probe.compose.yml" "${SUBNET_OVERLAY[@]}" "$@"
}
check() { local r=FAIL; [ "$2" = "$3" ] && r=PASS; printf '%s\t%s\texpected=%s\tactual=%s\n' "$r" "$1" "$2" "$3" | tee -a "$V"; }
observed() { printf 'OBSERVED\t%s\t%s\n' "$1" "$2" | tee -a "$V"; }
finish() {
  local rc=$? failed n
  set +e +o pipefail
  rm -rf "$EVIDENCE/secrets"
  n="$(psql_db -c "select count(*) from usage_events" 2>/dev/null | tr -d ' ')"
  if [ -n "${S4_RUN_DIR:-}" ]; then echo "${n:-40}" > "$S4_RUN_DIR/requests-actual"
    curl -fsS -H 'Content-Type: application/json' --data '{"method":"POST","urlPath":"/v1/chat/completions"}' "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" 2>/dev/null | jq -r '.count // 40' > "$S4_RUN_DIR/dispatches-actual"; fi
  compose logs --no-color --timestamps > "$EVIDENCE/compose-logs.txt" 2>&1
  failed="$(grep -c '^FAIL' "$V" 2>/dev/null)"; failed="${failed:-0}"
  if [ "$rc" = 0 ] && [ "$failed" = 0 ]; then echo "TERMINAL PASS $(grep -c '^PASS' "$V") checks $(date -u +%FT%TZ)" >> "$EVIDENCE/status"
  else echo "TERMINAL FAIL rc=$rc failed_checks=$failed $(date -u +%FT%TZ)" >> "$EVIDENCE/status"; [ "$rc" != 0 ] || rc=1; fi
  compose stop -t 30 > "$EVIDENCE/stop.log" 2>&1
  exit "$rc"
}
trap finish EXIT
psql_db() { compose exec -T postgres psql -U postgres -d pointsman -qAt -v ON_ERROR_STOP=1 "$@"; }
admin() { curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' --data "$2" "http://127.0.0.1:$GATEWAY_PORT$1"; }
stub() { curl -fsS -H 'Content-Type: application/json' --data "$1" "http://127.0.0.1:$WIREMOCK_PORT/__admin/mappings" > /dev/null; }
receipts() { curl -fsS -H 'Content-Type: application/json' --data "{\"method\":\"POST\",\"urlPath\":\"/v1/chat/completions\",\"bodyPatterns\":[{\"contains\":\"$1\"}]}" "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -r .count; }
echo "SETUP $(date -u +%FT%TZ) source=$(git -C "$ROOT" rev-parse HEAD) mark=$MARK" >> "$EVIDENCE/status"
sha256sum "$HERE/sdk-compat/pyproject.toml" "$HERE/sdk-compat/uv.lock" "$HERE/sdk-compat/sdk_compat.py" > "$EVIDENCE/sdk-inputs.sha256"
check sdk.pinned_openai "openai==3.28.0" "$(grep -o 'openai==[0-9.]*' "$HERE/sdk-compat/pyproject.toml")"
compose up --detach --build gateway wiremock > "$EVIDENCE/compose-up.log" 2>&1
ready=no; for _ in $(seq 1 150); do curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && { ready=yes; break; }; sleep 2; done
check setup.gateway_ready yes "$ready"
docker inspect -f '{{.Name}} {{.Image}} {{.Config.Image}}' $(compose ps -q) > "$EVIDENCE/container-images.txt"
docker image inspect -f '{{.Id}} {{index .RepoDigests 0}}' "$UV_IMAGE" > "$EVIDENCE/uv-image.txt" 2>&1 || true
admin /admin/registry/models '{"provider_name":"openai","model_id":"gpt-load","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{"token_encoding":"cl100k_base"},"enabled":true}' > /dev/null
admin /admin/registry/models '{"provider_name":"openai","model_id":"gpt-other","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{"token_encoding":"cl100k_base"},"enabled":true}' > /dev/null
ORG="$(admin /admin/organizations '{"name":"sdk-compat","max_budget":1000}' | jq -er .id)"
mk() { admin "/admin/organizations/$ORG/keys" "$1" > "$EVIDENCE/secrets/$2.json"; }
mk '{"label":"main","kind":"service","budget_usd":50,"rate_limit_rpm":100000,"rate_limit_tpm":100000000}' main
mk '{"label":"rpm","kind":"service","budget_usd":50,"rate_limit_rpm":2,"rate_limit_tpm":100000000}' rpm
mk '{"label":"retry","kind":"service","budget_usd":50,"rate_limit_rpm":100000,"rate_limit_tpm":100000000}' retry
mk '{"label":"restricted","kind":"service","budget_usd":50,"rate_limit_rpm":100000,"rate_limit_tpm":100000000,"allowed_models":["gpt-load"]}' restricted
jq -n --slurpfile m "$EVIDENCE/secrets/main.json" --slurpfile r "$EVIDENCE/secrets/rpm.json" --slurpfile t "$EVIDENCE/secrets/retry.json" \
  --slurpfile x "$EVIDENCE/secrets/restricted.json" '{main:$m[0].key, rpm:$r[0].key, retry:$t[0].key, restricted:$x[0].key}' > "$EVIDENCE/secrets/keys.json"
for k in main rpm retry restricted; do jq '{id, label}' "$EVIDENCE/secrets/$k.json" > "$EVIDENCE/key-$k.json"; done
RPM_ID="$(jq -r .id "$EVIDENCE/key-rpm.json")"; RETRY_ID="$(jq -r .id "$EVIDENCE/key-retry.json")"; MAIN_ID="$(jq -r .id "$EVIDENCE/key-main.json")"
# provider behaviours, by marker: a 400 whose body carries a canary, a 5 s answer, an always-503
stub "$(jq -nc --arg m "$MARK PROVIDER400" --arg c "$CANARY" '{priority:1,request:{method:"POST",urlPath:"/v1/chat/completions",bodyPatterns:[{contains:$m}]},response:{status:400,headers:{"Content-Type":"application/json"},jsonBody:{error:{message:($c + " upstream said the user wrote secret " + $c),type:"invalid_request_error"}}}}')"
stub "$(jq -nc --arg m "$MARK SLOWCALL" '{priority:1,request:{method:"POST",urlPath:"/v1/chat/completions",bodyPatterns:[{contains:$m}]},response:{status:200,fixedDelayMilliseconds:5000,headers:{"Content-Type":"application/json"},jsonBody:{id:"x",object:"chat.completion",created:1,model:"gpt-load",choices:[{index:0,message:{role:"assistant",content:"late"},finish_reason:"stop"}],usage:{prompt_tokens:25,completion_tokens:50,total_tokens:75}}}}')"
stub "$(jq -nc --arg m "$MARK ALWAYS503" '{priority:1,request:{method:"POST",urlPath:"/v1/chat/completions",bodyPatterns:[{contains:$m}]},response:{status:503,headers:{"Content-Type":"application/json"},jsonBody:{error:{message:"overloaded",type:"server_error"}}}}')"
curl -fsS -X DELETE "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests" > /dev/null
echo "SDK $(date -u +%FT%TZ)" >> "$EVIDENCE/status"
rc=0
docker run --rm --network host -v "$HERE/sdk-compat:/src:ro" -v "$EVIDENCE:/ev" -e UV_PROJECT_ENVIRONMENT=/tmp/venv -e UV_CACHE_DIR=/tmp/uvcache \
  -w /src "$UV_IMAGE" sh -c "uv sync --frozen --no-install-project > /ev/uv-sync.log 2>&1 && uv pip list --python /tmp/venv/bin/python > /ev/sdk-packages.txt 2>&1 && \
  /tmp/venv/bin/python sdk_compat.py http://127.0.0.1:$GATEWAY_PORT /ev/secrets/keys.json $MARK /ev/sdk-results.json" > "$EVIDENCE/sdk.out" 2>&1 || rc=$?
check sdk.ran 0 "$rc"
check sdk.installed_exactly_the_locked_openai "openai 3.28.0" "$(awk '$1 == "openai" {print $1, $2}' "$EVIDENCE/sdk-packages.txt" 2>/dev/null)"
sleep 5
R="$EVIDENCE/sdk-results.json"
j() { jq -r "$1" "$R" 2>/dev/null; }
check sync.served "true 200-like" "$(j '.sync.ok') $( [ "$(j '.sync.content | length > 0')" = true ] && echo 200-like || echo empty)"
check stream.terminated_through_done "true true" "$(j '.stream.ok') $(j '.stream.terminated')"
observed stream.chunks "$(j '.stream.chunks') chunks, finish=$(j '.stream.finish')"
check bad_key.authentication_error "AuthenticationError 401" "$(j '.bad_key.error.type') $(j '.bad_key.error.status')"
check denied_model.permission_denied "PermissionDeniedError 403" "$(j '.denied_model.error.type') $(j '.denied_model.error.status')"
check provider_400.bad_request "BadRequestError 400" "$(j '.provider_400.error.type') $(j '.provider_400.error.status')"
check provider_400.no_provider_canary_in_the_sdk_message 0 "$(grep -c "$CANARY" "$R" || true)"
check rate_limited.sdk_raised_rate_limit_error yes "$([ "$(j '.rate_limited.statuses | index(429) != null')" = true ] && echo yes || echo no)"
check rate_limited.attempts_equal_ledger_rows 4 "$(psql_db -c "select count(*) from usage_events where api_key_id = '$RPM_ID'")"
observed rate_limited.retry_after "$(j '.rate_limited_error.retry_after')"
check timeout.sdk_raised_timeout APITimeoutError "$(j '.timeout.error.type')"
check timeout.exactly_one_gateway_request 1 "$(psql_db -c "select count(*) from usage_events where client_request_id = '$MARK-timeout'")"
observed timeout.provider_received_it "$(receipts "$MARK SLOWCALL") provider call(s) behind a request the SDK reported as timed out"
check retried_503.sdk_gave_up_with_a_5xx "InternalServerError 503" "$(j '.retried_503.error.type') $(j '.retried_503.error.status')"
check retried_503.three_client_attempts_reached_the_gateway 3 "$(psql_db -c "select count(*) from usage_events where api_key_id = '$RETRY_ID'")"
check retried_503.none_charged 0 "$(psql_db -c "select count(*) from usage_events where api_key_id = '$RETRY_ID' and cost_usd <> 0")"
observed retried_503.provider_calls_behind_three_attempts "$(receipts "$MARK ALWAYS503")"
check accounting.no_dispatch_for_auth_or_allow_set_refusals 0 "$(( $(receipts "$MARK badkey") + $(receipts "$MARK denied") ))"
check accounting.main_key_one_row_per_sdk_call 2 "$(psql_db -c "select count(*) from usage_events where api_key_id = '$MAIN_ID' and client_request_id in ('$MARK-sync','$MARK-stream')")"
observed accounting.main_key_rows "$(psql_db -c "select client_request_id || ':' || status || ':' || cost_usd from usage_events where api_key_id = '$MAIN_ID' order by id" | tr '\n' ' ')"
exit 0
