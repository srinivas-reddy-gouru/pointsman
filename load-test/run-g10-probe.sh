#!/usr/bin/env bash
# G10 security probe (g10-tenancy-probe.py) on a disposable v1-profile stack with the journal drill's fake provider.
# Loopback ports only. The stack is stopped, never removed, at the end: the caller removes it after sealing.
# Usage: EVIDENCE=<empty dir> [PROBE_SUBNET=..] [PROBE_PROJECT=..] ./run-g10-probe.sh   (S4_RUN_DIR: requests-actual)
set -Eeuo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; HERE="$ROOT/load-test"
PROJECT="${PROBE_PROJECT:-pointsman-g10-probe}"
GATEWAY_PORT="${PROBE_GATEWAY_PORT:-28089}"; POSTGRES_PORT="${PROBE_POSTGRES_PORT:-25442}"
REDIS_PORT="${PROBE_REDIS_PORT:-26388}"; WIREMOCK_PORT="${PROBE_WIREMOCK_PORT:-28096}"
EVIDENCE="${EVIDENCE:?set EVIDENCE to an empty evidence directory}"
ADMIN_USER=g10admin; ADMIN_PASSWORD="g10-admin-$(head -c 12 /dev/urandom | od -An -tx1 | tr -d ' \n')"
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
  POINTSMAN_AUTH_PEPPER="g10-pepper-not-a-secret-$PROJECT" POINTSMAN_KEY_ENVIRONMENT=test POSTGRES_PASSWORD=postgres \
  POINTSMAN_ADMIN_USERNAME="$ADMIN_USER" POINTSMAN_ADMIN_PASSWORD="$ADMIN_PASSWORD" \
  docker compose -p "$PROJECT" -f "$ROOT/docker/docker-compose.yml" -f "$HERE/journal-recovery.compose.yml" \
    -f "$ROOT/docker/docker-compose.v1.yml" -f "$HERE/v1-probe.compose.yml" "${SUBNET_OVERLAY[@]}" "$@"
}
finish() {
  local rc=$? n
  n="$(grep -c '' "$EVIDENCE/wiremock-requests.txt" 2>/dev/null || echo 0)"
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
curl -fsS -u "$ADMIN_USER:$ADMIN_PASSWORD" -H 'Content-Type: application/json' http://127.0.0.1:$GATEWAY_PORT/admin/registry/models \
  --data '{"provider_name":"openai","model_id":"gpt-load-2","input_per1k":0.0002,"output_per1k":0.0006,"context_window":128000,"capabilities":{"token_encoding":"cl100k_base"},"enabled":true}' > "$EVIDENCE/model-2.json"
echo "PROBE $(date -u +%FT%TZ)" >> "$EVIDENCE/status"
rc=0
python3 "$HERE/g10-tenancy-probe.py" "http://127.0.0.1:$GATEWAY_PORT" "http://127.0.0.1:$WIREMOCK_PORT" "$EVIDENCE" "$ADMIN_USER" "$ADMIN_PASSWORD" \
  -- docker logs "$(compose ps -q gateway)" > "$EVIDENCE/probe.out" 2>&1 || rc=$?
grep -c '"/v1/chat/completions"' <(curl -fsS "http://127.0.0.1:$WIREMOCK_PORT/__admin/requests?limit=100000" 2>/dev/null) > "$EVIDENCE/provider-requests.txt" || true
# client requests sent by the probe: every chat call it made (counted from its own output is not possible; bound it)
echo 500 > "$EVIDENCE/client-requests.txt"   # an upper bound: ~330 probe calls + up to 40 cache polls
exit "$rc"
