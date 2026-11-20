#!/usr/bin/env bash
# G09 FIXTURE CONTRACT: live-matrix.py's CONTRACT phase only (no --live: no real provider, no paid call) on a disposable
# v1-profile stack whose only provider is the journal drill's WireMock. The "paid positive controls" reach the fake.
# What this cannot establish: real-vendor wire behaviour, tool pass-through and billing (the LIVE phase, paid permit).
# Loopback ports only. The stack is stopped, never removed, at the end: the caller removes it after sealing.
# Usage: EVIDENCE=<empty dir> [PROBE_SUBNET=..] [PROBE_PROJECT=..] ./run-contract-fixture.sh   (S4_RUN_DIR: requests-actual)
set -Eeuo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-contract-fixture}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28090}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25443}"
REDIS_PORT="${PROBE_REDIS_PORT:-26389}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28097}"
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
ADMIN_USER=contractadmin; ADMIN_PASSWORD="contract-admin-$(head -c 12 /dev/urandom | od -An -tx1 | tr -d ' \n')"
[ ! -d "$EVIDENCE" ] || [ -z "$(ls -A "$EVIDENCE")" ] || { echo "evidence directory must be empty" >&2; exit 2; }
[ -z "$(docker ps -aq --filter "label=com.docker.compose.project=$PROJECT")" ] || { echo "project $PROJECT is occupied" >&2; exit 2; }
mkdir -p "$EVIDENCE"; chmod 700 "$EVIDENCE"
SUBNET_OVERLAY=()
if [ -n "${PROBE_SUBNET:-}" ]; then
  printf 'networks:\n  default:\n    ipam:\n      config:\n        - subnet: %s\n' "$PROBE_SUBNET" > "$EVIDENCE/subnet.compose.yml"
  SUBNET_OVERLAY=(-f "$EVIDENCE/subnet.compose.yml")
fi
compose() {
  JOURNAL_GATEWAY_PORT="$GATEWAY_PORT" JOURNAL_POSTGRES_PORT="$POSTGRES_PORT" JOURNAL_REDIS_PORT="$REDIS_PORT" \
  JOURNAL_WIREMOCK_PORT="$WIREMOCK_PORT" JOURNAL_WIREMOCK_DIR="$HERE/wiremock" DRILL_MANIFEST=true \
  POINTSMAN_AUTH_PEPPER="contract-pepper-not-a-secret-$PROJECT" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" \
    -f "$ROOT/docker/docker-compose.v1.yml" -f "$HERE/v1-probe.compose.yml" "${SUBNET_OVERLAY[@]}" "$@"
}
finish() {
  local rc=$? n
  [ -n "${S4_RUN_DIR:-}" ] && [ -f "$EVIDENCE/client-requests.txt" ] && cp "$EVIDENCE/client-requests.txt" "$S4_RUN_DIR/requests-actual"
  compose logs --no-color --timestamps > "$EVIDENCE/compose-logs.txt" 2>&1 || true
  echo "TERMINAL $([ "$rc" = 0 ] && echo PASS || echo FAIL) rc=$rc $(date -u +%FT%TZ)" >> "$EVIDENCE/status"
  compose stop -t 30 > "$EVIDENCE/stop.log" 2>&1 || true
  exit "$rc"
}
trap finish EXIT
echo "SETUP $(date -u +%FT%TZ) source=$(git -C "$ROOT" rev-parse HEAD)" >> "$EVIDENCE/status"
compose up --detach --build gateway wiremock > "$EVIDENCE/compose-up.log" 2>&1
for _ in $(seq 1 150); do curl -fsS "http://127.0.0.1:$GATEWAY_PORT/actuator/health/readiness" 2>/dev/null | grep -q '"status":"UP"' && break; sleep 2; done
docker inspect -f '{{.Name}} {{.Image}} {{.Config.Image}}' $(compose ps -q) > "$EVIDENCE/container-images.txt"
curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' http://127.0.0.1:$GATEWAY_PORT/admin/registry/models \
  --data '{"provider_name":"openai","model_id":"gpt-load","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{"token_encoding":"cl100k_base"},"enabled":true}' > "$EVIDENCE/model.json"
admin() { curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' "http://127.0.0.1:$GATEWAY_PORT$1" --data "$2"; }
admin /admin/registry/models '{"provider_name":"openai","model_id":"gpt-load-2","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{"token_encoding":"cl100k_base"},"enabled":true}' > "$EVIDENCE/model-2.json"
org="$(admin /admin/organizations '{"name":"contract-fixture","max_budget":100}' | jq -er .id)"
KEY="$(admin "/admin/organizations/$org/keys" '{"label":"contract","kind":"service","budget_usd":50,"rate_limit_rpm":100000,"rate_limit_tpm":100000000}' | jq -er .key)"
RESTRICTED_KEY="$(admin "/admin/organizations/$org/keys" '{"label":"restricted","kind":"service","budget_usd":50,"allowed_models":["gpt-load"]}' | jq -er .key)"
echo "PROBE $(date -u +%FT%TZ)" >> "$EVIDENCE/status"
rc=0
RESTRICTED_KEY="$RESTRICTED_KEY" python3 "$HERE/live-matrix.py" --gateway "http://127.0.0.1:$GATEWAY_PORT" --key "$KEY" \
  --evidence "$EVIDENCE/matrix" --contract-model gpt-load --restricted-allowed gpt-load --restricted-denied gpt-load-2 \
  > "$EVIDENCE/matrix.out" 2>&1 || rc=$?
curl -fsS -H 'Content-Type: application/json' --data '{"method":"POST","urlPath":"/v1/chat/completions"}' \
  "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests/count" | jq -r .count > "$EVIDENCE/provider-requests.txt" || true
# an unknown count is never written: the launcher then charges the planned maximum
[ -f "$EVIDENCE/matrix/client-outcomes.csv" ] && echo "$(( $(wc -l < "$EVIDENCE/matrix/client-outcomes.csv") - 1 ))" > "$EVIDENCE/client-requests.txt"
exit "$rc"
